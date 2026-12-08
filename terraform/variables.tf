variable "cluster_name" {
  description = "Name of the local kind cluster."
  type        = string
  default     = "task-manager"
}

variable "namespace" {
  description = "Kubernetes namespace for the app and its backing services."
  type        = string
  default     = "task-manager"
}

variable "postgres_owner_password" {
  description = "Postgres owner (Flyway) role password. No default (threat #18): set it in terraform.tfvars (gitignored); it must match the migration SealedSecret."
  type        = string
  sensitive   = true
}

# The app's image and config are now declared in the Argo CD Application (argocd/applications),
# not passed from Terraform — Terraform only bootstraps the cluster, backing services, and Argo CD.

variable "kafka_app_password" {
  description = "SCRAM password for the app's Kafka user (taskmanager-app). No default: set it in terraform.tfvars (gitignored); it must match the JAAS line in the app SealedSecret."
  type        = string
  sensitive   = true

  # It's spliced into kafka-storage's --add-scram '[name=...,password=...]' spec and the JAAS line.
  validation {
    condition     = can(regex("^[A-Za-z0-9_-]{16,}$", var.kafka_app_password))
    error_message = "kafka_app_password must be at least 16 characters of letters, digits, '_' or '-'."
  }
}

variable "redis_password" {
  description = "Redis password (threat #28); no default (gitignored terraform.tfvars). Must match SPRING_DATA_REDIS_PASSWORD in argocd/secrets/task-manager-sealedsecret.yaml."
  type        = string
  sensitive   = true

  validation {
    condition     = can(regex("^[A-Za-z0-9_-]{16,}$", var.redis_password))
    error_message = "redis_password must be at least 16 characters of letters, digits, '_' or '-'."
  }
}

variable "elasticsearch_app_password" {
  description = "Password of the app's Elasticsearch user (threat #30); no default (gitignored terraform.tfvars). Must match SPRING_ELASTICSEARCH_PASSWORD in argocd/secrets/task-manager-sealedsecret.yaml."
  type        = string
  sensitive   = true

  validation {
    condition     = can(regex("^[A-Za-z0-9_-]{16,}$", var.elasticsearch_app_password))
    error_message = "elasticsearch_app_password must be at least 16 characters of letters, digits, '_' or '-'."
  }
}

variable "keycloak_admin_password" {
  description = "Password of the Keycloak bootstrap admin (master realm, threat #8); no default (gitignored terraform.tfvars)."
  type        = string
  sensitive   = true

  validation {
    condition     = can(regex("^[A-Za-z0-9_-]{16,}$", var.keycloak_admin_password))
    error_message = "keycloak_admin_password must be at least 16 characters of letters, digits, '_' or '-'."
  }
}

variable "keycloak_client_secret" {
  description = "Keycloak springboot-app client secret (threat #18); no default (gitignored terraform.tfvars). Must match KEYCLOAK_CLIENT_SECRET in argocd/secrets/task-manager-sealedsecret.yaml."
  type        = string
  sensitive   = true

  validation {
    condition     = can(regex("^[A-Za-z0-9_-]{16,}$", var.keycloak_client_secret))
    error_message = "keycloak_client_secret must be at least 16 characters of letters, digits, '_' or '-'."
  }
}

variable "keycloak_demo_password" {
  description = "Password of the kind realm demo users user1 and user2 (compose keeps its dev passwords); no default (gitignored terraform.tfvars)."
  type        = string
  sensitive   = true

  validation {
    condition     = can(regex("^[A-Za-z0-9_-]{16,}$", var.keycloak_demo_password))
    error_message = "keycloak_demo_password must be at least 16 characters of letters, digits, '_' or '-'."
  }
}

variable "keycloak_demo_admin_password" {
  description = "Password of the kind realm demo admin admin1, separate from the regular demo users; no default (gitignored terraform.tfvars)."
  type        = string
  sensitive   = true

  validation {
    condition     = can(regex("^[A-Za-z0-9_-]{16,}$", var.keycloak_demo_admin_password))
    error_message = "keycloak_demo_admin_password must be at least 16 characters of letters, digits, '_' or '-'."
  }
}
