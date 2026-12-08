terraform {
  required_providers {
    kubernetes = {
      source  = "hashicorp/kubernetes"
      version = "~> 2.35"
    }
  }
}

locals {
  compose_images = { for name, svc in yamldecode(file(var.compose_file)).services : name => try(svc.image, null) }
  images = {
    postgres      = coalesce(var.postgres_image, local.compose_images["postgres"])
    redis         = coalesce(var.redis_image, local.compose_images["redis"])
    kafka         = coalesce(var.kafka_image, local.compose_images["kafka"])
    keycloak      = coalesce(var.keycloak_image, local.compose_images["keycloak"])
    elasticsearch = coalesce(var.elasticsearch_image, local.compose_images["elasticsearch"])
  }

  # Memory requests = limits, so the scheduler reserves what each pod may use and an overrun kills only
  # that container. Without limits a JVM sizes its heap from the whole node (Keycloak's launcher takes
  # 70% of it), and the kernel OOM-killed Keycloak on a shared kind node. JVM heaps stay at or under
  # half the limit (metaspace, threads, direct buffers). No CPU limits: throttling stalls JVM startup.
  resources = {
    postgres      = { requests = { cpu = "100m", memory = "512Mi" }, limits = { memory = "512Mi" } } # ~105Mi peak
    redis         = { requests = { cpu = "50m", memory = "256Mi" }, limits = { memory = "256Mi" } }
    elasticsearch = { requests = { cpu = "250m", memory = "1536Mi" }, limits = { memory = "1536Mi" } } # heap 512m; ~930Mi resident
    kafka         = { requests = { cpu = "250m", memory = "1Gi" }, limits = { memory = "1Gi" } }       # heap 512m + direct 256m
    kafka_init    = { requests = { cpu = "100m", memory = "512Mi" }, limits = { memory = "512Mi" } }   # tool default 256M
    keycloak      = { requests = { cpu = "250m", memory = "1Gi" }, limits = { memory = "1Gi" } }       # heap 50%; ~590Mi peak
  }

  postgres      = { app = "postgres" }
  redis         = { app = "redis" }
  kafka         = { app = "kafka" }
  keycloak      = { app = "keycloak" }
  elasticsearch = { app = "elasticsearch" }

  kafka_jaas_conf = <<-EOT
    KafkaServer {
      org.apache.kafka.common.security.scram.ScramLoginModule required
      username="inter-broker"
      password="inter-broker-secret";
    };
  EOT

  # Shared with the init container below so its one-time format step generates the same
  # server.properties the main container would (see docker-compose.yml for the matching setup).
  kafka_common_env = {
    KAFKA_NODE_ID                                  = "1"
    KAFKA_PROCESS_ROLES                            = "broker,controller"
    KAFKA_LISTENERS                                = "SASL://:9092,CONTROLLER://:9093"
    KAFKA_ADVERTISED_LISTENERS                     = "SASL://kafka:9092"
    KAFKA_CONTROLLER_QUORUM_VOTERS                 = "1@localhost:9093"
    KAFKA_CONTROLLER_LISTENER_NAMES                = "CONTROLLER"
    KAFKA_LISTENER_SECURITY_PROTOCOL_MAP           = "CONTROLLER:PLAINTEXT,SASL:SASL_PLAINTEXT"
    KAFKA_INTER_BROKER_LISTENER_NAME               = "SASL"
    KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR         = "1"
    KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR = "1"
    KAFKA_TRANSACTION_STATE_LOG_MIN_ISR            = "1"
    KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS         = "0"
    CLUSTER_ID                                     = "MkU3OEVBNTcwNTJENDM2Qk"
    KAFKA_LOG_DIRS                                 = "/var/lib/kafka/data"
    KAFKA_SASL_ENABLED_MECHANISMS                  = "SCRAM-SHA-512"
    KAFKA_SASL_MECHANISM_INTER_BROKER_PROTOCOL     = "SCRAM-SHA-512"
    KAFKA_AUTHORIZER_CLASS_NAME                    = "org.apache.kafka.metadata.authorizer.StandardAuthorizer"
    # Only one real trust domain here (the app, producer + all consumer-group roles) plus the
    # broker's own inter-broker identity -- super-user status replaces hand-written per-topic ACLs.
    # ANONYMOUS is the in-pod CONTROLLER listener (never exposed); without it the broker can't
    # register with its own controller and crash-loops. Matches docker-compose.yml.
    KAFKA_SUPER_USERS = "User:ANONYMOUS;User:inter-broker;User:taskmanager-app"
    KAFKA_OPTS        = "-Djava.security.auth.login.config=/etc/kafka/secrets/kafka_server_jaas.conf"
  }
}

