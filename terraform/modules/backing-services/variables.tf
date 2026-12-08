variable "namespace" {
  description = "Namespace to deploy the backing services into."
  type        = string
}

variable "postgres_image" {
  description = "Override for the image; null uses docker-compose.yml's pin for the postgres service."
  type        = string
  default     = null
}

variable "postgres_db" {
  type    = string
  default = "taskdb"
}

variable "postgres_user" {
  type    = string
  default = "taskuser"
}

variable "postgres_password" {
  description = "Owner role password; no default, so a dev value can't reach a real cluster (threat #18)."
  type        = string
  sensitive   = true
}

variable "kafka_app_password" {
  description = "SCRAM password for the app's Kafka user (taskmanager-app); no default, must match the app SealedSecret's JAAS line."
  type        = string
  sensitive   = true

  # It's spliced into kafka-storage's --add-scram '[name=...,password=...]' spec and the JAAS line.
  validation {
    condition     = can(regex("^[A-Za-z0-9_-]{16,}$", var.kafka_app_password))
    error_message = "kafka_app_password must be at least 16 characters of letters, digits, '_' or '-'."
  }
}

variable "redis_password" {
  description = "Redis password (threat #28); no default, must match SPRING_DATA_REDIS_PASSWORD in the app SealedSecret."
  type        = string
  sensitive   = true

  # Written into the ACL line `user taskmanager-app on >{value} ...` by redis/start-with-acl.sh, where
  # spaces would split the rule; hence the restricted alphabet.
  validation {
    condition     = can(regex("^[A-Za-z0-9_-]{16,}$", var.redis_password))
    error_message = "redis_password must be at least 16 characters of letters, digits, '_' or '-'."
  }
}

variable "elasticsearch_app_password" {
  description = "Password of the app's Elasticsearch user (threat #30); no default, must match SPRING_ELASTICSEARCH_PASSWORD in the app SealedSecret."
  type        = string
  sensitive   = true

  validation {
    condition     = can(regex("^[A-Za-z0-9_-]{16,}$", var.elasticsearch_app_password))
    error_message = "elasticsearch_app_password must be at least 16 characters of letters, digits, '_' or '-'."
  }
}

variable "keycloak_admin_password" {
  description = "Password of the Keycloak bootstrap admin (master realm, threat #8); no default (gitignored terraform.tfvars). Keycloak is reachable only from the app pod (NetworkPolicy) and port-forward."
  type        = string
  sensitive   = true

  validation {
    condition     = can(regex("^[A-Za-z0-9_-]{16,}$", var.keycloak_admin_password))
    error_message = "keycloak_admin_password must be at least 16 characters of letters, digits, '_' or '-'."
  }
}

variable "redis_config_dir" {
  description = "Directory holding start-with-acl.sh (the repo's redis/)."
  type        = string
}

variable "elasticsearch_config_dir" {
  description = "Directory holding roles.yml and start-with-app-user.sh (the repo's elasticsearch/)."
  type        = string
}

variable "redis_image" {
  description = "Override for the image; null uses docker-compose.yml's pin for the redis service."
  type        = string
  default     = null
}

variable "kafka_image" {
  description = "Override for the image; null uses docker-compose.yml's pin for the kafka service."
  type        = string
  default     = null
}

variable "keycloak_image" {
  description = "Override for the image; null uses docker-compose.yml's pin for the keycloak service."
  type        = string
  default     = null
}

variable "elasticsearch_image" {
  description = "Override for the image; null uses docker-compose.yml's pin for the elasticsearch service."
  type        = string
  default     = null
}

variable "compose_file" {
  # Threat #48: docker-compose.yml is the single source of image pins (repository:tag@digest), which
  # Dependabot keeps current; this module, the tests and local dev all run the same bytes.
  description = "Path to docker-compose.yml, whose service images are the default pins."
  type        = string
}

variable "realm_export_path" {
  description = "Path to the Keycloak realm export imported on startup."
  type        = string
}

variable "app_pod_label" {
  description = "Label selector for the app's pods, used by each NetworkPolicy's ingress allow-list (threat #51). Must match helm/task-manager's selectorLabels."
  type        = map(string)
  default     = { "app.kubernetes.io/name" = "task-manager" }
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
