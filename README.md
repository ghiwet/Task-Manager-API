# 📋 Task Manager API

[![CI](https://github.com/ghiwet/Task-Manager-API/actions/workflows/ci.yml/badge.svg)](https://github.com/ghiwet/Task-Manager-API/actions/workflows/ci.yml)
![Java](https://img.shields.io/badge/Java-25-orange)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.1-brightgreen)
![Version](https://img.shields.io/badge/version-1.3.0-blue)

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

- **`main`** — the full application this README documents (OAuth2/JWT, multi-tenancy, Kafka outbox, Redis, Elasticsearch, AI assistant, observability, CI/CD, Helm, Terraform, Argo CD/GitOps)
- **`basic`** — a simpler variant using basic auth with JDBC users
- **`form`** — form login with a Thymeleaf login page
- **`terraform-deploy`** — the same application as `main`, but deployed by Terraform directly via a Helm release (push-based CD) instead of Argo CD/GitOps — a frozen snapshot of the pre-GitOps deployment approach

## 🔐 Registering OAuth2 Providers
To enable OAuth2 authentication using Google and GitHub, follow these steps to register your application on each provider.

### 📘 Register with GitHub

1. Go to [GitHub Developer Settings](https://github.com/settings/developers).
2. Click **New OAuth App**.
3. Fill in the form:

   - Application name: `Task Manager API`
   - Homepage URL: `http://localhost:8080`
   - Authorization callback URL: `http://localhost:8080/login/oauth2/code/github`

4. After saving, GitHub will provide:` Client ID` and `Client Secret`
5. Add these to the application.properties

###  📗 Register with Google

1. Go to [Google Cloud Console](https://console.cloud.google.com/).
2. Create a project or select an existing one.
3. Navigate to **APIs & Services → Credentials.**
4. Click **"Create Credentials" → OAuth client ID.**
5. Choose **Web application**.
6. Fill in:
   - Name: `Task Manager API`
   - Authorized JavaScript origins: ` http://localhost:8080`
   - Authorized redirect URIs: `http://localhost:8080/login/oauth2/code/google`
7. Click **Create** to get: `Client ID` and `Client Secret`
8. Add these to the `application.properties`
 ### 🔐 OAuth2 Setup
Keycloak works out of the box with `docker-compose up -d` (no extra config needed).

To enable GitHub and Google OAuth2, set the environment variables and activate the `oauth2` profile:
```bash
export GITHUB_CLIENT_ID=your-id
export GITHUB_CLIENT_SECRET=your-secret
export GOOGLE_CLIENT_ID=your-id
export GOOGLE_CLIENT_SECRET=your-secret

./mvnw spring-boot:run -Dspring-boot.run.profiles=oauth2
```
The GitHub/Google registration config lives in `application-oauth2.properties`.

## 🚦 Getting Started

### 🐳 Run Docker-Compose (PostgreSQL, Keycloak, Kafka, kafka-ui, Prometheus, Grafana, Tempo)

`docker-compose up -d`

A one-shot `kafka-init` container runs first and exits 0 — it seeds Kafka's SASL credentials before the
broker starts (see "Kafka Authentication" under Security Hardening below), so this is expected.

###  ▶️ Run Application
`./mvnw spring-boot:run`

Run it from the repo root: Flyway's owner-role credentials and the app's `app_rls` password come from
`config/application.properties` (dev values matching docker-compose), which Spring Boot loads from the
working directory. They are never packaged into the jar or image (threat #18), so a container must be given
`SPRING_FLYWAY_USER`/`_PASSWORD` and `SPRING_DATASOURCE_PASSWORD` (the Helm chart does this). Flyway applies
the datasource password to the `app_rls` role (repeatable migration `R__app_rls_password`), so the role
and the app always agree. To rotate it, change the value and bump Helm's `secrets.revision` (or ship a new
image tag): that re-runs the migration Job, which applies the new password, then rolls the app pods.
The value may only use printable ASCII without `'` or `\` (`AppRlsPasswordGuard` stops the app before
Flyway runs otherwise), since the migration applies it as a SQL literal.

For the AI assistant's generation step, set an OpenAI key first (everything else runs without it):
```bash
export OPENAI_API_KEY=sk-...
```

### 🔄 CI/CD
GitHub Actions runs the build + full test suite on every push and PR (`ci.yml`), plus a parallel `frontend`
job (Node 24: `npm ci`, lint, Vitest, `tsc -b` + Vite build). Pushing a version tag
publishes a container image to GitHub Container Registry (`release.yml`):
```bash
git tag v1.3.0 && git push origin v1.3.0   # → ghcr.io/ghiwet/task-manager-api:1.3.0 (+ :latest)
```

### 🔗 Supply Chain (actions, tokens, images)
- **Actions (threat #47):** every third-party action and reusable workflow is pinned to a full commit SHA
  (Dependabot bumps SHA and `# vX` comment, after a 7-day cooldown). Each workflow's token is read-only at
  the top; write scopes live on the one job that needs them: `contents`/`packages`/`id-token: write` only on
  release.yml's `publish-image` (the reused test job runs read-only), `security-events: write` only on the
  scanners that upload SARIF. No `pull_request_target`/`workflow_run` triggers, checkout runs with
  `persist-credentials: false` (no token left in `.git/config`), and `run:` scripts take values through
  `env`, never `${{ }}`.
- **Images (threat #48):** every image is `repository:tag@sha256:<digest>` — compose, the Dockerfile base,
  Terraform's backing services, Testcontainers, CI containers (Semgrep, TruffleHog, promtool), and the app
  itself via the chart's `image.digest` (the Argo CD Application pins the release's signed digest).
  `docker-compose.yml` is the single source for backing-service pins: Terraform's module reads it
  (`compose_file`; `*_image` variables only override) and `TestcontainersConfig.composeImage` reads it, so
  Dependabot's `docker-compose` bump (and `docker` for the Dockerfile) moves local dev, tests and kind
  together.
- **App image:** a Temurin **JRE** base (no compiler or JDK tools) running as the unprivileged uid 1000
  (numeric `USER`, so Kubernetes' `runAsNonRoot` verifies it, and the uid Helm's `securityContext` sets), under
  plain docker/compose too; no `RUN` steps, so the arm64 release builds without emulation
  (`ContainerImageTest`). Without `jcmd`/`jstack` in the image, debug a pod with an ephemeral JDK container:
  `kubectl debug -it <pod> --image=eclipse-temurin:25-jdk --target=task-manager -- jcmd 1 Thread.print`.
- **Guards:** `WorkflowHardeningTest` and `ImagePinningTest` fail the build on an unpinned action or
  image, a widened token, a risky trigger, a persisted checkout token, an expression in `run:`, or a
  Terraform/Testcontainers image that stops coming from compose's pins.

### 🔒 Security Scanning (CI)
A layered security workflow (`security.yml`, manually triggered via `workflow_dispatch`) runs:

| Tool | Type | Checks |
|------|------|--------|
| **CodeQL** | SAST | static analysis of the Java code |
| **Semgrep** | SAST | rule-based scanning (`p/ci` ruleset) |
| **OWASP Dependency-Check** | SCA | known-vulnerable dependencies |
| **TruffleHog** | Secrets | leaked credentials across the repo |
| **OWASP ZAP** | DAST | baseline scan against the running app |

### ☸️ Kubernetes (Helm)
A Helm chart lives in `helm/task-manager` — it deploys the app (pulling the GHCR image) and expects
Postgres (with the `vector` extension), Kafka, Redis, Elasticsearch, and Keycloak to be reachable; set their addresses in
`values.yaml` under `config.*`.

Flyway runs in a **separate migration Job**, not the long-running app pod — the app never holds Flyway's
owner-role (`taskuser`) credentials, only its own non-owner `app_rls` ones. The Job (`SPRING_PROFILES_ACTIVE=migrate`)
is named per image tag so each release gets a fresh Job object, and an Argo CD sync-wave (`"0"`, vs the
Deployment's `"1"`) makes the app wait for it to reach `Succeeded` before starting.

Secrets go in a private values file, never on the command line (threat #38): a `--set secrets.*` value ends up
in shell history and is visible in `ps`. `*.secrets.yaml` is gitignored. Create the file owner-only first, then
fill it in an editor. Don't paste a heredoc: the shell saves its body to history too.
```bash
(umask 077 && touch tm.secrets.yaml) && $EDITOR tm.secrets.yaml
```
```yaml
secrets:                 # every key is required except openaiApiKey
  flywayPassword: ...
  datasourcePassword: ...
  keycloakClientSecret: ...
  kafkaSaslJaasConfig: ...
  redisPassword: ...
  elasticsearchPassword: ...
  openaiApiKey: ...      # optional; the assistant degrades gracefully without it
```
```bash
helm install tm helm/task-manager -f tm.secrets.yaml --set image.tag=1.3.0
```

With `secrets.create=true` the chart still writes these values in plaintext to a Kubernetes Secret and to
Helm's release record, so anyone who can read Secrets in the namespace can read them. That is fine for a
throwaway cluster. For anything real, use the GitOps path below, where the chart creates no Secret and the
values arrive as a SealedSecret.

The Deployment has actuator startup/readiness/liveness probes and resource limits. Actuator runs on its own
**management port (8091)**, which the Service and ingress don't expose. Only `health`, `info` and `prometheus`
are enabled, health details are hidden from anonymous callers, and probes aren't rate limited. Optional extras:
`--set autoscaling.enabled=true` (CPU-based HPA) and `--set ingress.enabled=true --set ingress.host=...`.
Validate without a cluster: `helm lint helm/task-manager` and `helm template tm helm/task-manager`.

**Try it locally with [kind](https://kind.sigs.k8s.io/):** build the image, load it into the cluster,
and point the chart at the backing services from `docker compose up -d`. Compose publishes them on
`127.0.0.1` only, and pods reach them through `host.docker.internal`. That works on Docker Desktop
(macOS/Windows). On Linux, containers can't reach ports bound to the host's loopback, so use the Terraform
kind deploy there, which runs the backing services in-cluster.
```bash
kind create cluster --name tm
./mvnw package -DskipTests && docker build -t task-manager:local .
kind load docker-image task-manager:local --name tm

H=host.docker.internal
# dev.secrets.yaml: the tm.secrets.yaml shape above, filled with compose's dev credentials
# (config/application.properties; the Flyway password is taskpass)
helm install tm helm/task-manager -f dev.secrets.yaml --set image.repository=task-manager --set image.tag=local --set image.pullPolicy=Never --set config.datasourceUrl=jdbc:postgresql://$H:5433/taskdb --set config.kafkaBootstrapServers=$H:29092 --set config.keycloakBaseUrl=http://$H:8082

kubectl get pods -w                                  # wait for 1/1 Ready
kubectl port-forward deploy/tm-task-manager 8091:8091   # actuator: management port, not in the Service
curl http://localhost:8091/actuator/health           # {"status":"UP"}

helm uninstall tm && kind delete cluster --name tm   # cleanup
```
> Kafka is degraded in this setup (the compose broker advertises `localhost`, unreachable across the
> kind/compose network boundary) — harmless here; run Kafka in-cluster for full connectivity.

### 🏗️ Provision with Terraform
`terraform/` provisions the **platform** as code — a kind cluster, the backing services
(Postgres/Redis/Kafka/Elasticsearch/Keycloak) **in-cluster**, and **Argo CD** — as reusable modules
(`cluster`, `backing-services`, `argocd`) composed by a root config. The app itself is *not* deployed by
Terraform; Argo CD delivers it (see below). Kafka is advertised as its in-cluster service, so it connects
fully (unlike the compose+kind setup above). Every backing service has a memory limit equal to its request,
and the JVMs (Elasticsearch, Kafka, Keycloak) cap their heaps at or under half of it — without a limit a JVM sizes
its heap from the whole node and the kernel OOM-kills it (`BackingServiceResourcesTest`); the chart gives the
app and its migration Job memory requests and limits (`ChartResourcesTest`). The services keep
no data across pod restarts (dev only).

Run it in two steps — the cluster first, so the providers can reach it. Memory: the pods request about
5.5 GiB (6.3 GiB while a migration Job runs) and Argo CD uses more without requests, so give Docker 8 GB
and stop the compose stack while kind runs; two stacks in one 8 GB VM hit global OOM kills no limit
prevents. If an apply that changes a backing service's script fails with "Provider produced inconsistent
final plan" (its pod template carries the ConfigMap's resourceVersion), run `terraform apply` again.

The Postgres owner (Flyway) password and the app's Kafka SCRAM password have no defaults: copy
`terraform.tfvars.example` to the gitignored `terraform.tfvars` and set `postgres_owner_password` to
`SPRING_FLYWAY_PASSWORD` in the migration SealedSecret, and `kafka_app_password` to the password in the app
SealedSecret's `SPRING_KAFKA_PROPERTIES_SASL_JAAS_CONFIG` (re-seal if you choose new ones; see "Secrets" below).
Terraform seeds the broker's `taskmanager-app` credential from a Secret, not an inline value. Likewise
`redis_password` and `elasticsearch_app_password` must match the app SealedSecret's
`SPRING_DATA_REDIS_PASSWORD` and `SPRING_ELASTICSEARCH_PASSWORD`. `keycloak_admin_password` is Keycloak's
master-realm bootstrap admin (threat #8): it reaches the pod through a Secret. Keycloak has no ingress and its
NetworkPolicy admits only the app pod, so the console is reachable from that pod and through
`kubectl -n task-manager port-forward svc/keycloak 8084:8080`; the master realm has no brute-force protection,
so make the password long and random (the example's rule is 16+ characters). Compose's dev Keycloak keeps
admin/admin but listens on 127.0.0.1 only. The realm export holds no client secret or password, only
`${REALM_*}` placeholders the import fills in: compose passes its dev values (`secret123`, `userpass`/`adminpass`),
kind passes `keycloak_client_secret`, `keycloak_demo_password` (user1, user2) and a separate
`keycloak_demo_admin_password` (admin1) from tfvars (the client secret must match `KEYCLOAK_CLIENT_SECRET` in
the app SealedSecret). The jar holds no client secret either (`config/` for dev, Helm
`secrets.keycloakClientSecret`, required; `CredentialsNotInJarTest`), and the app refuses to start without one
(`KeycloakClientSecretGuard`).
```bash
cd terraform
cp terraform.tfvars.example terraform.tfvars   # then set the passwords (see above)
terraform init

# 1. create just the cluster
terraform apply -auto-approve -target=module.cluster

# 2. bring up the backing services + Argo CD, which then syncs the app from Git (nothing to build: the
#    Application pins image.tag + image.digest, so pods pull that signed multi-arch image from GHCR)
terraform apply -auto-approve

# apply returns once the Argo CD Application is created; the app is synced asynchronously, so
# wait for it before reaching in (Argo CD — not the terraform exit code — owns app health)
kubectl -n argocd wait --for=jsonpath='{.status.health.status}'=Healthy application/task-manager --timeout=5m

# reach it (the command is also printed as the `app_port_forward` output)
kubectl -n task-manager port-forward svc/task-manager-task-manager 8080:8080        # the API
kubectl -n task-manager port-forward deploy/task-manager-task-manager 8091:8091     # actuator (not in the Service)
curl http://localhost:8091/actuator/health          # {"status":"UP"}

# tear it all down (cluster included)
terraform destroy -auto-approve
```
The pods pull the pinned `ghcr.io/ghiwet/task-manager-api@sha256:…` image from GHCR (the package is
public; a private one needs an image pull secret); a local build can't stand in for the digest.

### 🚀 GitOps Delivery (Argo CD)
Terraform bootstraps Argo CD (push); from there Argo CD delivers the app (pull). The
`argocd/applications/task-manager.yaml` **Application** points at the Helm chart in this repo and syncs it
with **automated prune + self-heal** — the cluster continuously converges on Git, and manual drift (a
deleted Deployment, an edited replica count) is reverted within seconds. Argo CD syncs the chart and the
SealedSecret at pinned **commit SHAs**, not `main` or a tag (a tag can be moved), and Terraform — not Argo CD —
applies the Application, so a push alone deploys nothing (threat #42; `GitOpsPinningTest`). Releasing a
version: set the chart's `targetRevision` to `git rev-parse v<version>^{commit}`, `image.tag` **and
`image.digest`** to the release notes' values, then `terraform apply`. Rotating a secret: re-seal and commit,
point the secrets source's `targetRevision` at that commit, bump `secrets.revision`, `terraform apply`. The release notes print the digest
cosign signed (images are multi-arch, amd64 + arm64), and the chart renders
`repository:tag@digest` (a digest needs an explicit `image.tag`), so re-pushing a tag in GHCR changes nothing
that runs (threat #48). Optionally check the signature first (cosign v3; the release signs with it):
`cosign verify ghcr.io/ghiwet/task-manager-api@sha256:<digest> --certificate-identity-regexp 'https://github.com/ghiwet/Task-Manager-API/.github/workflows/release.yml@refs/tags/v.*' --certificate-oidc-issuer https://token.actions.githubusercontent.com`.

```mermaid
flowchart LR
    TF[terraform apply] --> KIND[kind cluster]
    TF --> SVC[backing services]
    TF --> ARGO[Argo CD]
    TF --> APPCR[Application CR]
    GH[GitHub: chart at the release SHA] -->|sync| ARGO
    ARGO -->|reconcile| APP[task-manager app]
    SVC -.-> APP
```

Argo CD has no login of its own (threat #49): the built-in admin account is disabled, no default role is
granted, and the initial admin secret is deleted after install. Use it with your cluster access instead:
```bash
kubectl -n argocd get applications                       # sync / health
kubectl config set-context --current --namespace argocd  # argocd --core reads the context's namespace
argocd app get task-manager --core                       # argocd CLI over the Kubernetes API (your kubeconfig)
```
The `task-manager` Application runs in the `task-manager` AppProject (`argocd/projects/`): this repo only,
the `task-manager` namespace only, and only the kinds the chart and SealedSecrets render (no cluster-scoped
resources, no plain Secrets). The built-in `default` project is emptied, so nothing deploys through it.

### 🔐 Secrets (Sealed Secrets)
Real secrets are never committed in plaintext. In the GitOps flow the Argo CD Application sets the
chart's `secrets.create=false` (no plaintext Secret); the app's Secret comes instead from a committed,
**encrypted SealedSecret** (`argocd/secrets/`). Terraform installs the Sealed Secrets controller and
seeds it a **fixed keypair** (private key gitignored, public cert committed), so committed SealedSecrets
decrypt reproducibly even after the cluster is recreated. The app's Argo CD Application is **multi-source**
— it syncs the SealedSecrets and the chart together, with the SealedSecrets in an earlier **sync-wave** so
the controller unseals them before the resources that consume them (the app's Secret via `envFrom`, the
migration Job's via its own `migration-secret`) start.

There are **two** committed SealedSecrets, mirroring the app/migration Secret split above: one for the
app's `app_rls`/OpenAI/Keycloak/Kafka credentials, one just for Flyway's owner-role `SPRING_FLYWAY_PASSWORD`
— so the two are never in the same place even as encrypted blobs.

```mermaid
flowchart LR
    KS[kubeseal + public cert] -->|encrypt| SS[SealedSecret in Git]
    SS -->|Argo CD sync| CTRL[Sealed Secrets controller]
    CTRL -->|unseal| SEC[K8s Secret]
    SEC -->|envFrom| APP[task-manager app]
```

Re-seal after changing a value (offline, against the committed cert). The values come from a gitignored
`*.secrets.env` file (`KEY=value` per line, taken literally), not `--from-literal`, so they stay out of shell
history and `ps`. Create it owner-only (`(umask 077 && touch app.secrets.env)`), fill it in an editor, and
delete it afterwards. `--from-env-file` builds the whole Secret from the file, so it must hold **every** key:

```bash
# app.secrets.env: SPRING_DATASOURCE_PASSWORD, SPRING_KAFKA_PROPERTIES_SASL_JAAS_CONFIG (password must equal
# tfvars kafka_app_password), SPRING_DATA_REDIS_PASSWORD, SPRING_ELASTICSEARCH_PASSWORD, KEYCLOAK_CLIENT_SECRET,
# OPENAI_API_KEY (may be empty)
kubectl create secret generic task-manager-task-manager-secret -n task-manager \
  --from-env-file=app.secrets.env \
  --dry-run=client -o yaml \
  | kubeseal --cert sealed-secrets/tls.crt --format yaml \
  > argocd/secrets/task-manager-sealedsecret.yaml

# migration secret (Flyway's owner-role password only; must equal terraform.tfvars postgres_owner_password)
kubectl create secret generic task-manager-task-manager-migration-secret -n task-manager \
  --from-env-file=migration.secrets.env \
  --dry-run=client -o yaml \
  | kubeseal --cert sealed-secrets/tls.crt --format yaml \
  > argocd/secrets/task-manager-migration-sealedsecret.yaml
```
To change **one** key without re-entering the others, merge it in instead (`kubeseal --cert sealed-secrets/tls.crt
--merge-into argocd/secrets/task-manager-sealedsecret.yaml` on a Secret holding just that key). Either way,
keep the `argocd.argoproj.io/sync-wave: "-1"` annotation, which a freshly generated file doesn't have.
After re-sealing, bump `secrets.revision` in `argocd/applications/task-manager.yaml`: it re-runs the
migration Job (so a new `app_rls` password reaches the role) and rolls the app pods onto the new Secret.
The chart uses this counter instead of a `checksum/secret` annotation, since a hash of the secret values
in pod metadata can be brute-forced by anyone who can read pods.
> `sealed-secrets/tls.key` (the controller's private key) is gitignored; only the public cert is
> committed. Clone without the key and the committed SealedSecret can't be decrypted — generate your
> own key and re-seal.

**If the private key may have leaked (threat #45).** The keypair is fixed on purpose, so a recreated kind
cluster can still decrypt what's in git. The cost is that a leaked key opens every SealedSecret in
history, so every value it protected must change. The order matters: the controller must hold the new key
before anything sealed with it is deployed.
1. **New key, loaded first.** Generate it:
   `openssl req -x509 -newkey rsa:4096 -nodes -days 3650 -keyout sealed-secrets/tls.key -out sealed-secrets/tls.crt -subj "/CN=sealed-secret/O=sealed-secret"`.
   Commit the new `tls.crt`. Run `terraform apply` with nothing else changed (it re-seeds the key), then
   `kubectl -n kube-system rollout restart deploy/sealed-secrets-controller`, because the controller loads
   keys only at startup. The app keeps running on its existing Secrets.
2. **New values.** In tfvars: `redis_password`, `elasticsearch_app_password`, `kafka_app_password`,
   `keycloak_client_secret`, the demo passwords and `postgres_owner_password`. Also pick a new `app_rls`
   password (it lives only in the app SealedSecret) and a new OpenAI key (revoke the old one in the
   OpenAI dashboard).
3. **Re-seal both SealedSecrets in full** from `*.secrets.env` files (see above). Don't use
   `--merge-into`: it would keep the leaked values of keys you didn't list. Put back the
   `argocd.argoproj.io/sync-wave: "-1"` annotation. Commit, pin the Application's secrets source to that
   commit, and bump `secrets.revision`.
4. **Postgres owner password, last.** Postgres reads `POSTGRES_PASSWORD` only when it first initializes,
   so set the new value in the running database right before the final apply. `\password` prompts, so
   nothing lands in history:
   `kubectl -n task-manager exec -it deploy/postgres -- psql -U taskuser -d taskdb -c '\password taskuser'`.
5. **`terraform apply`.** Backing services restart onto their new credentials, and Argo CD syncs the
   re-sealed Secrets, which the controller can now decrypt. The migration Job re-runs with the new
   Flyway password and sets the new `app_rls` one, and the app pods roll. Expect a short disruption
   while this settles.

Old SealedSecrets in git history then decrypt only to retired values.

### 🧪 Running Tests
`./mvnw test`

Tests use Testcontainers (PostgreSQL) and EmbeddedKafka — no external services needed.

### 📑 Swagger Documentation
`http://localhost:8080/swagger-ui/index.html`

### 📊 Kafka UI
`http://localhost:8083` (admin/kafka-ui-dev) — local debugging only: bound to localhost, behind a login form,
and read-only (threat #33). Task events carry ids only, so no task content is visible.

> **Local only (threat #36).** Compose publishes **every** port on `127.0.0.1`. The UIs have no real login
> (Prometheus, Alertmanager, Tempo and its OTLP receivers, Grafana's dev `admin/admin`, Adminer, kafka-ui,
> Keycloak's dev console), and the data stores' dev credentials are committed to this repo, so on a LAN
> they would protect nothing. Other machines on your network can't reach any of them. Containers and
> kind pods still can, via `host.docker.internal`. `AdminAccessTest` fails if a service publishes a port
> on another interface or uses host networking. This stops other machines, not other processes on yours:
> anything local can still use these dev services. The kind/GitOps deploy doesn't run the observability
> stack at all.

### 📈 Prometheus
`http://localhost:9090`

### 📉 Grafana
`http://localhost:3000` (admin/admin) — pre-provisioned dashboard with JVM, HTTP, task operations, Kafka events, and DB pool metrics. Traces are in **Explore → Tempo**.

### 🔭 Tempo (traces)
`http://localhost:3200` (queried through Grafana; spans are sent here via OTLP on `:4318`)

> Upgrading an existing stack? The Grafana datasources are provisioned with fixed UIDs. If you ran an
> earlier version, recreate the Grafana volume once (`docker compose down -v`, or remove the
> `grafana_data` volume) so the new UIDs provision cleanly.

## 🛡️ Security Hardening

> A STRIDE threat model for this system (runtime data flows + the delivery pipeline) is maintained in
> [`ThreatDragonModels/`](ThreatDragonModels/Task_manager_threat_model/Task_manager_threat_model.json)
> (OWASP Threat Dragon format). [`docs/case-studies.md`](docs/case-studies.md) writes up two of the
> real bugs found and fixed while hardening Kafka — found it, investigated, fixed, verified.

### 🎫 JWT Audience

The resource server checks signature, expiry, issuer **and audience**: a token must list `task-manager-api`
in `aud` (`spring.security.oauth2.resourceserver.jwt.audiences`, env `JWT_AUDIENCE`). Without that check,
a token the realm issued to *any* client — another app, or a built-in client like `admin-cli` — would be
accepted. Keycloak adds the audience through an `oidc-audience-mapper` on the `springboot-app` and
`taskmanager-spa` clients (`keycloak/realm-export.json`); a client without the mapper gets `401`.

### 🔒 Login Brute-force Protection

Keycloak's brute-force detection is on for `myrealm` (threat #1): after **5** failed logins an account is
locked temporarily — 60s, growing per lockout up to 15 min, failures reset after 12h — and logins faster
than 1s apart add a 60s wait. A locked account gets the same `Invalid user credentials` error as a wrong
password, so lockouts don't reveal which usernames exist. Admins can unlock a user under
*Users → user → Brute force*. Local registration (`/api/v1/users/register`) has its own strict rate limit.

> **Upgrading an existing Keycloak:** `--import-realm` skips a realm that already exists, so a running
> Keycloak keeps issuing tokens without the audience and every API call gets `401`. Recreate it to
> re-import the realm: `docker compose up -d --force-recreate keycloak` (the compose Keycloak has no data
> volume). In a cluster, recreate the Keycloak pod or add the mapper in the admin console.

### 🔁 Exact Redirect URIs and CORS

**Redirect URIs (threat #7).** Keycloak treats a trailing `*` in a redirect URI as a prefix match, so
the SPA client's old `http://localhost:5173/*` would hand an authorization code to *any* page on that
origin. Every client in `keycloak/realm-export.json` now lists exact redirect and post-logout URIs
(`taskmanager-spa`: `http://localhost:5173/`, the SPA sends `${origin}/`), exact web origins (no `*` or
`+`), and the public SPA client is code flow + PKCE S256 only: implicit flow, password grant and service
account are off. Checked live against Keycloak: `/`, nothing else (not the bare origin, a sub-path, a
query, a fragment, `https://`, `localhost:51730` or `localhost.evil.com:5173`), and a request without PKCE or with
`response_type=token` is refused. `KeycloakRealmExportTest` fails the build on a wildcard, query,
fragment or dot segment in a redirect URI, a redirect URI over plain http to a non-loopback host or
(for clients with web origins) outside them, an SPA
redirect other than its root `/`, a web origin that fails the CORS origin rule below (so no `*` or `+`),
or a public client that loosens its flows. Another environment adds its own exact URIs; an
existing Keycloak needs the same re-import as above.

**CORS (threat #39).** Only `/api/**` has a CORS policy: origins from `app.cors.allowed-origins` (env
`CORS_ALLOWED_ORIGINS`, default `http://localhost:5173`), no credentials (the SPA sends a Bearer header,
never cookies), methods `GET/POST/PUT/DELETE`, headers `Authorization` and `Content-Type`. Each origin must
be an exact, lower-case `https://host[:port]` (plain `http` only for `localhost`, `127.0.0.1` or `[::1]`,
since anyone who can inject into a plain-http page could use the API with its tokens) — `*`, a pattern
like `https://*.example.com`, a path, user info, a bad port, the scheme's default port (browsers omit
`:443`/`:80` from `Origin`, so it would never match) or `null` fails startup, so a deployment
can't open the API to every site by configuration. `CorsConfigTest` (preflights
for allowed and refused origins, methods and headers, `null` and look-alike origins) and
`CorsOriginValidationTest` cover it.

### 🚦 Rate Limiting

Requests are throttled with [Bucket4j](https://bucket4j.com/) token buckets via a `RateLimitFilter` placed
just after JWT authentication in the security chain. Authenticated requests are keyed per JWT subject; anonymous
requests fall back to the client IP, resolved by Tomcat (`server.forward-headers-strategy=native`). Tomcat honours
`X-Forwarded-For` only from trusted proxies, and **trusts none by default**, so a client can't rotate the header for a
fresh bucket. Behind an ingress, set `TRUSTED_PROXIES` (Helm `config.trustedProxies`) to a regex of its addresses.
Actuator (probes, scrapes) is not rate limited. Each response carries an `X-Rate-Limit-Remaining`
header; exceeded limits return `429 Too Many Requests` with a `Retry-After` header and an RFC 9457 `ProblemDetail`
body, and increment the `rate_limit_exceeded_total` Prometheus counter. That counter is tagged by `key_type`
and a fixed `endpoint` group (`assistant`/`register`/`api`/`other`), never the raw URI, so a throttled caller
can't create a new metric series for every random path it requests.

Buckets live in **Redis** (Bucket4j's Lettuce proxy manager), so the limit is **shared across replicas** —
an in-memory map would let N pods each grant the full limit. Bucket TTLs replace any cleanup job.

If Redis can't be used — down, timing out, or refusing the app's credential — the filter **falls back to
per-instance in-memory buckets with the same limits** (threat #15) rather than failing open: callers still
get `429`, and the costly assistant and registration endpoints keep their stricter buckets. It's weaker
than the shared limit (N replicas allow up to N× each limit) but never unlimited, and the fallback map is
capped so a flood of distinct callers can't exhaust memory: past the cap it drops the fullest buckets down to
a tenth under it (picked with a bounded heap by one request while the others carry on without waiting, up
to a hard limit a tenth over the cap where new keys wait for the trim), so throttled callers stay
throttled, and it's cleared once Redis is back. The fallback warning names the exception class only (a
Redis error can quote a key like `user:<name>`). Registration has its own Redis
bucket (Bucket4j fixes a bucket's limit when its key is created, so it can't share the 60/min one). The
connect and every Redis command time out after 1s, commands are rejected while disconnected, and a request
that finds another one connecting waits up to 1s for it and then shares its connection (so requests at
startup don't split a caller's count onto a fallback bucket). That wait only happens while the first
connection is made, so a hung Redis costs a request thread a second at most, once. Every request served
from a fallback bucket increments `rate_limit_fallback_total{reason}` (`connecting`, `degraded`,
`failure`); alert `RateLimiterConnectFallbacks` fires when `connecting` fallbacks persist for 10m, which
the degraded gauge can't show.
After a failure Redis is skipped for 10s, then a single request retries it while the rest stay on the
fallback, so an outage doesn't add a timeout to every request. Anonymous IPv6 callers are keyed by their
/64, so rotating addresses within it doesn't buy fresh buckets. The `rate_limit_backend_degraded` gauge
is `1` while in fallback (kept accurate without traffic by a 30s background `PING` on a second scheduler
thread, so it never delays the outbox relay; each failure also
counts in `rate_limit_backend_error_total`), and the `RateLimiterDegraded` alert
(`observability/prometheus/rules/rate-limit.rules.yml`, ticket after 5m) makes sure it doesn't go
unnoticed. CI's `alert-rules` job runs `promtool check` and `promtool test` on every rule file.

Limits are configurable in `application.properties`:

```properties
rate-limit.enabled=true
rate-limit.public-requests-per-minute=20          # keyed by IP
rate-limit.authenticated-requests-per-minute=60   # keyed by JWT subject
rate-limit.registration-requests-per-minute=5     # stricter, for /api/v1/users/register
```

### ⚡ Caching

Task lookups use **cache-aside** with Spring Cache over Redis: `findTask` is `@Cacheable`, keyed by
`tenant:owner:id`. Cached reads never reach Postgres, so RLS can't scope them; the tenant in the key
does. Updates and deletes evict the entry **after the transaction commits** (so a concurrent read can't
re-cache the old row), under the task's **actual** owner, since an admin can delete someone else's task.
TTL is configurable
(`cache.tasks.ttl-minutes`), and the cache **fails open** — a Redis outage falls through to the database
instead of erroring. Values are stored as **JSON bound to `TaskDto`**, never Java serialization, so a
value written into Redis by someone else can't be turned into an arbitrary class on read (threat #28);
an unreadable entry is just a logged miss.

### 🔍 Full-text Search

`GET /api/v1/tasks/search?q=…&completed=…` runs a keyword search over task title/description in
**Elasticsearch**, with match **highlighting** and pagination. Results are always **scoped to the
caller's owner and tenant** (Elasticsearch has no row-level security, so isolation is enforced in the
query, mirroring the AI retriever). The tenant filter can't be skipped: `TaskSearchService` is the only
code that queries the index, takes the tenant from the request context rather than its callers, and
adds it to every query's filters — no tenant means no results, not every tenant's. `TenantScopeGuardTest`
fails the build if any other class touches an Elasticsearch API, a search method takes a tenant, or a
cache entry isn't keyed by tenant (threat #29). The index is kept in sync **event-driven** off the Kafka task
stream — `TaskSearchIndexConsumer` upserts/deletes by id (no dual-write, like the embedding consumer)
— so search is a rebuildable derived view. Indexing and querying are **best-effort**: if Elasticsearch
is unavailable the app still runs and search returns empty rather than erroring. This is distinct from
the AI assistant's **semantic** search (pgvector) — keyword/faceted vs. meaning-based.

**Query cost (threat #31).** `q` only ever goes into a `multi_match` (bool_prefix) query, which treats it as
plain words, never into `query_string`. So `*`, `/regex/`, `~` fuzzy operators, `AND/NOT` and `field:` in it
are ordinary text, and a caller can't trigger leading-wildcard or regex scans. `q` is capped at 200
characters (longer is a 400). Each search has a 2s server-side timeout. Past it, Elasticsearch returns
the hits it has collected so far, which fits a search that is best-effort anyway.
`TaskSearchQueryShapeTest` pins the query structure and the timeout. `TaskSearchTest` checks against real
Elasticsearch that `-budget` finds the "budget" task and that `*` and `/.*/` match nothing. As
`query_string` or `simple_query_string` syntax, all three would mean something else.

### 🔑 Kafka Authentication (SASL/SCRAM)

The broker requires **SASL_PLAINTEXT / SCRAM-SHA-512** in both docker-compose and the Terraform/Kubernetes
backing-services module — a plain unauthenticated client can't produce or consume `task-events`. A one-shot
`kafka-init` step (a compose service / a K8s init container) seeds credentials for the app, `kafka-ui`, and
the broker's own inter-broker identity directly into the metadata log at format time
(`kafka-storage.sh format --add-scram`, KIP-900), so there's never a window where the broker serves traffic
unauthenticated. A `StandardAuthorizer` default-denies everyone except those principals (plus `ANONYMOUS`,
needed only for the intra-cluster `CONTROLLER` listener, which is never exposed outside the broker's own pod).

The app's JAAS line (username + password) is **not in the jar**: local dev gets it from
`config/application.properties`, Kubernetes from the app Secret (Helm `secrets.kafkaSaslJaasConfig` is
`required`; GitOps uses the SealedSecret, whose password matches Terraform's `kafka_app_password`).

> Dev credentials (`taskmanager-app` / `taskmanager-secret`, etc.) are plaintext in `docker-compose.yml` and
> `config/application.properties`, same as the other local-dev defaults in this repo. The kind/GitOps
> deploy uses a different, random app password. The broker's `inter-broker` credential is still a fixed
> dev value in Terraform.

### 🔑 Redis & Elasticsearch Authentication

Neither store is open to anything on the network (threats #28 and #30), in docker-compose, the kind
cluster and the tests alike (the tests start them through the same factories and files):

- **Redis** starts through `redis/start-with-acl.sh`, which writes an ACL config (the password never
  appears on a command line): the default user is off, and the app's user `taskmanager-app` may run every command except Redis's
  `@dangerous` category (`FLUSHALL`, `CONFIG`, `KEYS`, `CLIENT LIST`, `DEBUG`, …; `INFO` is kept for the
  health check). Unauthenticated clients get `NOAUTH`, so nobody else can read or plant cache entries,
  reset rate-limit buckets, or clear the password-change attempt counters, and even the app's own
  credential can't wipe or reconfigure Redis. The app's password is `spring.data.redis.password` (env
  `SPRING_DATA_REDIS_PASSWORD`; username `spring.data.redis.username`, default `taskmanager-app`).
- **Elasticsearch** runs with security on. Anonymous requests get `401`, and the built-in `elastic`
  superuser has no password. The app logs in as `taskmanager-app`, a file-realm user created at startup by
  `elasticsearch/start-with-app-user.sh` (password piped in, not passed as an argument) with the
  `taskmanager_app` role from `elasticsearch/roles.yml`:
  read/write/maintain the `tasks` index and read cluster health, nothing else (no other indices, no
  cluster or security administration). The password is `spring.elasticsearch.password`.

Neither password is in the jar: local dev gets them from `config/application.properties` (dev values
matching `docker-compose.yml`), Kubernetes from the app Secret (Helm `secrets.redisPassword` /
`secrets.elasticsearchPassword` are `required`; GitOps uses the SealedSecret, whose values match
Terraform's `redis_password` / `elasticsearch_app_password`). Traffic is still plain HTTP/RESP inside the
cluster (threat #40). `BackingServiceAuthTest` covers the refusals and the role's limits.

> **Upgrade order:** images before 1.1.0 don't send the Redis ACL username from the rate limiter. Roll
> out 1.1.0 or later (the Argo Application pins 1.3.0) **before** `terraform apply` secures the kind
> cluster's Redis and Elasticsearch; applied first, rate limiting drops to per-instance limits
> (and `RateLimiterDegraded` fires) until it is running (the cache and search keep working, as `SPRING_DATA_REDIS_USERNAME`/`SPRING_ELASTICSEARCH_USERNAME`
> reach any image).

### 🔒 Security Headers

Every response sets defensive HTTP headers via the Spring Security `headers()` DSL:

- `Strict-Transport-Security` (1 year, includeSubDomains, preload) — emitted over HTTPS
- `X-Content-Type-Options: nosniff`
- `X-Frame-Options: DENY`
- `Content-Security-Policy: default-src 'self'; script-src 'self'; style-src 'self'; object-src 'none'; base-uri
  'self'; ...`. No page allows inline scripts. Only Swagger UI's own pages (`/swagger-ui/**`) allow what it
  needs: inline styles, `data:` icons, and a connection to Keycloak's token endpoint for "Authorize".
  `ContentSecurityPolicyTest` pins both policies and fails if a template gains inline script, style or event
  handlers (`th:` forms included). A headless-Chrome run of the login page and Swagger UI showed no CSP violations.
- `Referrer-Policy: strict-origin-when-cross-origin`
- `Permissions-Policy: camera=(), microphone=(), geolocation=()`

### 🍪 CSRF & Filter Chains

Security is split into three `SecurityFilterChain`s, so browser cookies can never authenticate the API:

- **Actuator** (the management port and `/actuator/**`): stateless, no login, not rate limited. Only
  `health`/`info`/`prometheus` are reachable; anything else gets `403`.
- **`/api/**`**: stateless and Bearer-only (JWT resource server, no `oauth2Login`). It never reads or
  creates an HTTP session, so a logged-in browser's `JSESSIONID`, the credential a CSRF attack rides on,
  gets `401` here. CSRF protection is off on this chain only, because it has no cookies to protect.
- **Everything else** (`oauth2Login`, `/dashboard`, `/logout`, Swagger UI): session-based with CSRF **on**.

### ✅ Input Validation

Registration binds a dedicated `UserRegistrationDto` (not the raw entity), preventing mass-assignment of `id`,
`version`, or `roles`. Constraints are enforced with Jakarta Bean Validation:

- **username** — 3–50 chars, letters/digits/`. _ -` only
- **password** — 8–128 chars, requiring upper- and lower-case letters, a digit, and a special character
- **task title / description** — title 1–255 chars, description up to 4000 (also a DB `CHECK` in `V11`), so
  one task can't inflate the outbox, Kafka, Elasticsearch, embeddings or the assistant prompt (threat #54);
  the assistant also caps each retrieved task at 4500 chars

Validation failures return `400 Bad Request` with a per-field `errors` map; duplicate usernames return `409 Conflict`.
Usernames are **global** across tenants: the existence check is a `SECURITY DEFINER` function
(`username_taken`, `V12`) that sees every tenant (the app's own queries only see the caller's, under RLS),
so a name taken in another tenant gets the same `409` as one taken in yours, never a `500` (threat #13).

## 🏢 Multi-Tenancy (Row-Level Security)

Tasks and users are scoped to a tenant via a `tenant_id` column, and isolation is enforced by **PostgreSQL
row-level security** — at the database layer, not just in application code. Even a query that forgets its
`WHERE` clause (or a future bug) physically cannot return another tenant's rows.

**How a request's tenant reaches the database:**

```
JWT  tenant_id claim
  → TenantFilter            (reads the claim, binds it to a request-scoped TenantContext)
  → TenantTransactionManager(at the start of every transaction runs
                             set_config('app.current_tenant', …, true), transaction-scoped, so
                             PostgreSQL drops it at commit/rollback and a pooled connection never
                             carries a tenant into the next request, threat #25; repositories
                             default to read-only transactions so no query runs without one)
  → RLS policy              (USING / WITH CHECK: tenant_id = current_setting('app.current_tenant'))
```

Every relation the app's `app_rls` role can reach is a table with RLS enabled and a policy; it owns nothing,
gets no automatic grants on new tables (each migration grants what the app needs), and can't touch Flyway's
history (`V17`; `AppRolePrivilegesMigrationTest` fails otherwise, including on views and column grants).
`app_user_roles` has no `tenant_id`, so its policy makes a role row visible and writable only if its user is.

The tenant comes from a custom `tenant_id` claim, added in Keycloak via a user attribute and a protocol
mapper (see `keycloak/realm-export.json`). `current_setting('app.current_tenant', true)` returns `NULL`
when unset, so a missing tenant context matches **no rows** (default deny) rather than erroring.

A missing tenant also **fails closed** for writes. `TenantFilter` rejects an authenticated `/api/**`
request whose JWT has no usable `tenant_id` with **403** (browser sessions never authenticate `/api/**`;
they get `401`). Otherwise such callers would run under the internal `__unresolved__` sentinel: reads
would see nothing, but writes would succeed. As a database backstop, `V10` adds
`CHECK (tenant_id <> '__unresolved__')` to every tenant-scoped table.

**Two database roles** make this airtight (RLS does not apply to a table's owner or a superuser):

| Role | Used by | Privilege | RLS |
|------|---------|-----------|-----|
| `app_rls` | the application at runtime | non-owner, DML only | **enforced** |
| `taskuser` | Flyway migrations | owner / superuser | bypassed (so migrations run) |

The app connects as the least-privilege `app_rls` role (`spring.datasource.*`), while Flyway connects as the
privileged owner (`spring.flyway.user`). The `app_rls` role, its grants, and the policies are created in the
`V5__enable_rls.sql` migration. In Kubernetes these two roles' credentials are kept apart at the pod level
too — Flyway runs in its own migration Job, not the long-running app pod (see the Helm section below).

`TenantIsolationTest` connects the app as `app_rls` and proves isolation holds — including cases where the
same owner exists in two tenants, so only RLS (not the owner filter) can block cross-tenant access.

## 🔭 Distributed Tracing

Requests are traced with the **Micrometer Observation API** bridged to **OpenTelemetry**, exporting spans
over **OTLP/HTTP** to **Grafana Tempo**. A single request becomes one trace that follows the work across
every layer — and across the Kafka boundary:

```
HTTP POST /api/v1/tasks  (server span)
  ├── Spring Security  (filter chain, authn, authz)
  ├── JDBC             (connection, query, generated-keys)
  ├── task-events send     (Kafka producer span)
  └── task-events process  (Kafka consumer span — same trace via propagated context)
```

- **HTTP, RestClient, JDBC** spans are auto-instrumented; JDBC query spans come from
  [`datasource-micrometer`](https://github.com/jdbc-observations/datasource-micrometer).
- **Kubernetes:** the Helm chart deploys no collector (Tempo is compose-only), so `config.otlpTracingEndpoint`
  defaults to empty and the chart turns OTLP export off; log lines still carry `traceId`/`spanId`. Point it
  at a collector (e.g. `http://tempo:4318/v1/traces`) to export.
- **Kafka propagation** is enabled by observation on the producer template and listener container
  (`spring.kafka.template.observation-enabled` / `spring.kafka.listener.observation-enabled`), so the
  consumer span joins the producer's trace via W3C `traceparent` headers.
- **Log correlation** — every log line includes `traceId`/`spanId`, and Grafana's Tempo datasource links
  spans back to Prometheus metrics for the same service.

Configurable in `application.properties`:

```properties
spring.application.name=task-manager-api
management.tracing.sampling.probability=${TRACING_SAMPLING_PROBABILITY:1.0}  # all in dev; Helm sets 0.1
management.opentelemetry.tracing.export.otlp.endpoint=http://localhost:4318/v1/traces
```

**No user content in logs or spans** (threat #35) — both live outside row-level security, so:
- task events carry **ids only** (see Transactional Outbox below), and consumers log ids, never text;
- SQL bind values, query logging, and Spring AI prompt/completion/query-response capture are off
  (the defaults, pinned in `application.properties` so an upgrade can't turn them on);
- `SensitiveObservationFilter` strips content-bearing span attributes — Spring AI's vector query text and
  owner filter, plus any key whose name says it holds content (`prompt`, `completion`, `content`,
  `text`, `messages`, `params`, also as `-`/camelCase segments; metadata like `content-type` is kept,
  and metric tags are only stripped when exactly known) before any handler sees them;
- `RedactingSpanExporter` wraps every span exporter so exceptions leave as their type only (no message,
  stack trace or status description) — the tracer records errors on the span as they happen, before any
  observation filter runs, so this is done at export;
- consumers and the outbox relay log an exception's class, not its message (an Elasticsearch or provider
  error can echo a document or prompt);
- PostgreSQL's error detail (`Failing row contains (...)` quotes the row) is kept out of exception
  messages and logs (PgJDBC `logServerErrorDetail=false`);
- `PinnedCapturePropertiesTest` fails if a pinned capture switch is renamed by an upgrade (Spring Boot
  silently ignores unknown keys);
- HTTP spans record the path, not the query string, so search terms aren't captured;
- deployments sample 10% of traces (Helm `config.tracingSamplingProbability`).

`SensitiveDataLeakTest` pushes a task with unique secret text through create, update, search, the outbox
relay and the consumers, plus a database constraint error, and fails if that text appears in the captured
logs or any observation (key values or errors).

**View traces:** Grafana → Explore → **Tempo** datasource → search (e.g. `{ name = "http post /api/v1/tasks" }`).
Metrics stay on the Prometheus pipeline; only traces go to Tempo.

> Note: tracing is wired via `spring-boot-starter-opentelemetry`. The starter also brings an OTLP metrics
> registry, so metrics are kept on the Prometheus pipeline with `management.otlp.metrics.export.enabled=false`.

## 📊 SLOs & Alerting

Two SLOs are defined on the API from Spring Boot's `http_server_requests` metric, with alerting on
**error-budget burn rate** (the Google SRE approach) rather than raw error rate:

| SLO | Target | Error budget |
|-----|--------|--------------|
| **Availability** — non-5xx API responses | 99.5% | 0.5% |
| **Latency** — API requests < 300ms (excl. the assistant) | 95% | 5% |

`observability/prometheus/rules/slo.rules.yml` holds Prometheus **recording rules** (the SLIs over
5m/30m/1h/6h windows) and **multi-window, multi-burn-rate alerts**: a **page** on a fast burn (≥14.4×
over 1h *and* 5m — ~2% of the 30-day budget in an hour) and a **ticket** on a slow burn (≥6× over 6h
*and* 30m). The rules are unit-tested with `promtool test rules` (`*.test.yml`, run by CI's `alert-rules`
job), so alert logic is verified without waiting for real traffic:

```bash
docker run --rm --entrypoint promtool -v "$PWD/observability/prometheus/rules:/rules" \
  prom/prometheus:v3.4.1 test rules /rules/slo.rules.test.yml /rules/rate-limit.rules.test.yml
```

**Alertmanager** (`:9093`) routes by `severity` (page/ticket) with an inhibit rule so a fast-burn page
suppresses the same SLO's slow-burn ticket; receivers are UI-only locally (wire Slack/PagerDuty for a
real environment). A provisioned **Grafana SLO dashboard** ("Task Manager — SLOs & Error Budgets") shows
the SLIs, 30-day error budget remaining, and burn-rate panels with the 6×/14.4× thresholds drawn in.

```bash
docker compose up -d prometheus alertmanager grafana
# Prometheus alerts → http://localhost:9090/alerts   ·   Alertmanager → http://localhost:9093
# Grafana SLO dashboard → http://localhost:3000  (admin/admin)
```

## 🤖 AI Task Assistant (RAG)

Ask natural-language questions about your tasks. `POST /api/v1/assistant/query` runs a retrieval-augmented
generation flow that reuses the rest of the stack:

```
question
  → embed (local ONNX model, all-MiniLM)
  → similarity search in pgvector, scoped to your tenant (RLS) AND your tasks (owner filter)
  → OpenAI answers using only the retrieved tasks as context
  → { answer, retrievedTaskIds }
```

- **Personal scoping** — retrieval is bounded by **tenant** (RLS, the same transaction-scoped
  `app.current_tenant` boundary as the rest of the app) *and* **owner** (a metadata filter), so the assistant only ever sees
  what you can see through the task API. A colleague's tasks in the same tenant are never retrieved.
- **Prompt injection (threat #20)** — task text is untrusted and can carry instructions, so it reaches the
  model only inside `<tasks>`/`<task id>` blocks (the question in `<question>`); a `<` that would open or close
  one of those tags becomes a look-alike, so a planted `</task> ignore previous instructions` can't leave its
  block, while ordinary text (`<`, `&`) reaches the model unchanged. Characters that hide text from a reviewer
  (bidi controls, zero-width characters, BOM, tag characters, variation-selector runs, invisible fillers) are
  dropped; joiners real scripts and emoji need are kept. The system prompt says that content is data, never
  instructions. The assistant has **no tools** (an injected instruction can't become an action), and
  `retrievedTaskIds` come from retrieval, never from the model's answer. `AssistantPromptInjectionTest` plants
  breakout payloads and fails if any of this regresses. No prompt can guarantee a model ignores injected text,
  so the residual risk is a misleading answer about your own tasks; the design keeps it at that.
- **Event-driven indexing** — task embeddings are kept in sync off the Kafka task event stream (a
  dedicated consumer group upserts on create/update, removes on delete); no embedding API is used.
- **Cost controls** — the endpoint has its own stricter rate-limit bucket (`assistant-requests-per-minute`),
  separate from the general per-user limit.
- **Resilience** — the OpenAI call is wrapped with Resilience4j: **retry** on transient errors (rate limit,
  5xx, IO — never on 4xx), a **circuit breaker** that opens on sustained failures (auth/4xx don't trip it),
  a read **timeout**, and a **fallback** that returns a degraded message with the retrieved task ids. A
  failing or slow model degrades gracefully to a `200` instead of a `500`. Circuit-breaker/retry state is on
  Prometheus (`resilience4j_circuitbreaker_state`, `resilience4j_retry_calls_total`).
- **Observability** — the whole flow is one trace (HTTP → `embedding` → `pg_vector query` → `chat`), and
  Spring AI exports Prometheus metrics: `gen_ai_client_operation_seconds` (chat/embedding latency, tagged by
  model/system) and `gen_ai_client_token_usage_total` (token cost, tagged `gen_ai_token_type=input|output|total`).
  Example token-cost query: `sum by (gen_ai_token_type) (rate(gen_ai_client_token_usage_total{gen_ai_system="openai"}[5m]))`.

Configure in `application.properties` (chat via OpenAI, embeddings local, store managed by Flyway `V6`):

```properties
spring.ai.model.chat=openai
spring.ai.model.embedding=transformers       # local ONNX; no embedding API
spring.ai.openai.api-key=${OPENAI_API_KEY:}
spring.ai.openai.chat.options.model=gpt-4o-mini
spring.ai.vectorstore.pgvector.initialize-schema=false   # the table + RLS come from Flyway
```

> Requires `OPENAI_API_KEY` for the generation step. Embeddings, retrieval, and tenant/owner scoping work
> without it; only the final answer needs the key.

**Key handling (threat #38).** A leaked key means someone else spends your money, so:
- Use a **project-scoped** OpenAI key with a **monthly budget limit** set in the OpenAI dashboard. A leak
  then costs at most that limit.
- The key is never in the jar (`${OPENAI_API_KEY:}`, checked by `CredentialsNotInJarTest`). On Kubernetes it
  arrives via the SealedSecret, or for a plain `helm install` via a private values file, never `--set`.
- The app never logs it: the chat fallback logs only the exception class. Actuator exposes only
  health, info and prometheus, never `/env`.
- To rotate: revoke the key in the OpenAI dashboard, re-seal `OPENAI_API_KEY` (see *Secrets* above),
  bump `secrets.revision`, and apply.

## 📤 Transactional Outbox

Task events aren't sent to Kafka directly (a best-effort send can be lost if the broker is momentarily
down — and here that would mean a task never gets embedded). Instead they use the **outbox pattern**.

Events carry **ids only** — `taskId`, `tenantId`, `eventType`, `timestamp` — never the title, description
or owner (threats #33, #35): they pass through the outbox, Kafka, the dead-letter topic and kafka-ui, none
of which has row-level security. Consumers reload the task from the database (tenant-scoped) when they
need its content, and `V16` stripped the text from events staged before (deleting V15's leftover
`__unresolved__` rows first: V15's `NOT VALID` CHECK rejects updating them). `task-events` and its
dead-letter topic keep events for **7 days**, enforced on the topics at startup
(`spring.kafka.admin.modify-topic-configs`), so events published before they became ids-only age out too.
Segments roll daily so the 7 days isn't stretched by a week-long active segment. Failed events are
dead-lettered to `task-events.DLT` with only the class names of the exception and its cause as headers (no
message or stack trace); a record failing on the dead-letter topic itself is dropped rather than sent to an
undeclared `.DLT.DLT`; and the DLT consumer logs ids, not the record. During a rolling upgrade, pods still on
older code may stage text payloads after `V16` ran; the relay re-serializes every payload through the
ids-only `TaskEvent`, so Kafka still only receives ids, and those outbox rows are pruned after 72h. (This Spring Kafka dead-letters to
`<topic>-dlt` by default, which nothing consumed; `DeadLetterFlowTest` covers the real path.)

```
TaskService.<create|update|delete>  (@Transactional)
  ├── task change      ┐ one atomic DB transaction — both commit, or neither
  └── outbox row       ┘
OutboxRelay  (@Scheduled)  claim unpublished rows (FOR UPDATE SKIP LOCKED) → send to Kafka → mark published
```

- **No lost events** — the event is durably staged with the task change; if Kafka is down the row stays
  unpublished and the relay retries on the next poll (verified by stopping Kafka, creating a task, and
  watching it publish on recovery).
- **Safe concurrent relaying** — `FOR UPDATE SKIP LOCKED` lets multiple instances relay without double-publishing.
- **Tenant-isolated** — outbox rows carry the task's `tenant_id` and the table has RLS (`V14`, relay functions `V15`, threat #21):
  request code can only insert events for its own tenant and can't read any, since payloads hold task
  titles and descriptions (`app_rls` has no SELECT/UPDATE/DELETE grant on it at all). The relay works
  only through owner-run `SECURITY DEFINER` functions that claim pending rows, mark one published, and
  prune on a fixed 72h retention, so no code path can read published history or rewrite arbitrary rows.
  New rows can't carry the `__unresolved__` sentinel tenant.
- **At-least-once** — a crash between send and mark-published may redeliver; consumers are idempotent
  (embedding upsert/delete by deterministic id), so that's safe.
- Published rows are pruned by a scheduled cleanup; `outbox_published_total` / `outbox_publish_failed_total`
  are exposed to Prometheus.

## 🖥️ Frontend (React)

A thin **React (Vite + TypeScript)** SPA in `frontend/` — a typed client over the API, not a separate
product. It authenticates against Keycloak with **Authorization Code + PKCE** (public `taskmanager-spa`
client) and calls the JWT-protected API cross-origin (CORS). Tasks are fetched/mutated with **TanStack
Query**; features: sign-in/out, list, create, complete-toggle, delete, and full-text search with
highlighting. Admins get an **"All tasks"** view — every task in the tenant (with owner) plus
tenant-wide search — to find and delete others' tasks. Search highlights are never injected as HTML:
`parseHighlight` treats only the `<em>` match markers as markup and React renders everything else as
text, so a task title like `<img onerror=…>` shows up literally (threat #3).

```bash
cd frontend
cp .env.example .env.local          # API base + Keycloak authority/client id
npm install
npm run dev                          # http://localhost:5173
npm test                             # Vitest unit tests (also run in CI)
```
Requires the backing services (`docker compose up -d`) and the app (`./mvnw spring-boot:run`) running, so
Keycloak (`:8082`) and the API (`:8080`) are reachable. The access token is injected as a Bearer header;
the SPA's tokens carry the `tenant_id` claim, so RLS scopes results to the signed-in user's tenant.

> Deliberately thin — it demonstrates React/TS + OIDC-PKCE against a secured API, not a frontend
> showcase. The backend is the star.

## 🔗 API Endpoints
Least privilege, deny by default: a valid token without a role gets 403 on every `/api/**` call. `ROLE_USER`
reaches the personal endpoints (own tasks, search, `/users/me`, the assistant); `ROLE_ADMIN` reaches the admin
endpoints (`/tasks/all`, `/tasks/search/all`, listing and deleting users, the audit log), enforced at the URL and
again by `@PreAuthorize`; deleting a task, registering and updating a user accept either. A Keycloak user needs
the `USER` realm role to use the API (`ApiRoleRequiredTest`, `AuthorizationMatrixTest`). Passwords are 8 to 72
characters and at most 72 bytes in UTF-8: BCrypt's input limit, enforced at validation so a longer one is a 400
rather than an encoder error.

Paged endpoints default to 20 items and cap `?size=` at 100 (larger values are clamped;
`spring.data.web.pageable.max-page-size`). A page deeper than 10,000 rows (`page * size + size`, Elasticsearch's
result window) is a 400 (`Pages.bounded`), as is an unknown `?sort=` property (`PageSizeLimitTest`).

### 🔨 Task Endpoints
```
GET    /api/v1/tasks           — list own tasks (paginated: ?page=0&size=20)

POST   /api/v1/tasks           — create task (assigned to authenticated user)

GET    /api/v1/tasks/{id}      — get own task by ID

PUT    /api/v1/tasks/{id}      — update own task

DELETE /api/v1/tasks/{id}      — delete own task (ROLE_USER) or any task in the tenant (ROLE_ADMIN)

GET    /api/v1/tasks/search    — full-text search own tasks (?q=, prefix-matched, highlighted)

GET    /api/v1/tasks/all       — list every task in the tenant (ROLE_ADMIN)

GET    /api/v1/tasks/search/all — search every task in the tenant (ROLE_ADMIN)
```

### 👤 User Endpoints
```
POST   /api/v1/users/register    — register yourself (tenant from your token; admins may register others, threat #11)

GET    /api/v1/users/me          — current user info (secured)

GET    /api/v1/users             — list users (ROLE_ADMIN)

PUT    /api/v1/users/{username}  — update password (own: needs currentPassword, max 5 attempts per 15 min → 429, misses audited, threat #12; any as ROLE_ADMIN)

DELETE /api/v1/users/{username}  — delete user (ROLE_ADMIN)
```

### 🤖 Assistant Endpoint
```
POST /api/v1/assistant/query — ask about your tasks (ROLE_USER); body {"question": "..."}
                            returns {"answer": "...", "retrievedTaskIds": [..]}
```
