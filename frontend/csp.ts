import type { Plugin } from 'vite';

/**
 * Threat #4: tokens live in memory, so the remaining exposure is script running on the SPA's origin.
 * The built page carries a Content-Security-Policy that allows only the bundle's own scripts and styles
 * (no inline script, no eval) and lets it talk only to itself, the API and Keycloak. A meta tag can't set
 * frame-ancestors or report-to; a host that serves the build should also send the policy as a header.
 */
export function contentSecurityPolicy(apiBase: string, authority: string): string {
  const connect = ["'self'", origin(apiBase, 'VITE_API_BASE'), origin(authority, 'VITE_KEYCLOAK_AUTHORITY')]
    .filter((o): o is string => o !== null);
  return [
    "default-src 'none'",
    "script-src 'self'",
    "style-src 'self'",
    "img-src 'self' data:",
    "font-src 'self'",
    `connect-src ${[...new Set(connect)].join(' ')}`,
    "base-uri 'none'",
    "form-action 'none'",
    "object-src 'none'",
  ].join('; ');
}

// Dev keeps Vite's inline HMR preamble working; only `vite build` output gets the policy.
export function cspPlugin(apiBase: string, authority: string): Plugin {
  const policy = contentSecurityPolicy(apiBase, authority);
  return {
    name: 'task-manager-csp',
    apply: 'build',
    transformIndexHtml: {
      order: 'pre',
      handler: (html) => injectCsp(html, policy),
    },
  };
}

// The meta tag must come before any script in <head> to cover it; right after the charset if there is one.
export function injectCsp(html: string, policy: string): string {
  const meta = `<meta http-equiv="Content-Security-Policy" content="${policy.replaceAll('&', '&amp;').replaceAll('"', '&quot;')}" />`;
  // Function replacers: a "$" in the policy is inserted as-is, not as a replacement pattern.
  const charset = /<meta\s+charset=["']?[^"'\s/>]+["']?\s*\/?>/i;
  if (charset.test(html)) {
    return html.replace(charset, (tag) => `${tag}\n    ${meta}`);
  }
  const head = /<head(\s[^>]*)?>/i;
  if (!head.test(html)) {
    throw new Error('index.html has no <head> for the CSP meta tag');
  }
  return html.replace(head, (tag) => `${tag}\n    ${meta}`);
}

// null for '' or a path: the app then calls its own origin, which 'self' covers.
function origin(url: string, name: string): string | null {
  if (url === '' || url.startsWith('/')) {
    return null;
  }
  let parsed: URL;
  try {
    parsed = new URL(url);
  } catch {
    throw new Error(`${name} is not a URL: ${url}`);
  }
  if (parsed.protocol !== 'https:' && parsed.protocol !== 'http:') {
    throw new Error(`${name} must be http(s): ${url}`);
  }
  return parsed.origin;
}
