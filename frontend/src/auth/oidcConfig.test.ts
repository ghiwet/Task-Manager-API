import type { UserManagerSettings } from 'oidc-client-ts';
import { afterEach, describe, expect, it, vi } from 'vitest';

// Threat #4: signing in must not leave tokens in localStorage/sessionStorage, where injected script reads them.
function trackingStorage() {
  const writes: string[] = [];
  return {
    writes,
    store: {
      length: 0,
      key: () => null,
      getItem: () => null,
      setItem: (k: string) => writes.push(k),
      removeItem: () => undefined,
      clear: () => undefined,
    },
  };
}

describe('oidcConfig', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.resetModules();
  });

  it('keeps the signed-in user (and its tokens) out of Web Storage', async () => {
    const local = trackingStorage();
    const session = trackingStorage();
    vi.stubGlobal('window', { location: { origin: 'http://localhost:5173' }, localStorage: local.store, sessionStorage: session.store });
    vi.stubGlobal('localStorage', local.store);
    vi.stubGlobal('sessionStorage', session.store);

    const { oidcConfig } = await import('./oidcConfig.ts');
    const store = (oidcConfig as UserManagerSettings).userStore!;
    await store.set('user:authority:client', JSON.stringify({ access_token: 'secret-token' }));

    expect(await store.get('user:authority:client')).toContain('secret-token');
    expect(local.writes).toEqual([]);
    expect(session.writes).toEqual([]);
  });
});
