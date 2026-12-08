# Security

A multi-tenant task API (Spring Boot, Keycloak, PostgreSQL row-level security, Kafka, Redis, Elasticsearch,
an OpenAI-backed assistant), deployed with Helm and Argo CD. Security work is driven by a STRIDE threat
model: **58 threats, 50 mitigated, 8 accepted with reasons.** Where a test can show a mitigation, one pins
it, and the test was checked by breaking the fix (a *negative control*). What a test can't fully show was
verified live on docker-compose or kind.

- Threat model (OWASP Threat Dragon): [`ThreatDragonModels/Task_manager_threat_model/`](ThreatDragonModels/Task_manager_threat_model/Task_manager_threat_model.json)
- Design details per area: [README → Documentation](README.md#-documentation)

## How a fix is proven

1. **A test pins it.** Behaviour is checked through MockMvc against real PostgreSQL, Redis,
   Elasticsearch and Kafka (Testcontainers). Config and infrastructure are checked by source scans of
   Helm, Terraform, compose and workflows.
2. **Negative control.** The fix is reverted or broken on purpose, and the test must fail.
3. **Live check** for anything a test can't fully show: a real Keycloak login, `kubectl` on kind, a
   headless browser for CSP, a port scan from the LAN.
4. **Review before commit** of every change; findings are fixed or answered.

## Trust boundaries

```
browser / SPA ──OIDC──> Keycloak ──JWT──> API ──> PostgreSQL (RLS per tenant)
                                           ├──> Redis (rate limits, cache)       ┐
                                           ├──> Elasticsearch (search)           │ each authenticated,
                                           ├──> Kafka (outbox events)            ┘ least privilege
                                           └──> OpenAI (assistant, optional)
```

On requests the tenant comes only from the signed JWT, never from a request body. Events carry the tenant
of the outbox row they came from, which was written under RLS in the same transaction. Only the app can
publish to the topic (Kafka SASL plus ACLs).

## Mitigated threats by area

| Area | What's in place | Proof |
|---|---|---|
| **Authentication** | Keycloak with brute-force lockout, exact redirect URIs, PKCE-only public client; JWT audience checked; no user-editable `tenant_id` or username; no identity-provider auto-linking; no local password login at all | `KeycloakRealmExportTest`, `JwtAudienceValidationTest`, `NoPasswordLoginTest` |
| **Authorization** | Deny by default: a token without a role gets 403; admin endpoints need `ADMIN` at the URL and the method; ownership checked in the service layer, not only controllers | `ApiRoleRequiredTest`, `AuthorizationMatrixTest` |
| **Tenant isolation** | PostgreSQL row-level security as a non-owner role; tenant set per transaction, never per connection; isolation also enforced in cache keys, Elasticsearch queries, pgvector retrieval and the Kafka outbox | `TenantIsolationTest`, `TenantConnectionLeakTest`, `AppRolePrivilegesMigrationTest`, `TenantScopeGuardTest`, `AssistantRetrievalIsolationTest`, `OutboxTenantIsolationTest` |
| **Input & abuse** | Bounded page size and depth; passwords bounded to bcrypt's 72 bytes; search treats input as plain words, capped and time-limited; Redis-backed rate limits that fall back to local buckets, never fail open; password changes need the current password and are attempt-limited | `PageSizeLimitTest`, `PasswordLengthTest`, `TaskSearchTest`, `RateLimitFallbackTest`, `PasswordChangeLockoutTest` |
| **Browser** | Strict CSP: no inline scripts on any server page; only Swagger UI gets inline styles; the built SPA ships its own CSP, exact-origin CORS, CSRF on the session chain, session cookies can't call the API, search highlights never rendered as HTML, tokens kept in memory only | `ContentSecurityPolicyTest`, `CorsConfigTest`, `LoginControllerCsrfTest`, SPA: `htmlSinks.test.ts`, `oidcConfig.test.ts` |
| **AI assistant** | Task text sent only as delimited data; no tools; ids from retrieval, not the answer; own rate limit; nothing sent without an API key | `AssistantPromptInjectionTest`, `ChatWithoutApiKeyTest` |
| **Sensitive data** | No task text in logs, spans, error responses or events (events carry ids only); errors log exception classes, not messages | `SensitiveDataLeakTest`, `MalformedRequestTest`, `DeadLetterHeadersTest` |
| **Secrets** | Nothing secret in git or the jar; SealedSecrets for GitOps; secrets kept off the command line in every documented step; startup fails on a missing client secret | `CredentialsNotInJarTest`, `SecretsOffTheCommandLineTest`, `KeycloakClientSecretGuardTest` |
| **Backing services** | Redis ACL user, Elasticsearch security with a least-privilege role, Kafka SASL/SCRAM with a default-deny authorizer; every compose port on 127.0.0.1 | `BackingServiceAuthTest` (Redis, Elasticsearch), `AdminAccessTest`; Kafka auth verified live, no automated test |
| **Supply chain** | Actions and images pinned by digest; read-only workflow tokens; no caches in jobs that hold write scopes; signed multi-arch release images run as non-root; CodeQL, Semgrep and secret scanning on every PR and push to `main`; OWASP dependency check and ZAP run on demand | `WorkflowHardeningTest`, `ImagePinningTest`, `ContainerImageTest` |
| **Deployment** | Argo CD pinned to commit SHAs (a push alone deploys nothing); Argo CD admin disabled and its project scoped; Keycloak admin console not exposed; actuator on its own port with three endpoints | `GitOpsPinningTest`, `ArgoCdProjectTest`, `ActuatorExposureTest` |

## Accepted risks

These stay **Open** in the threat model. They are out of scope for a portfolio deployment, and each one
says what a production setup would do instead.

| # | Risk | Why it's accepted |
|---|---|---|
| 26 | JDBC without TLS, unencrypted volumes | Single kind cluster; RLS holds regardless of transport |
| 40 | Plain HTTP | Only localhost; HSTS is sent and applies once served over HTTPS |
| 41 | Task text sent to OpenAI | Optional and off by default; only the caller's own top 5 tasks are sent |
| 45 | Fixed Sealed Secrets key | Lets a recreated cluster decrypt git; key-leak [runbook](docs/deployment.md#-secrets-sealed-secrets) |
| 50 | Secrets readable cluster-wide | Single-admin kind cluster; app and migration secrets already split |
| 56 | Ownership keyed on username, not `sub` | Users can't change their username in Keycloak; moving to `sub` is a data migration. Residual: an admin who deletes a user and re-creates the name hands over that user's tasks |
| 57 | Stored password hashes | Kept to show hardened credential handling; no login path uses them |
| 58 | Public Swagger UI | Demo API with public code; every endpoint still enforces auth |

## Reporting a vulnerability

Please report privately through GitHub: **[Report a vulnerability](https://github.com/ghiwet/Task-Manager-API/security/advisories/new)**
(the repository's **Security** tab). Don't open a public issue or pull request for a security problem.

Include the affected endpoint or component, steps to reproduce, and the impact you expect. Reports
stay private while they're looked into. A confirmed issue is fixed and published as an advisory that
credits you, unless you'd rather not be named. If a report matches an accepted risk above, or won't be
fixed, you'll get a reply saying why before it's closed.

This is a portfolio project: fixes are best effort, with no response-time commitment. Supported: the
latest `v*` release and `main`.
