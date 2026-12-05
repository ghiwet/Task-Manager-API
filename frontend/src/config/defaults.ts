// Local defaults shared by the app (src/api, src/auth) and the build's CSP (vite.config.ts), so they can't drift.
export const DEFAULT_API_BASE = 'http://localhost:8080';
export const DEFAULT_KEYCLOAK_AUTHORITY = 'http://localhost:8082/realms/myrealm';