# ---------------- Postgres (pgvector: the vector extension the V6 migration needs) ----------------
# Owner password in a Secret, not inline in the Deployment spec.
resource "kubernetes_secret" "postgres_owner" {
  metadata {
    name      = "postgres-owner"
    namespace = var.namespace
  }
  data = {
    POSTGRES_PASSWORD = var.postgres_password
  }
}

resource "kubernetes_deployment" "postgres" {
  metadata {
    name      = "postgres"
    namespace = var.namespace
    labels    = local.postgres
  }
  spec {
    replicas = 1
    # Single replica, no persistent data: replace the pod instead of surging a second fully-reserved one.
    strategy { type = "Recreate" }
    selector { match_labels = local.postgres }
    template {
      metadata { labels = local.postgres }
      spec {
        container {
          name  = "postgres"
          image = local.images.postgres
          resources {
            requests = local.resources.postgres.requests
            limits   = local.resources.postgres.limits
          }
          env {
            name  = "POSTGRES_DB"
            value = var.postgres_db
          }
          env {
            name  = "POSTGRES_USER"
            value = var.postgres_user
          }
          env {
            name = "POSTGRES_PASSWORD"
            value_from {
              secret_key_ref {
                name = kubernetes_secret.postgres_owner.metadata[0].name
                key  = "POSTGRES_PASSWORD"
              }
            }
          }
          port { container_port = 5432 }
          readiness_probe {
            exec { command = ["pg_isready", "-U", var.postgres_user] }
            initial_delay_seconds = 5
            period_seconds        = 5
          }
        }
      }
    }
  }
}

resource "kubernetes_service" "postgres" {
  metadata {
    name      = "postgres"
    namespace = var.namespace
  }
  spec {
    selector = local.postgres
    port {
      port        = 5432
      target_port = 5432
    }
  }
}

# ---------------- Redis (distributed rate limiting + cache) ----------------
# ACL-protected (threat #28) by the repo's redis/start-with-acl.sh, as in docker-compose: default user
# off, the app's user may run everything but the dangerous commands (INFO kept for health), password
# never on a command line. REDISCLI_AUTH lets the probe's redis-cli authenticate.
resource "kubernetes_config_map" "redis_acl" {
  metadata {
    name      = "redis-acl"
    namespace = var.namespace
  }
  data = {
    "start-with-acl.sh" = file("${var.redis_config_dir}/start-with-acl.sh")
  }
}

resource "kubernetes_secret" "redis_auth" {
  metadata {
    name      = "redis-auth"
    namespace = var.namespace
  }
  data = {
    REDIS_PASSWORD = var.redis_password
  }
}

