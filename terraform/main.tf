# Provisions a local kind cluster, then deploys the backing services (and, later, the app) into it.
provider "kind" {}

module "cluster" {
  source       = "./modules/cluster"
  cluster_name = var.cluster_name
}

# The kubernetes/helm providers talk to the kind cluster via the kubeconfig it writes.
provider "kubernetes" {
  config_path = module.cluster.kubeconfig_path
}

provider "helm" {
  kubernetes {
    config_path = module.cluster.kubeconfig_path
  }
}

provider "kubectl" {
  config_path      = module.cluster.kubeconfig_path
  load_config_file = true
}

# GitOps controller. Terraform installs Argo CD (push); Argo CD then delivers the app by syncing
# this repo (pull) — see modules/argocd and the argocd/ manifests.
module "argocd" {
  source = "./modules/argocd"
}

# Secrets management: install the Sealed Secrets controller and seed it a fixed keypair so committed
# SealedSecrets survive cluster recreates (private key gitignored, public cert committed).
module "sealed_secrets" {
  source            = "./modules/sealed-secrets"
  sealing_cert_path = local.sealing_cert_path
  sealing_key_path  = local.sealing_key_path
  kubeconfig_path   = module.cluster.kubeconfig_path
  cluster_endpoint  = module.cluster.endpoint
}

locals {
  sealing_cert_path = "${path.root}/../sealed-secrets/tls.crt"
  sealing_key_path  = "${path.root}/../sealed-secrets/tls.key"
}

resource "kubernetes_namespace" "app" {
  metadata {
    name = var.namespace
  }
}

module "backing_services" {
  source             = "./modules/backing-services"
  namespace          = kubernetes_namespace.app.metadata[0].name
  realm_export_path  = "${path.root}/../keycloak/realm-export.json"
  compose_file       = "${path.root}/../docker-compose.yml"
  postgres_password  = var.postgres_owner_password
  kafka_app_password = var.kafka_app_password

  redis_password               = var.redis_password
  elasticsearch_app_password   = var.elasticsearch_app_password
  keycloak_admin_password      = var.keycloak_admin_password
  keycloak_client_secret       = var.keycloak_client_secret
  keycloak_demo_password       = var.keycloak_demo_password
  keycloak_demo_admin_password = var.keycloak_demo_admin_password
  redis_config_dir             = "${path.root}/../redis"
  elasticsearch_config_dir     = "${path.root}/../elasticsearch"
}

# Threat #49: the scoped task-manager AppProject, and the emptied built-in default project.
resource "kubectl_manifest" "argocd_projects" {
  for_each   = fileset("${path.root}/../argocd/projects", "*.yaml")
  depends_on = [module.argocd]
  yaml_body  = file("${path.root}/../argocd/projects/${each.value}")
}

# Bootstrap the Argo CD Application (a CRD instance) — a multi-source app that syncs both the Helm
# chart and the SealedSecret. Applied with the kubectl provider because the kubernetes provider's
# manifest resource needs the CRD at plan time, which a fresh apply lacks. Argo CD then syncs the chart
# and SealedSecret at the commit SHAs pinned in the file; changing them (a release, a secret rotation) is
# an edit plus terraform apply, so a push alone deploys nothing (threat #42).
resource "kubectl_manifest" "task_manager_app" {
  depends_on = [module.argocd, module.sealed_secrets, module.backing_services, kubectl_manifest.argocd_projects]
  # Delete waits for the cascade finalizer, so a destroy can't remove the project first and strand it.
  wait      = true
  yaml_body = file("${path.root}/../argocd/applications/task-manager.yaml")
}
