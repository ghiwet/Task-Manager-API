# 📋 Task Manager API

[![CI](https://github.com/ghiwet/Task-Manager-API/actions/workflows/ci.yml/badge.svg)](https://github.com/ghiwet/Task-Manager-API/actions/workflows/ci.yml)
![Java](https://img.shields.io/badge/Java-25-orange)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.1-brightgreen)
[![Release](https://img.shields.io/github/v/release/ghiwet/Task-Manager-API)](https://github.com/ghiwet/Task-Manager-API/releases)

> A production-shaped, event-driven task API — multi-tenant, observable, AI-enabled, and deployable from Docker to Kubernetes.

A Spring Boot (Java 25) REST API showcasing a modern backend stack: OAuth2/JWT security, PostgreSQL row-level multi-tenancy, a Kafka transactional outbox, Redis rate limiting + caching, Elasticsearch full-text search, a pgvector RAG assistant, end-to-end observability (metrics + tracing), and delivery via CI/CD, Helm, Terraform, and Argo CD (GitOps) — with a thin React (Vite/TS) SPA client.

## 🗺️ Architecture

Request path and backing services:

```mermaid
flowchart LR
    SPA([React SPA]) -->|OIDC + PKCE| KC[Keycloak]
    SPA -->|JWT| API[Task Manager API]
    CLI([Swagger UI / curl]) -->|JWT| API
    API -->|validate JWT| KC
    API -->|read-write, RLS| PG[(PostgreSQL + pgvector)]
    API -->|cache-aside, rate limit| REDIS[(Redis)]
    API -->|full-text search| ES[(Elasticsearch)]
    API -->|chat| OpenAI[(OpenAI)]
    API -.->|metrics, traces| OBS[Prometheus, Grafana, Tempo]
```

Writes use a **transactional outbox** → Kafka → idempotent consumers that keep notifications, embeddings, and the search index in sync (no dual-write, no lost events):

```mermaid
flowchart LR
    SVC[TaskService] -->|same DB tx| OUT[(outbox)]
    OUT -->|scheduled relay| K{{Kafka: task-events}}
    K --> N[Notification consumer]
    K --> E[Embedding consumer] --> PGV[(pgvector)]
    K --> S[Search-index consumer] --> ESX[(Elasticsearch)]
```

---

## ✨ Highlights

- **API & auth** — versioned REST (`/api/v1`), OAuth2 login (Google / GitHub / Keycloak) + JWT resource server, per-user task ownership, admin two-tier delete, pagination, Swagger UI
- **Event-driven** — Kafka task events with a **transactional outbox** (atomic with the DB write, so none are lost) and a dead-letter topic
- **Data & search** — PostgreSQL + Flyway, **Redis cache-aside**, **Elasticsearch** full-text search, pgvector for semantic retrieval
- **Multi-tenancy & security** — tenant isolation via PostgreSQL **row-level security**, per-user rate limiting (Redis-backed, shared across replicas), security headers + input validation
- **AI** — **RAG assistant** over your tasks (Spring AI + pgvector), wrapped with Resilience4j (circuit breaker, retry, graceful fallback)
- **Observability** — Micrometer → Prometheus + Grafana, OpenTelemetry tracing → Tempo (one trace per request, across the Kafka boundary), **SLOs with multi-burn-rate alerting** (Alertmanager)
- **Delivery** — CI (build + test), CD (Docker image → GHCR on version tags, gated on the test suite), **layered security scanning** (CodeQL, Semgrep, OWASP Dependency-Check, TruffleHog, ZAP), **Helm** chart, **Terraform** provisioning the platform on kind, **Argo CD** delivering the app via GitOps, **Sealed Secrets** (no plaintext secrets in Git), Testcontainers integration tests
- **Frontend** — a thin **React (Vite + TypeScript)** SPA: Keycloak **OIDC + PKCE** login, TanStack Query, task CRUD + search over the typed API

---

## 🎬 Demo

A full terminal walkthrough — real `curl` requests and responses (auth → create → full-text search →
AI assistant → custom metrics) — is in **[docs/demo.md](docs/demo.md)**.

**Security:** [SECURITY.md](SECURITY.md) summarizes the threat model (58 threats, 50 mitigated, 8 accepted)
and how each fix is proven.

---

## 📚 Documentation

| Topic | What's inside |
|---|---|
| [Security hardening](docs/security-hardening.md) | JWT audience, brute-force lockout, redirect URIs and CORS, rate limiting, caching, search, backing-service auth, headers, CSRF, validation |
| [Multi-tenancy](docs/multi-tenancy.md) | PostgreSQL row-level security, transaction-scoped tenant, the non-owner app role |
| [Events](docs/events.md) | Transactional outbox, relay, idempotent consumers, dead-letter topic |
| [AI assistant](docs/ai-assistant.md) | RAG over your tasks, prompt-injection defenses, resilience, metrics |
| [Observability](docs/observability.md) | Local dashboards, tracing across Kafka, SLOs and burn-rate alerts |
| [API endpoints](docs/api.md) | Every endpoint, roles, paging limits |
| [CI/CD and deployment](docs/deployment.md) | Supply chain, Helm, Terraform on kind, Argo CD GitOps, Sealed Secrets and rotation |
| [OAuth2 providers](docs/oauth-providers.md) | Optional GitHub and Google login |
| [Frontend](frontend/README.md) | React + OIDC/PKCE SPA, tokens in memory, build-time CSP |

---

## 🚦 Getting Started

### 🐳 Run Docker-Compose (PostgreSQL, Redis, Elasticsearch, Kafka, Keycloak, and the observability stack)

`docker-compose up -d`

A one-shot `kafka-init` container runs first and exits 0 — it seeds Kafka's SASL credentials before the
broker starts (see [Kafka authentication](docs/security-hardening.md#-kafka-authentication-saslscram)), so this is expected.

###  ▶️ Run Application
`./mvnw spring-boot:run`

Run it from the repo root: dev credentials come from `config/application.properties`, which Spring Boot loads
from the working directory. They are never packaged into the jar or image (threat #18); see
[Credentials outside the jar](docs/deployment.md#-credentials-outside-the-jar).

For the AI assistant's generation step, set an OpenAI key first (everything else runs without it):
```bash
export OPENAI_API_KEY=sk-...
```

### 🧪 Running Tests
`./mvnw test`

Tests need Docker: Testcontainers starts PostgreSQL, a secured Redis and a secured Elasticsearch, and Kafka is
embedded. Nothing else has to be running.

### 📑 Swagger Documentation
`http://localhost:8080/swagger-ui/index.html`


Local dashboards (Grafana, Prometheus, Tempo, Kafka UI) are listed in [Observability](docs/observability.md).

---

## 🏗️ Tech Stack

- Java 25+
- Spring Boot 4.1
- Spring Framework 7
- Spring Security 7
- Spring Data JPA
- Flyway
- PostgreSQL
- Apache Kafka 4.3 (KRaft mode, SASL/SCRAM-authenticated)
- Swagger (springdoc-openapi)
- Micrometer + Prometheus + Grafana
- OpenTelemetry (Micrometer Tracing) + Grafana Tempo (distributed tracing)
- Spring AI 2.0 (OpenAI chat, local ONNX embeddings, pgvector vector store)
- Resilience4j (circuit breaker, retry, timeout)
- Bucket4j (rate limiting)
- Testcontainers
- Docker and Docker Compose (PostgreSQL, Keycloak, Kafka, kafka-ui, Prometheus, Grafana, Tempo)

---

## 📁 Project Structure
```
├── src/main/java/com/example/taskmanager
│   ├── config       # Kafka, OpenAPI, cache configuration
│   ├── controller   # TaskController, UserController
│   ├── event        # TaskEvent + Kafka consumers (notification, DLT)
│   ├── outbox       # transactional outbox (entity, scheduled relay)
│   ├── model        # Task, AppUser (tenant-scoped via tenant_id)
│   ├── repository   # Spring Data JPA repositories
│   ├── service      # TaskService (business logic, cache-aside)
│   ├── security     # WebSecurityConfig, Redis-backed rate limiting
│   ├── tenant       # RLS multi-tenancy (context, filter, Hibernate)
│   ├── ai           # RAG assistant + embedding consumer (pgvector)
│   └── search       # Elasticsearch full-text search + index consumer
├── src/main/resources
│   ├── db/migrations        # Flyway SQL scripts
│   └── application.properties
├── src/test                 # integration tests (Testcontainers, EmbeddedKafka)
├── frontend                 # React (Vite + TS) SPA — a thin typed client over the API
├── helm/task-manager        # Helm chart (app Deployment + a separate Flyway migration Job)
├── terraform                # IaC: kind cluster + backing services + Argo CD + Sealed Secrets
├── argocd                   # Argo CD Applications + encrypted SealedSecrets (GitOps)
├── sealed-secrets/tls.crt   # public cert for kubeseal (controller private key is gitignored)
├── ThreatDragonModels        # STRIDE threat model (OWASP Threat Dragon)
├── keycloak/realm-export.json
├── kafka/kafka_server_jaas.conf   # inter-broker SASL credentials for docker-compose
├── elasticsearch/           # app user role + startup script (shared by compose, kind and tests)
├── redis/start-with-acl.sh  # Redis ACL startup script (shared by compose, kind and tests)
├── Dockerfile
├── docker-compose.yml
└── pom.xml
```

## 🌱 Branch Info

- **`main`** — the full application: OAuth2/JWT, multi-tenancy, Kafka outbox, Redis, Elasticsearch, AI assistant, observability, CI/CD, Helm, Terraform, Argo CD/GitOps (documented here and in [docs/](docs/))

The other branches are earlier points in `main`'s history, kept to show how the project grew. They are
frozen and miss later features and security fixes, so don't deploy them:

- **`basic-authentication`** (June 2025) — the first version: HTTP Basic auth, users stored in the database
- **`form-based-authentication`** (June 2025) — form login with a Thymeleaf login page
- **`oauth2-based-authentication`** (June 2025) — the first OAuth2 login (Google, GitHub, Keycloak)
- **`terraform-deploy`** (July 2026, v1.0.1) — Terraform deploying the app directly with a Helm release
  (push-based CD), before the move to Argo CD/GitOps
