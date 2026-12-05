import { describe, expect, it } from 'vitest';

// Threats #3 and #5: task text and (once the SPA shows it) assistant answers are untrusted, so the SPA
// renders everything as React text. This fails if any source adds a raw-HTML or code-eval sink.
const sources = import.meta.glob(['../**/*.{ts,tsx}', '!../**/*.test.{ts,tsx}'], {
  query: '?raw',
  import: 'default',
  eager: true,
}) as Record<string, string>;

const SINKS = [
  /dangerouslySetInnerHTML/,
  /\.innerHTML\b/,
  /\.outerHTML\b/,
  /insertAdjacentHTML/,
  /document\.write/,
  /\beval\s*\(/,
  /new\s+Function\s*\(/,
  /createContextualFragment/,
  /\[\s*['"`](inner|outer)HTML['"`]\s*\]/,
  /\bsrcDoc\b|\bsrcdoc\b/,
  /\bset(Timeout|Interval)\s*\(\s*['"`]/,
  /javascript:/i,
];

describe('HTML sinks', () => {
  it('scans the app sources', () => {
    expect(Object.keys(sources)).toEqual(expect.arrayContaining(['../tasks/Highlighted.tsx', '../api/client.ts']));
  });

  it.each(SINKS.map((s) => [s.source, s]))('no source uses %s', (_, sink) => {
    const offenders = Object.entries(sources).filter(([, code]) => sink.test(code)).map(([file]) => file);
    expect(offenders).toEqual([]);
  });
});
