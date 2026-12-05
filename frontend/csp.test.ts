import { describe, expect, it } from 'vitest';
import { contentSecurityPolicy, injectCsp } from './csp.ts';

// Threat #4: the built SPA allows only its own scripts and talks only to itself, the API and Keycloak.
describe('contentSecurityPolicy', () => {
  const policy = contentSecurityPolicy('http://localhost:8080/api', 'http://localhost:8082/realms/myrealm');
  const directives = Object.fromEntries(
    policy.split('; ').map((d) => [d.split(' ')[0], d.split(' ').slice(1)]),
  );

  it('allows no inline script, eval or plugins', () => {
    expect(directives['default-src']).toEqual(["'none'"]);
    expect(directives['script-src']).toEqual(["'self'"]);
    expect(directives['style-src']).toEqual(["'self'"]);
    expect(directives['object-src']).toEqual(["'none'"]);
    expect(directives['base-uri']).toEqual(["'none'"]);
    expect(policy).not.toMatch(/unsafe-inline|unsafe-eval|\*/);
  });

  it('connects only to itself, the API origin and the Keycloak origin', () => {
    expect(directives['connect-src']).toEqual(["'self'", 'http://localhost:8080', 'http://localhost:8082']);
  });

  it('treats an empty or relative API base as same-origin', () => {
    expect(contentSecurityPolicy('', 'http://localhost:8082/realms/myrealm')).toContain("connect-src 'self' http://localhost:8082;");
    expect(contentSecurityPolicy('/api', 'http://localhost:8082/realms/myrealm')).toContain("connect-src 'self' http://localhost:8082;");
  });

  it('rejects a base URL that is not http(s)', () => {
    expect(() => contentSecurityPolicy('javascript:alert(1)', 'http://localhost:8082')).toThrow(/VITE_API_BASE/);
    expect(() => contentSecurityPolicy('http://localhost:8080', 'not a url')).toThrow(/VITE_KEYCLOAK_AUTHORITY/);
  });
});

describe('injectCsp', () => {
  it('puts the meta tag first in <head>, ahead of any script', () => {
    const html = injectCsp('<html><head><script src="/a.js"></script></head></html>', "default-src 'none'");
    expect(html.indexOf('Content-Security-Policy')).toBeLessThan(html.indexOf('<script'));
    expect(html).toContain(`<meta http-equiv="Content-Security-Policy" content="default-src 'none'" />`);
  });

  it('goes right after the charset declaration', () => {
    const html = injectCsp('<head><meta charset="UTF-8" /><script src="/a.js"></script></head>', "default-src 'none'");
    expect(html.indexOf('charset')).toBeLessThan(html.indexOf('Content-Security-Policy'));
    expect(html.indexOf('Content-Security-Policy')).toBeLessThan(html.indexOf('<script'));
  });

  it('handles an unquoted charset and a <head> with attributes', () => {
    expect(injectCsp('<head lang="en"><meta charset=utf-8><script></script></head>', "default-src 'none'"))
      .toMatch(/<meta charset=utf-8>\n {4}<meta http-equiv="Content-Security-Policy"/);
    expect(injectCsp('<head lang="en"><script></script></head>', "default-src 'none'"))
      .toMatch(/<head lang="en">\n {4}<meta http-equiv/);
  });

  it('inserts the policy literally and escapes quotes', () => {
    const html = injectCsp('<head><meta charset="UTF-8" /></head>', `a $' $& "b"`);
    expect(html).toContain(`content="a $' $&amp; &quot;b&quot;"`);
  });

  it('fails the build when there is no <head>', () => {
    expect(() => injectCsp('<html></html>', "default-src 'none'")).toThrow(/<head>/);
  });
});
