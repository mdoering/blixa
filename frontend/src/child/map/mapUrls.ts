// Pure URL/id helpers for the distribution map. Kept free of maplibre-gl so they can be
// unit-tested in jsdom (no WebGL) and reused by other views (e.g. Task 8 match-to-COL).

// COL GBIF checklist UUID — matches backend `coldp.col.gbif-checklist-key`.
export const GBIF_CHECKLIST_KEY = '7ddf754f-d193-4cc9-b351-99906754a03b';

// Extract the COL id from a usage's alternativeId list by stripping a case-insensitive `col:`
// prefix. Returns the first match, or null when none is present.
export function colIdFrom(alternativeId: string[] | null | undefined): string | null {
  if (!alternativeId) return null;
  for (const id of alternativeId) {
    const m = /^col:(.+)$/i.exec(id);
    if (m) return m[1];
  }
  return null;
}

// Merges a picked COL id into a usage's alternativeId list: drops any existing (case-insensitive)
// `col:` entry, then appends `col:<colId>`. Mirrors the backend's mergeColId (see
// NameUsageService.setIdentifiers) so the "match to COL" write path stays a full replace that
// carries over non-col ids (e.g. `tsn:1`) instead of clobbering them.
export function withColId(alternativeId: string[], colId: string): string[] {
  return [...alternativeId.filter((id) => !/^col:/i.test(id)), `col:${colId}`];
}

// Escape a CURIE scope (project-admin free-typed, may contain regex metachars) for safe RegExp use.
function escapeRe(s: string): string {
  return s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

// The bare ids of every `<scope>:<id>` entry (case-insensitive scope) in a usage's alternativeId
// list, in order. A name can have several ids of the same scope. Generalizes colIdFrom above for the
// per-scope identifier fields (Project.identifierScopes -> TaxonDetail Details form).
export function scopedIds(alternativeId: string[] | null | undefined, scope: string): string[] {
  const prefix = new RegExp(`^${escapeRe(scope)}:(.+)$`, 'i');
  return (alternativeId ?? []).flatMap((id) => prefix.exec(id)?.[1] ?? []);
}

// Replaces a usage's ids of one scope with those in `value`, a comma-separated list as typed into the
// Details form (an empty value removes them all). They take the place of the old ones; every other
// entry stays as it is, including `col:` and scopes the project hasn't configured a field for.
export function withScopedIds(alternativeId: string[], scope: string, value: string): string[] {
  const prefix = new RegExp(`^${escapeRe(scope)}:`, 'i');
  const ids = [...new Set(value.split(',').map((id) => id.trim()).filter(Boolean))];
  const first = alternativeId.findIndex((id) => prefix.test(id));
  const at = first < 0 ? alternativeId.length : first;
  return [
    ...alternativeId.slice(0, at),
    ...ids.map((id) => `${scope}:${id}`),
    ...alternativeId.slice(at).filter((id) => !prefix.test(id)),
  ];
}

// GBIF v2 occurrence-density raster tile template. Keeps the literal `{z}/{x}/{y}` placeholders
// (maplibre substitutes them per tile); only the dynamic query values are URL-encoded.
export function gbifTileUrl(colId: string, checklistKey: string): string {
  const params = [
    'srs=EPSG:3857',
    'style=iNaturalist.poly',
    'bin=hex',
    'hexPerTile=64',
    'hasCoordinate=true',
    'hasGeospatialIssue=false',
    'occurrenceStatus=PRESENT',
    `checklistKey=${encodeURIComponent(checklistKey)}`,
    `taxonKey=${encodeURIComponent(colId)}`,
  ].join('&');
  return `https://api.gbif.org/v2/map/occurrence/density/{z}/{x}/{y}@1x.png?${params}`;
}

// GBIF occurrence-search preflight: how many occurrences would the density raster (gbifTileUrl)
// actually show for this COL id? `limit=0` skips the record payload — we only want `count`.
// Mirrors gbifTileUrl's filters so the count reflects the same set of occurrences.
export function gbifCountUrl(colId: string, checklistKey: string): string {
  const params = [
    `checklistKey=${encodeURIComponent(checklistKey)}`,
    `taxonKey=${encodeURIComponent(colId)}`,
    'hasCoordinate=true',
    'hasGeospatialIssue=false',
    'occurrenceStatus=PRESENT',
    'limit=0',
  ].join('&');
  return `https://api.gbif.org/v1/occurrence/search?${params}`;
}

// ChecklistBank gazetteer area GeoJSON endpoint for a coded area (e.g. tdwg:AB). gazetteer/areaId
// are DB-sourced free text, so both are URL-encoded before interpolation (mirrors gbifTileUrl above).
export function areaGeojsonUrl(gazetteer: string, areaId: string): string {
  return `https://api.checklistbank.org/vocab/area/${encodeURIComponent(gazetteer)}:${encodeURIComponent(areaId)}`;
}

// Fetches the GBIF preflight occurrence count (see gbifCountUrl) for a COL id and parses out
// `count`. Colocated with the URL builders so DistributionMapPanel's queryFn stays a plain
// `api/*`-style wrapper call instead of an inline fetch+parse.
export async function getGbifCount(colId: string): Promise<number> {
  const res = await fetch(gbifCountUrl(colId, GBIF_CHECKLIST_KEY));
  const json = (await res.json()) as { count: number };
  return json.count;
}
