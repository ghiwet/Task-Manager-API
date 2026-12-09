# 🚀 CI/CD and Deployment

[← Back to the README](../README.md)

Build, release and supply chain; the Helm chart; Terraform on kind; GitOps with Argo CD; Sealed Secrets;
upgrade notes.

## 🔑 Credentials outside the jar

No credential is packaged into the jar or image (threat #18; `CredentialsNotInJarTest`). Locally, run the
app from the repo root (`./mvnw spring-boot:run`): Spring Boot loads the dev values from
`config/application.properties` in the working directory. A container needs `SPRING_FLYWAY_USER`/`_PASSWORD`
and `SPRING_DATASOURCE_PASSWORD` (the Helm chart provides them).

Flyway sets the `app_rls` role's password from the app's datasource password (repeatable migration
`R__app_rls_password`), so the two always agree. To rotate it, change the value and bump Helm's
`secrets.revision`: the migration Job re-runs and applies it, then the app pods roll. The value may only use
printable ASCII without `'` or `\` (`AppRlsPasswordGuard` stops the app otherwise), since the migration uses
it in SQL.

## 🔄 CI/CD and scanning

- **CI (`ci.yml`)**, on pushes to `main` and PRs against it: the build with the full test suite, the
  `promtool` alert-rule tests, and the frontend (Node 24: `npm ci`, lint, Vitest, build).
- **Security (`pr-security.yml`)**, on the same triggers and required for merging: CodeQL, Semgrep and
  TruffleHog. **OWASP Dependency-Check** and the **ZAP** baseline scan run on demand (`security.yml`).
- **Release (`release.yml`)**, on a `v*` tag: checks the tag matches `pom.xml` and the chart, reruns the full
  CI, then builds the multi-arch image, pushes it to GHCR and signs it with cosign. The release notes print
  the digest to pin.

```bash
git tag v1.4.1 && git push origin v1.4.1   # → ghcr.io/ghiwet/task-manager-api:1.4.1 (+ :latest)
```

## 🔗 Supply chain

- **Actions (threat #47):** every action and reusable workflow is pinned to a commit SHA (Dependabot bumps
  them). Tokens are read-only at the top of each workflow; write scopes sit only on the jobs that need them.
  No `pull_request_target`/`workflow_run`, checkouts don't keep the token, and `run:` scripts get values
  through `env`, never `${{ }}`.
- **Images (threat #48):** every image is `repository:tag@sha256:<digest>`: compose, the Dockerfile base, CI
  containers, and the app itself through the chart's `image.digest`. `docker-compose.yml` is the single source
  for backing-service images; Terraform and the tests read it, so one Dependabot bump moves local dev, tests
  and kind together.
- **App image:** a Temurin **JRE** base running as uid 1000 (numeric, so Kubernetes' `runAsNonRoot` can verify
  it), with no `RUN` steps, so the arm64 build needs no emulation (`ContainerImageTest`). It has no JDK tools;
  to debug a pod, attach one:
  `kubectl debug -it <pod> --image=eclipse-temurin:25-jdk --target=task-manager -- jcmd 1 Thread.print`.
- **Guards:** `WorkflowHardeningTest` and `ImagePinningTest` fail the build on an unpinned action or image, a
  widened token, a risky trigger or an expression in `run:`.

## ☸️ Kubernetes (Helm)

`helm/task-manager` deploys the app from GHCR. Postgres (with `vector`), Kafka, Redis, Elasticsearch and
Keycloak must be reachable; their addresses are `config.*` in `values.yaml`.

Flyway runs in a **separate migration Job**, so the app pod never holds the owner-role credentials. The Job
(`SPRING_PROFILES_ACTIVE=migrate`) is named per release, and an Argo CD sync-wave makes the app wait for it.

Secrets go in a private values file, never on the command line (threat #38): a `--set secrets.*` value ends
up in shell history and `ps`. `*.secrets.yaml` is gitignored. Create the file owner-only, then fill it in an
editor (a pasted heredoc lands in history too):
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

With `secrets.create=true` the chart writes these values in plaintext to a Secret and Helm's release record:
fine for a throwaway cluster. For anything real, use the GitOps path below, where they arrive as a
SealedSecret.

Actuator runs on its own **management port (8091)**, which the Service and ingress don't expose; the probes
use it. Options: `--set autoscaling.enabled=true` (HPA), `--set ingress.enabled=true --set ingress.host=...`.
Validate offline with `helm lint helm/task-manager` and `helm template tm helm/task-manager`.

**Quick try with [kind](https://kind.sigs.k8s.io/)**, against the compose backing services: pods reach
them through `host.docker.internal`. That works on Docker Desktop (macOS/Windows); on Linux, containers can't
reach the host's loopback, so use the Terraform deploy below instead.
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
> Kafka is degraded in this setup (the compose broker advertises `localhost`); the Terraform deploy runs it
> in-cluster.

## 🏗️ Provision with Terraform

`terraform/` provisions the **platform**: a kind cluster, the backing services in-cluster
(Postgres/Redis/Kafka/Elasticsearch/Keycloak), Argo CD and the Sealed Secrets controller. Argo CD, not
Terraform, deploys the app. Every backing service has a memory limit equal to its request, with JVM heaps at
most half of it (`BackingServiceResourcesTest`); the chart sets memory for the app and its migration Job
(`ChartResourcesTest`). The services keep no data across pod restarts (dev only).

Give Docker 8 GB and **stop the compose stack** while kind runs: the pods request about 5.5 GiB, and two
stacks in one 8 GB VM hit out-of-memory kills.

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

Copy `terraform.tfvars.example` to the gitignored `terraform.tfvars` and set its passwords (none has a
default). Several must match a value in a SealedSecret, so re-seal if you choose new ones (see *Secrets*
below):

| tfvars | Must equal | Notes |
|---|---|---|
| `postgres_owner_password` | `SPRING_FLYWAY_PASSWORD` (migration SealedSecret) | Flyway's owner role |
| `kafka_app_password` | the password in the app's `SPRING_KAFKA_PROPERTIES_SASL_JAAS_CONFIG` | seeds the broker's SCRAM user |
| `redis_password` | `SPRING_DATA_REDIS_PASSWORD` | |
| `elasticsearch_app_password` | `SPRING_ELASTICSEARCH_PASSWORD` | |
| `keycloak_client_secret` | `KEYCLOAK_CLIENT_SECRET` | the app refuses to start without one |
| `keycloak_admin_password` | | master-realm bootstrap admin (threat #8); long and random, the master realm has no brute-force protection |
| `keycloak_demo_password`, `keycloak_demo_admin_password` | | `user1`/`user2` and `admin1` |

The realm export holds no secrets, only `${REALM_*}` placeholders filled at import (compose passes its dev
values). Keycloak has no ingress and only the app pod may reach it; for its console use
`kubectl -n task-manager port-forward svc/keycloak 8084:8080`.

```bash
cd terraform
cp terraform.tfvars.example terraform.tfvars   # then set the passwords (see above)
terraform init

# 1. create just the cluster
terraform apply -auto-approve -target=module.cluster

# 2. backing services + Argo CD, which then syncs the app (pods pull the pinned, signed image from GHCR)
terraform apply -auto-approve

# the app syncs asynchronously; wait for Argo CD to report it healthy
kubectl -n argocd wait --for=jsonpath='{.status.health.status}'=Healthy application/task-manager --timeout=5m

# reach it (the command is also printed as the `app_port_forward` output)
kubectl -n task-manager port-forward svc/task-manager-task-manager 8080:8080        # the API
kubectl -n task-manager port-forward deploy/task-manager-task-manager 8091:8091     # actuator (not in the Service)
curl http://localhost:8091/actuator/health          # {"status":"UP"}

# tear it all down (cluster included)
terraform destroy -auto-approve
```
The GHCR package is public; a private one needs an image pull secret.

## 🚀 GitOps Delivery (Argo CD)

Terraform bootstraps Argo CD (push); Argo CD delivers the app (pull). `argocd/applications/task-manager.yaml`
syncs the Helm chart with **automated prune and self-heal**, so manual drift (a deleted Deployment, an edited
replica count) is reverted within seconds.

- **Nothing moves by itself (threat #42).** The chart and the SealedSecrets are pinned to **commit SHAs**,
  never `main` or a tag, and Terraform, not Argo CD, applies the Application: a push alone deploys nothing
  (`GitOpsPinningTest`).
- **Release:** set the chart's `targetRevision` to `git rev-parse v<version>^{commit}` and `image.tag` plus
  `image.digest` to the release notes' values, then `terraform apply`. The chart renders
  `repository:tag@digest`, so re-pushing a tag in GHCR changes nothing that runs (threat #48).
- **Rotate a secret:** re-seal and commit, point the secrets source at that commit, bump `secrets.revision`,
  `terraform apply`.
- **Verify a release's signature** (optional):
  `cosign verify ghcr.io/ghiwet/task-manager-api@sha256:<digest> --certificate-identity-regexp 'https://github.com/ghiwet/Task-Manager-API/.github/workflows/release.yml@refs/tags/v.*' --certificate-oidc-issuer https://token.actions.githubusercontent.com`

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

Argo CD has no login of its own (threat #49): the admin account is disabled, no default role is granted,
and the initial admin secret is deleted after install. Use your cluster access:
```bash
kubectl -n argocd get applications                       # sync / health
kubectl config set-context --current --namespace argocd  # argocd --core reads the context's namespace
argocd app get task-manager --core                       # argocd CLI over the Kubernetes API (your kubeconfig)
```
The Application runs in the `task-manager` AppProject (`argocd/projects/`): this repo, the `task-manager`
namespace and the chart's namespaced kinds only (no cluster-scoped resources or plain Secrets). The built-in
`default` project is emptied (`ArgoCdProjectTest`).

## 🔐 Secrets (Sealed Secrets)

No real secret is committed in plaintext. The Application sets the chart's `secrets.create=false`, and the
Secrets come from committed, **encrypted SealedSecrets** (`argocd/secrets/`), synced in an earlier sync-wave
than the app so they're unsealed first. There are two: the app's credentials, and the migration Job's
Flyway password alone, so the owner password is never stored with the rest. Terraform seeds the controller
a **fixed keypair** (private key gitignored, public cert committed), so a recreated cluster still decrypts
what's in git.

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
To change **one** key, merge it in instead (`kubeseal --cert sealed-secrets/tls.crt --merge-into
argocd/secrets/task-manager-sealedsecret.yaml` on a Secret holding just that key). Either way, keep the
`argocd.argoproj.io/sync-wave: "-1"` annotation, which a freshly generated file lacks. Then bump
`secrets.revision` in the Application: the migration Job re-runs (applying a new `app_rls` password) and the
pods roll. It's a counter rather than a `checksum/secret` annotation, because a hash of secret values in pod
metadata can be brute-forced by anyone who can read pods.

> Without `sealed-secrets/tls.key` (gitignored) the committed SealedSecrets can't be decrypted: generate your
> own keypair and re-seal.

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
   changes**, back to back (see *Rolling a backing service* above). Across those applies: the backing
   services' Secrets and the Application update; Argo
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

### Images before 1.1.0

Roll out 1.1.0 or later before `terraform apply` secures kind's Redis and Elasticsearch: older images don't
send the Redis ACL username from the rate limiter, which would fall back to per-instance limits (and fire
`RateLimiterDegraded`) until the newer image runs.

### 1.4.0 → 1.4.1

Bug fixes; no configuration changes.

- **Task responses.** Creating or updating a task returns the stored row, re-read after the write:
  `PUT` used to report the version and `updatedAt` from before the update (version 0 after the first
  update), and timestamps now carry PostgreSQL's microsecond precision, matching a later `GET`.
- **Redis start script** (compose, kind and tests). The ACL config now lives in a private
  `/tmp/redis-acl` that every start recreates, so Redis comes back after `docker compose stop`/`start`
  instead of crash-looping on a leftover file. On kind the changed script updates the `redis-acl`
  ConfigMap: the first `terraform apply` updates it and the next one restarts Redis onto it (check with
  `kubectl -n task-manager exec deploy/redis -- ls -ld /tmp/redis-acl`). The restart resets rate-limit
  buckets and password-change counters; while it restarts the app uses its local rate limiter and refuses
  password changes (503).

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
  every user out. The bootstrap admin now uses `KC_BOOTSTRAP_ADMIN_*`, not the deprecated `KEYCLOAK_ADMIN*`.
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