resource "kubernetes_deployment" "redis" {
  metadata {
    name      = "redis"
    namespace = var.namespace
    labels    = local.redis
  }
  spec {
    replicas = 1
    # Single replica, no persistent data: replace the pod instead of surging a second fully-reserved one.
    strategy { type = "Recreate" }
    selector { match_labels = local.redis }
    template {
      metadata {
        labels = local.redis
        # Restart on a changed password: the Secret's resourceVersion, not a hash of the password.
        annotations = {
          "task-manager/redis-auth-version" = kubernetes_secret.redis_auth.metadata[0].resource_version
          "task-manager/redis-acl-version"  = kubernetes_config_map.redis_acl.metadata[0].resource_version
        }
      }
      spec {
        volume {
          name = "acl"
          config_map {
            name         = kubernetes_config_map.redis_acl.metadata[0].name
            default_mode = "0755"
          }
        }
        container {
          name    = "redis"
          image   = local.images.redis
          command = ["/usr/local/bin/start-with-acl.sh"]
          resources {
            requests = local.resources.redis.requests
            limits   = local.resources.redis.limits
          }
          env {
            name = "REDIS_PASSWORD"
            value_from {
              secret_key_ref {
                name = kubernetes_secret.redis_auth.metadata[0].name
                key  = "REDIS_PASSWORD"
              }
            }
          }
          env {
            name  = "REDIS_MAXMEMORY" # below the 256Mi limit; start-with-acl.sh sets noeviction
            value = "192mb"
          }
          env {
            name = "REDISCLI_AUTH"
            value_from {
              secret_key_ref {
                name = kubernetes_secret.redis_auth.metadata[0].name
                key  = "REDIS_PASSWORD"
              }
            }
          }
          volume_mount {
            name       = "acl"
            mount_path = "/usr/local/bin/start-with-acl.sh"
            sub_path   = "start-with-acl.sh"
            read_only  = true
          }
          port { container_port = 6379 }
          readiness_probe {
            exec { command = ["redis-cli", "--user", "taskmanager-app", "--no-auth-warning", "ping"] }
            initial_delay_seconds = 5
            period_seconds        = 5
          }
        }
      }
    }
  }
}

resource "kubernetes_service" "redis" {
  metadata {
    name      = "redis"
    namespace = var.namespace
  }
  spec {
    selector = local.redis
    port {
      port        = 6379
      target_port = 6379
    }
  }
}

# ---------------- Elasticsearch (single-node) ----------------
# Security on (threat #30), started as in docker-compose: start-with-app-user.sh creates the app's
# file-realm user with the role in roles.yml (both from elasticsearch/ in the repo), anonymous
# requests get 401, and the built-in "elastic" superuser has no password. Plain HTTP (threat #40).
resource "kubernetes_secret" "elasticsearch_app" {
  metadata {
    name      = "elasticsearch-app"
    namespace = var.namespace
  }
  data = {
    ES_APP_PASSWORD = var.elasticsearch_app_password
  }
}

resource "kubernetes_config_map" "elasticsearch_security" {
  metadata {
    name      = "elasticsearch-security"
    namespace = var.namespace
  }
  data = {
    "roles.yml"              = file("${var.elasticsearch_config_dir}/roles.yml")
    "start-with-app-user.sh" = file("${var.elasticsearch_config_dir}/start-with-app-user.sh")
  }
}

resource "kubernetes_deployment" "elasticsearch" {
  metadata {
    name      = "elasticsearch"
    namespace = var.namespace
    labels    = local.elasticsearch
  }
  spec {
    replicas = 1
    # Single replica, no persistent data: replace the pod instead of surging a second fully-reserved one.
    strategy { type = "Recreate" }
    selector { match_labels = local.elasticsearch }
    template {
      metadata {
        labels = local.elasticsearch
        # Restart on a changed password or role file (resourceVersions, not hashes of the password).
        annotations = {
          "task-manager/elasticsearch-app-version"      = kubernetes_secret.elasticsearch_app.metadata[0].resource_version
          "task-manager/elasticsearch-security-version" = kubernetes_config_map.elasticsearch_security.metadata[0].resource_version
        }
      }
      spec {
        volume {
          name = "security"
          config_map {
            name         = kubernetes_config_map.elasticsearch_security.metadata[0].name
            default_mode = "0755"
          }
        }
        container {
          name  = "elasticsearch"
          image = local.images.elasticsearch
          args  = ["/usr/local/bin/start-with-app-user.sh"]
          resources {
            requests = local.resources.elasticsearch.requests
            limits   = local.resources.elasticsearch.limits
          }
          env {
            name  = "discovery.type"
            value = "single-node"
          }
          env {
            name  = "xpack.security.enabled"
            value = "true"
          }
          env {
            name  = "xpack.security.http.ssl.enabled"
            value = "false"
          }
          env {
            name  = "xpack.security.transport.ssl.enabled"
            value = "false"
          }
          env {
            name  = "ES_JAVA_OPTS"
            value = "-Xms512m -Xmx512m"
          }
          env {
            name = "ES_APP_PASSWORD"
            value_from {
              secret_key_ref {
                name = kubernetes_secret.elasticsearch_app.metadata[0].name
                key  = "ES_APP_PASSWORD"
              }
            }
          }
          volume_mount {
            name       = "security"
            mount_path = "/usr/share/elasticsearch/config/roles.yml"
            sub_path   = "roles.yml"
            read_only  = true
          }
          volume_mount {
            name       = "security"
            mount_path = "/usr/local/bin/start-with-app-user.sh"
            sub_path   = "start-with-app-user.sh"
            read_only  = true
          }
          port { container_port = 9200 }
          # Authenticated as the app user (cluster "monitor" in its role), so ready means the user works.
          readiness_probe {
            exec {
              # Credentials piped to curl's config on stdin, so the password isn't on a command line.
              command = ["sh", "-c", "printf 'user = \"taskmanager-app:%s\"\\n' \"$ES_APP_PASSWORD\" | curl -fsS -K - http://localhost:9200/_cluster/health >/dev/null"]
            }
            initial_delay_seconds = 20
            period_seconds        = 10
            failure_threshold     = 30
          }
        }
      }
    }
  }
}

