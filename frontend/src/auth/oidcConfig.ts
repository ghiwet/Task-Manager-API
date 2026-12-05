import { InMemoryWebStorage, WebStorageStateStore } from 'oidc-client-ts';
import type { AuthProviderProps } from 'react-oidc-context';
import { DEFAULT_KEYCLOAK_AUTHORITY } from '../config/defaults.ts';

// Authorization Code + PKCE (S256, oidc-client-ts default) against the public taskmanager-spa client.
// The code returns to the app root; onSigninCallback strips it from the URL after exchange.
export const oidcConfig: AuthProviderProps = {
  authority: import.meta.env.VITE_KEYCLOAK_AUTHORITY ?? DEFAULT_KEYCLOAK_AUTHORITY,
  client_id: import.meta.env.VITE_KEYCLOAK_CLIENT_ID ?? 'taskmanager-spa',
  redirect_uri: `${window.location.origin}/`,
  post_logout_redirect_uri: `${window.location.origin}/`,
  response_type: 'code',
  scope: 'openid profile',
  automaticSilentRenew: true,
  // Threat #4: tokens (access, refresh, id) stay in memory, out of reach of script reading Web Storage. After
  // a reload the user clicks Sign in again (Keycloak's SSO session skips the password); only the short-lived
  // PKCE state uses Web Storage.
  userStore: new WebStorageStateStore({ store: new InMemoryWebStorage() }),
  onSigninCallback: () => {
    window.history.replaceState({}, document.title, window.location.pathname);
  },
};
