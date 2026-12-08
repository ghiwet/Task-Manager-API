# Task Manager — Frontend

A thin **React (Vite + TypeScript)** SPA: a typed client over the [Task Manager API](../README.md), not a
separate product. It logs in against Keycloak with **Authorization Code + PKCE** and calls the
JWT-protected API cross-origin.

- **Auth** — `react-oidc-context` / `oidc-client-ts` against the public `taskmanager-spa` Keycloak client
- **Data** — [TanStack Query](https://tanstack.com/query); a typed API client (`src/api`) injects the Bearer token
- **Features** — sign-in/out, task list, create, complete-toggle, delete, prefix full-text search with
  highlighting, and (for admins) an "All tasks" view over the whole tenant

> Deliberately thin: it demonstrates React/TS + OIDC-PKCE against a secured API, not a frontend showcase.

## Security

- **Tokens in memory** (threat #4) — the OIDC user store is `InMemoryWebStorage`, so access, refresh and ID
  tokens never reach `localStorage`/`sessionStorage`. After a reload you click Sign in again (Keycloak's SSO
  session skips the password). Keycloak issues 5-minute access tokens and rotates refresh tokens realm-wide (a
  reused one is refused, so a refresh whose response is lost ends the session).
- **Content-Security-Policy** — `npm run build` writes a CSP meta tag into `index.html` (`csp.ts`): only the
  bundle's own scripts and styles (no inline script, no eval), and connections only to the API and Keycloak
  origins from `VITE_API_BASE` / `VITE_KEYCLOAK_AUTHORITY` (an empty or relative API base is same-origin). The
  dev server has none (Vite's HMR preamble is
  inline). A meta tag can't set `frame-ancestors`; a host serving the build should send the policy as a header.
- **Search highlights are never HTML** (threat #3) — `parseHighlight` treats only the `<em>` match markers as
  markup and React renders everything else as text, so a task title like `<img onerror=…>` shows up literally.
- **No HTML sinks** (threats #3, #5) — everything renders as React text; `src/security/htmlSinks.test.ts`
  fails if a source adds `dangerouslySetInnerHTML`, `innerHTML`, `srcdoc`, `eval`, string timers, `javascript:`
  URLs and the like. It can't see a link built from data, so review any `href` from user input.

## Run

```bash
cp .env.example .env.local     # API base + Keycloak authority/client id (defaults are fine locally)
npm install
npm run dev                    # http://localhost:5173
```

Needs the backing services (`docker compose up -d`) and the API (`./mvnw spring-boot:run`) up, so Keycloak
(`:8082`) and the API (`:8080`) are reachable. The SPA's tokens carry the `tenant_id` claim, so RLS scopes
results to the signed-in user's tenant. Sign in with a dev user (e.g. `user1` / `userpass`, or
`admin1` / `adminpass` for the admin view). These are docker-compose's dev values; the kind realm uses its own from `terraform.tfvars`.

## Scripts

- `npm run dev` — dev server (HMR)
- `npm run build` — type-check + production build (`tsc -b && vite build`)
- `npm run lint` — [oxlint](https://oxc.rs)
- `npm test` — [Vitest](https://vitest.dev)
- `npm run preview` — serve the production build

## Layout

```
src/
  api/      typed API client + task endpoints
  auth/     OIDC config + role helper
  security/ guard tests (no HTML sinks)
  tasks/    hooks (TanStack Query) + views (personal + admin)
  App.tsx   auth gate + layout
csp.ts      build-time Content-Security-Policy
```