resource "kubernetes_service" "elasticsearch" {
  metadata {
    name      = "elasticsearch"
    namespace = var.namespace
  }
  spec {
    selector = local.elasticsearch
    port {
      port        = 9200
      target_port = 9200
    }
  }
}

# ---------------- Kafka (single-node KRaft) ----------------
# Advertised as the in-cluster service DNS ("kafka:9092"), so pods reach it correctly — unlike the
# docker-compose broker that advertises localhost.

# Mounted into both the init container and the main container's KAFKA_OPTS (see kafka_common_env).
resource "kubernetes_config_map" "kafka_jaas" {
  metadata {
    name      = "kafka-jaas"
    namespace = var.namespace
  }
  data = {
    "kafka_server_jaas.conf" = local.kafka_jaas_conf
  }
}

# The app's SCRAM password in a Secret, not inline in the Deployment spec; must match the JAAS line
# in the app's SealedSecret.
resource "kubernetes_secret" "kafka_app_scram" {
  metadata {
    name      = "kafka-app-scram"
    namespace = var.namespace
  }
  data = {
    KAFKA_APP_PASSWORD = var.kafka_app_password
  }
}

resource "kubernetes_deployment" "kafka" {
  metadata {
    name      = "kafka"
    namespace = var.namespace
    labels    = local.kafka
  }
  spec {
    replicas = 1
    # Single replica, no persistent data: replace the pod instead of surging a second fully-reserved one.
    strategy { type = "Recreate" }
    selector { match_labels = local.kafka }
    template {
      metadata {
        labels = local.kafka
        # Restart (and re-seed) the broker when the Secret changes; its resourceVersion, not a hash of
        # the password, which anyone who can read pods could brute-force.
        annotations = { "task-manager/kafka-app-scram-version" = kubernetes_secret.kafka_app_scram.metadata[0].resource_version }
      }
      spec {
        volume {
          name = "kafka-data"
          empty_dir {}
        }
        volume {
          name = "kafka-jaas"
          config_map {
            name = kubernetes_config_map.kafka_jaas.metadata[0].name
          }
        }

        # No PVC for this single-replica dev cluster (storage is already wiped on every pod
        # restart), so formatting once per pod start here -- rather than persisting credentials
        # across restarts -- matches the existing ephemeral lifecycle. Seeds the SCRAM credentials
        # directly at format time (kafka-storage.sh format --add-scram, KIP-900) so the broker never
        # has to serve an unauthenticated listener to bootstrap them.
        init_container {
          name    = "kafka-init"
          image   = local.images.kafka
          command = ["/bin/sh", "-c"]
          resources {
            requests = local.resources.kafka_init.requests
            limits   = local.resources.kafka_init.limits
          }
          args = [<<-EOT
            set -e
            # Format from a minimal file, as docker-compose does: KafkaDockerWrapper setup formats the
            # storage itself, which made the --add-scram format below a no-op (no users seeded).
            # Built from the same kafka_common_env the broker runs with, so the two can't drift.
            cat > /tmp/format.properties <<PROPS
            process.roles=$KAFKA_PROCESS_ROLES
            node.id=$KAFKA_NODE_ID
            controller.quorum.voters=$KAFKA_CONTROLLER_QUORUM_VOTERS
            controller.listener.names=$KAFKA_CONTROLLER_LISTENER_NAMES
            listeners=$KAFKA_LISTENERS
            advertised.listeners=$KAFKA_ADVERTISED_LISTENERS
            listener.security.protocol.map=$KAFKA_LISTENER_SECURITY_PROTOCOL_MAP
            inter.broker.listener.name=$KAFKA_INTER_BROKER_LISTENER_NAME
            log.dirs=$KAFKA_LOG_DIRS
            PROPS
            /opt/kafka/bin/kafka-storage.sh format \
              --cluster-id "$CLUSTER_ID" \
              --config /tmp/format.properties \
              --ignore-formatted \
              --add-scram 'SCRAM-SHA-512=[name=inter-broker,password=inter-broker-secret]' \
              --add-scram "SCRAM-SHA-512=[name=taskmanager-app,password=$KAFKA_APP_PASSWORD]"
          EOT
          ]
          dynamic "env" {
            for_each = local.kafka_common_env
            content {
              name  = env.key
              value = env.value
            }
          }
          env {
            name = "KAFKA_APP_PASSWORD"
            value_from {
              secret_key_ref {
                name = kubernetes_secret.kafka_app_scram.metadata[0].name
                key  = "KAFKA_APP_PASSWORD"
              }
            }
          }
          volume_mount {
            name       = "kafka-data"
            mount_path = "/var/lib/kafka/data"
          }
          volume_mount {
            name       = "kafka-jaas"
            mount_path = "/etc/kafka/secrets"
            read_only  = true
          }
        }

        container {
          name  = "kafka"
          image = local.images.kafka
          resources {
            requests = local.resources.kafka.requests
            limits   = local.resources.kafka.limits
          }
          port { container_port = 9092 }
          dynamic "env" {
            for_each = local.kafka_common_env
            content {
              name  = env.key
              value = env.value
            }
          }
          env {
            name  = "KAFKA_HEAP_OPTS" # broker default is -Xms1G -Xmx1G, the whole limit
            value = "-Xms256m -Xmx512m -XX:MaxDirectMemorySize=256m"
          }
          volume_mount {
            name       = "kafka-data"
            mount_path = "/var/lib/kafka/data"
          }
          volume_mount {
            name       = "kafka-jaas"
            mount_path = "/etc/kafka/secrets"
            read_only  = true
          }
        }
      }
    }
  }
}

