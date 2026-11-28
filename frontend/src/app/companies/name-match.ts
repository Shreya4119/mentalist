// Matching a typed company name to entries in the official filings index.

/** Legal forms and filler words that people leave out when they type a company name. */
const NOISE = new Set(['nv', 'n.v.', 'se', 'sa', 's.a.', 'ag', 'plc', 'spa', 's.p.a.', 'ab', 'asa', 'oyj', 'as', 'a/s', 'bv', 'b.v.',
  'gmbh', 'kgaa', 'co', 'kg', 'ltd', 'limited', 'holding', 'holdings', 'group', 'groep', 'the', 'koninklijke', 'royal', '&', 'and']);

/** Lower-case words of a company name without legal forms, e.g. "Koninklijke Philips N.V." -> ["philips"]. */
export function nameWords(name: string): string[] {
  return name.toLowerCase().replace(/[,()]/g, ' ').split(/\s+/).filter((w) => w && !NOISE.has(w));
}

/**
 * The company the user most likely meant, or null when the choice is unclear.
 * One result wins; otherwise a single result whose core name equals the query,
 * then a single result containing every typed word.
 */
export function bestMatch<T extends { name: string }>(query: string, hits: T[]): T | null {
  if (hits.length === 1) return hits[0];
  const q = nameWords(query);
  if (q.length === 0) return null;
  const exact = hits.filter((h) => nameWords(h.name).join(' ') === q.join(' '));
  if (exact.length === 1) return exact[0];
  const all = hits.filter((h) => { const w = nameWords(h.name); return q.every((x) => w.includes(x)); });
  return all.length === 1 ? all[0] : null;
}
