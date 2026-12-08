# 🚀 CI/CD and Deployment

[← Back to the README](../README.md)

Build, release and supply chain; the Helm chart; Terraform on kind; GitOps with Argo CD; Sealed Secrets.

## 🔑 Credentials outside the jar

Run the app from the repo root (`./mvnw spring-boot:run`): Flyway's owner-role credentials and the app's `app_rls` password come from
`config/application.properties` (dev values matching docker-compose), which Spring Boot loads from the
working directory. They are never packaged into the jar or image (threat #18), so a container must be given
`SPRING_FLYWAY_USER`/`_PASSWORD` and `SPRING_DATASOURCE_PASSWORD` (the Helm chart does this). Flyway applies
the datasource password to the `app_rls` role (repeatable migration `R__app_rls_password`), so the role
and the app always agree. To rotate it, change the value and bump Helm's `secrets.revision` (or ship a new
image tag): that re-runs the migration Job, which applies the new password, then rolls the app pods.
The value may only use printable ASCII without `'` or `\` (`AppRlsPasswordGuard` stops the app before
Flyway runs otherwise), since the migration applies it as a SQL literal.

## 🔄 CI/CD
GitHub Actions runs the build + full test suite on every push and PR (`ci.yml`), plus a parallel `frontend`
job (Node 24: `npm ci`, lint, Vitest, `tsc -b` + Vite build). Pushing a version tag
publishes a container image to GitHub Container Registry (`release.yml`):
```bash
git tag v1.4.1 && git push origin v1.4.1   # → ghcr.io/ghiwet/task-manager-api:1.4.1 (+ :latest)
```

## 🔗 Supply Chain (actions, tokens, images)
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

## 🔒 Security Scanning (CI)
A layered security workflow (`security.yml`, manually triggered via `workflow_dispatch`) runs:

| Tool | Type | Checks |
|------|------|--------|
| **CodeQL** | SAST | static analysis of the Java code |
| **Semgrep** | SAST | rule-based scanning (`p/ci` ruleset) |
| **OWASP Dependency-Check** | SCA | known-vulnerable dependencies |
| **TruffleHog** | Secrets | leaked credentials across the repo |
| **OWASP ZAP** | DAST | baseline scan against the running app |

## ☸️ Kubernetes (Helm)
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
helm install tm helm/task-manager -f tm.secrets.yaml --set image.tag=1.4.1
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

## 🏗️ Provision with Terraform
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
prevents.

**Rolling a backing service after its Secret or ConfigMap changes.** Some backing services' pod
templates carry the resourceVersion of a Secret or ConfigMap, which Terraform only learns once the apply
that changes it has run. So the first `terraform apply` updates the Secret or ConfigMap and usually
succeeds **without** rolling the pod (or fails with "Provider produced inconsistent final plan"); the next
apply rolls it. A successful first apply is not the end: re-run `terraform apply` until the plan no longer
changes any backing Deployment's `task-manager/*-version` annotation. (Keycloak can already restart in the
first apply when the `keycloak-admin` Secret gains or loses a key, since its env is built from those keys.)
This covers:

| Pod | Rolls on the next apply after a change to |
|---|---|
| Redis | `redis-auth` Secret, `redis-acl` ConfigMap (start script) |
| Elasticsearch | `elasticsearch-app` Secret, `elasticsearch-security` ConfigMap |
| Kafka | `kafka-app-scram` Secret |
| Keycloak | `keycloak-admin` Secret |

Nothing restarts Postgres (`postgres-owner` Secret), Kafka (its JAAS ConfigMap) or Keycloak (its realm
ConfigMap) on a change.

> **On kind, a restart loses the pod's data.** No backing service has a persistent volume (Kafka's data is
> an `emptyDir`): restarting Postgres loses the database, Kafka its topics including undelivered events,
> Elasticsearch its index (search stays empty for existing tasks until they change), and Redis its rate-limit
> and password-change counters. Keycloak re-imports its realm with **new signing keys**, so every issued token
> stops validating and all users are signed out; console changes and lockout state are lost too.
> So never restart Postgres to apply a new `postgres-owner` value: change the password in the running
> database instead (step 4 of *If the private key may have leaked* below). Any other change to the Postgres
> Deployment (its image pin, resources) also replaces the pod and wipes the database, so don't combine one
> with real data. After a Kafka JAAS or Keycloak realm change, `kubectl -n task-manager rollout restart
> deploy/<name>` applies it. After any Kafka restart, also run `kubectl -n task-manager rollout restart
> deploy/task-manager-task-manager`: the broker comes back empty, and only an app start re-creates
> `task-events` and the dead-letter topic with their configured retention.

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

## 🚀 GitOps Delivery (Argo CD)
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

## 🔐 Secrets (Sealed Secrets)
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
   so set the new value in the running database right before the first apply below (the migration Job
   that needs it runs after that apply). `\password` prompts, so nothing lands in history:
   `kubectl -n task-manager exec -it deploy/postgres -- psql -U taskuser -d taskdb -c '\password taskuser'`.
5. **`terraform apply`, and repeat until no backing Deployment's `task-manager/*-version` annotation
   changes**, back to back (see *Rolling a backing service* above). Across those applies: the backing services' Secrets and the Application update; Argo
   CD syncs the re-sealed Secrets; the migration Job re-runs with the new Flyway password and sets the new
   `app_rls` one; the app pods roll onto the new credentials; and Redis, Elasticsearch, Kafka and Keycloak
   restart onto theirs. If an apply stops early on "inconsistent final plan", the steps after it (the
   Application among them) wait for the next run. Until the last apply the app and those services
   disagree, so Redis, search, Kafka publishing and Keycloak logins fail; keep the window short. On kind
   those restarts also drop Kafka's undelivered events, the search index and Redis's counters, and sign
   every user out (see the note above), so rotate when the app is idle. Finish with
   `kubectl -n task-manager rollout restart deploy/task-manager-task-manager` so the app re-creates the
   Kafka topics on the restarted broker.

Old SealedSecrets in git history then decrypt only to retired values.

## 🔼 Upgrading

Releases are cut by tag (`v*`). `release.yml` refuses a tag that doesn't match `pom.xml` and the chart's
`version`/`appVersion`, so bump all three in one commit first. For a pre-release, set the same suffix in
all three (e.g. `1.5.0-rc.1`) and tag `v1.5.0-rc.1`.

### 1.4.0 → 1.4.1

Bug fixes; no configuration changes.

- **Task responses.** Creating or updating a task returns the stored row, re-read after the write:
  `PUT` used to report the version and `updatedAt` from before the update (version 0 after the first
  update), and timestamps now carry PostgreSQL's microsecond precision, matching a later `GET`.
- **Redis start script** (compose, kind and tests). The ACL config now lives in a private
  `/tmp/redis-acl` that every start recreates, so Redis comes back after `docker compose stop`/`start`
  instead of crash-looping on a leftover file. On kind the changed script updates the `redis-acl`
  ConfigMap: the first `terraform apply` updates it and the next one restarts Redis onto it (check with
  `kubectl -n task-manager exec deploy/redis -- ls -ld /tmp/redis-acl`). The restart resets rate-limit buckets and password-change
  counters, and while it restarts the app uses its local rate limiter and refuses password changes (503).

### 1.3.0 → 1.4.0

- **New required tfvars (kind).** `keycloak_admin_password`, `keycloak_client_secret`,
  `keycloak_demo_password` and `keycloak_demo_admin_password` have no defaults (each at least 16
  characters; see `terraform.tfvars.example`). `keycloak_client_secret` must equal the
  `KEYCLOAK_CLIENT_SECRET` in the app SealedSecret: re-seal it, then pin the secrets source and bump
  `secrets.revision`.
- **Keycloak realm.** The realm export no longer holds the client secret or demo passwords; they come from
  `REALM_*` environment variables (compose sets dev values; kind sets them from tfvars). Keycloak's
  `--import-realm` skips a realm that already exists, so an existing Keycloak keeps the old secret.
  Recreate it: `docker compose up -d --force-recreate keycloak` on compose. On kind, changing the
  `keycloak-admin` Secret restarts it once `terraform apply` has been re-run until its
  `task-manager/*-version` annotation stops changing (see *Rolling a backing service*); that restart signs
  every user out. The bootstrap admin now uses
  `KC_BOOTSTRAP_ADMIN_*`, not the deprecated `KEYCLOAK_ADMIN*`.
- **Client secret.** The app's `KEYCLOAK_CLIENT_SECRET` is no longer in the jar, and startup fails if it's
  missing. Supply it (`config/` locally, the SealedSecret or `secrets.keycloakClientSecret` in Helm) and
  keep it equal to Keycloak's `REALM_SPRINGBOOT_APP_SECRET`.
- **Roles.** Every `/api/**` call now needs a realm role: a token without `USER` gets 403, and the admin
  endpoints need `ADMIN`. An `ADMIN`-only account no longer reaches personal endpoints (own tasks,
  search, `/users/me`, the assistant); give such accounts `USER` too if they need them.
- **Argo CD.** The admin account is disabled and the `default` project emptied; the Application now runs
  in the `task-manager` project. A sync started under the old project keeps retrying and is refused:
  start a fresh one with a hard refresh.
- **Container image.** It now runs as non-root `1000:1000` on a JRE base. A custom `securityContext` or a
  volume that needs root must allow that user.
- **Compose.** Every port is bound to `127.0.0.1`; other machines can't reach them. kind pods reach them
  through `host.docker.internal`.
- **Database.** Migration `V17` revokes the app role's access to Flyway's history table and its default
  privileges, and adds row-level security to `app_user_roles`. It runs automatically; any table added
  later needs an explicit `GRANT` to `app_rls`.
- **Browser pages.** The CSP no longer allows `'unsafe-inline'`; custom templates must not use inline
  scripts, styles or event handlers.
- **OpenAI.** With no key the assistant now sends nothing and logs a warning at startup.
- **Search.** A `q` longer than 200 characters is rejected with HTTP 400.
- **Paging.** `?size=` is clamped to 100; a page deeper than 10,000 rows or an unknown `?sort=` gets HTTP 400.
- **Passwords.** More than 72 UTF-8 bytes gets HTTP 400 (bcrypt's limit), not a 500.