resource "kubernetes_service" "kafka" {
  metadata {
    name      = "kafka"
    namespace = var.namespace
  }
  spec {
    selector = local.kafka
    port {
      port        = 9092
      target_port = 9092
    }
  }
}

# ---------------- Keycloak (imports the myrealm export the app authenticates against) ----------------
resource "kubernetes_config_map" "keycloak_realm" {
  metadata {
    name      = "keycloak-realm"
    namespace = var.namespace
  }
  data = {
    "realm-export.json" = file(var.realm_export_path)
  }
}

# Threat #8: the master realm's bootstrap admin password comes from a Secret (gitignored tfvars), not a
# literal. Keycloak has no ingress here and its NetworkPolicy admits only the app pod (which can reach
# /admin too: a NetworkPolicy can't filter paths), so the console is reachable from that pod and through
# kubectl port-forward. The master realm has no brute-force protection, so the password must be long and
# random. Expose only /realms/* (and /resources/*) if it ever gets an ingress.
resource "kubernetes_secret" "keycloak_admin" {
  metadata {
    name      = "keycloak-admin"
    namespace = var.namespace
  }
  data = {
    KC_BOOTSTRAP_ADMIN_PASSWORD = var.keycloak_admin_password
    # realm-export.json placeholders (threat #18: no client secret or demo password in git for kind).
    REALM_SPRINGBOOT_APP_SECRET = var.keycloak_client_secret
    REALM_USER1_PASSWORD        = var.keycloak_demo_password
    REALM_ADMIN1_PASSWORD       = var.keycloak_demo_admin_password
    REALM_USER2_PASSWORD        = var.keycloak_demo_password
  }
}

resource "kubernetes_deployment" "keycloak" {
  metadata {
    name      = "keycloak"
    namespace = var.namespace
    labels    = local.keycloak
  }
  spec {
    replicas = 1
    # Single replica, no persistent data: replace the pod instead of surging a second fully-reserved one.
    strategy { type = "Recreate" }
    selector { match_labels = local.keycloak }
    template {
      metadata {
        labels = local.keycloak
        # A new admin password restarts the pod (its realm is in-memory, so it bootstraps again).
        annotations = { "task-manager/keycloak-admin-version" = kubernetes_secret.keycloak_admin.metadata[0].resource_version }
      }
      spec {
        container {
          name  = "keycloak"
          image = local.images.keycloak
          args  = ["start-dev", "--import-realm"]
          resources {
            requests = local.resources.keycloak.requests
            limits   = local.resources.keycloak.limits
          }
          env {
            name  = "JAVA_OPTS_KC_HEAP" # replaces the launcher's MaxRAMPercentage=70
            value = "-XX:MaxRAMPercentage=50 -XX:InitialRAMPercentage=25"
          }
          env {
            name  = "KC_BOOTSTRAP_ADMIN_USERNAME"
            value = "admin"
          }
          dynamic "env" {
            # Every key of the Secret becomes an env var, so a new realm placeholder is one Secret entry.
            for_each = nonsensitive(toset(keys(kubernetes_secret.keycloak_admin.data)))
            content {
              name = env.value
              value_from {
                secret_key_ref {
                  name = kubernetes_secret.keycloak_admin.metadata[0].name
                  key  = env.value
                }
              }
            }
          }
          port { container_port = 8080 }
          volume_mount {
            name       = "realm"
            mount_path = "/opt/keycloak/data/import"
            read_only  = true
          }
          readiness_probe {
            http_get {
              path = "/realms/myrealm/.well-known/openid-configuration"
              port = 8080
            }
            initial_delay_seconds = 20
            period_seconds        = 10
            failure_threshold     = 30
          }
        }
        volume {
          name = "realm"
          config_map {
            name = kubernetes_config_map.keycloak_realm.metadata[0].name
          }
        }
      }
    }
  }
}

resource "kubernetes_service" "keycloak" {
  metadata {
    name      = "keycloak"
    namespace = var.namespace
  }
  spec {
    selector = local.keycloak
    port {
      port        = 8080
      target_port = 8080
    }
  }
}

# ---------------- NetworkPolicies (threat #51) ----------------
# Default-deny ingress per backing service, allowing only the app pod. Egress is left unrestricted --
# a plain NetworkPolicy can't do FQDN-based egress rules (e.g. the app's OpenAI calls) without a
# DNS-aware CNI like Cilium.
locals {
  backing_service_ports = {
    postgres      = { selector = local.postgres, port = 5432 }
    redis         = { selector = local.redis, port = 6379 }
    kafka         = { selector = local.kafka, port = 9092 }
    elasticsearch = { selector = local.elasticsearch, port = 9200 }
    keycloak      = { selector = local.keycloak, port = 8080 }
  }
}

resource "kubernetes_network_policy" "allow_app_only" {
  for_each = local.backing_service_ports

  metadata {
    name      = "${each.key}-allow-app-only"
    namespace = var.namespace
  }
  spec {
    pod_selector {
      match_labels = each.value.selector
    }
    policy_types = ["Ingress"]
    ingress {
      from {
        pod_selector {
          match_labels = var.app_pod_label
        }
      }
      ports {
        port     = each.value.port
        protocol = "TCP"
      }
    }
  }
}

# allow_app_only above would otherwise block Kafka's own KRaft controller self-connection (9093).
resource "kubernetes_network_policy" "kafka_allow_self_controller" {
  metadata {
    name      = "kafka-allow-self-controller"
    namespace = var.namespace
  }
  spec {
    pod_selector {
      match_labels = local.kafka
    }
    policy_types = ["Ingress"]
    ingress {
      from {
        pod_selector {
          match_labels = local.kafka
        }
      }
      ports {
        port     = 9093
        protocol = "TCP"
      }
    }
  }
}
