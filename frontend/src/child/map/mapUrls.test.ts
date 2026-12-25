import { describe, expect, test } from 'vitest';
import {
  areaGeojsonUrl,
  colIdFrom,
  gbifCountUrl,
  gbifTileUrl,
  scopedIds,
  withColId,
  withScopedIds,
} from './mapUrls';

const UUID = '7ddf754f-d193-4cc9-b351-99906754a03b';

describe('colIdFrom', () => {
  test('strips the col: prefix and returns the id', () => {
    expect(colIdFrom(['tsn:1', 'col:6W3C4'])).toBe('6W3C4');
  });
  test('is case-insensitive on the prefix', () => {
    expect(colIdFrom(['COL:6W3C4'])).toBe('6W3C4');
  });
  test('returns null when no col: entry is present', () => {
    expect(colIdFrom(['tsn:1'])).toBeNull();
  });
  test('returns null for empty / missing input', () => {
    expect(colIdFrom([])).toBeNull();
    expect(colIdFrom(null)).toBeNull();
    expect(colIdFrom(undefined)).toBeNull();
  });
});

describe('withColId', () => {
  test('appends col:<id> to a list with no existing col: entry', () => {
    expect(withColId(['tsn:1'], '6W3C4')).toEqual(['tsn:1', 'col:6W3C4']);
  });
  test('drops an existing col: entry (case-insensitive) and appends the new one', () => {
    expect(withColId(['tsn:1', 'COL:OLD1', 'gbif:2'], '6W3C4')).toEqual([
      'tsn:1',
      'gbif:2',
      'col:6W3C4',
    ]);
  });
  test('works from an empty list', () => {
    expect(withColId([], '6W3C4')).toEqual(['col:6W3C4']);
  });
});

describe('scopedIds', () => {
  test('returns every id of the scope, in order, without the prefix', () => {
    expect(scopedIds(['ipni:1', 'col:X', 'ipni:2'], 'ipni')).toEqual(['1', '2']);
  });
  test('is case-insensitive on the scope', () => {
    expect(scopedIds(['IPNI:123'], 'ipni')).toEqual(['123']);
    expect(scopedIds(['ipni:123'], 'IPNI')).toEqual(['123']);
  });
  test('returns nothing when no matching scope entry is present, or for missing input', () => {
    expect(scopedIds(['col:X'], 'ipni')).toEqual([]);
    expect(scopedIds([], 'ipni')).toEqual([]);
    expect(scopedIds(null, 'ipni')).toEqual([]);
    expect(scopedIds(undefined, 'ipni')).toEqual([]);
  });
  test('treats regex metacharacters in the scope literally (escaped)', () => {
    // '.' must not act as a wildcard: scope 'a.b' must not match 'axb'.
    expect(scopedIds(['axb:9', 'a.b:5'], 'a.b')).toEqual(['5']);
    expect(withScopedIds(['axb:9', 'a.b:1'], 'a.b', '2')).toEqual(['axb:9', 'a.b:2']);
  });
});

describe('withScopedIds', () => {
  test('replaces the ids of a scope in place and keeps every other entry (incl. col:)', () => {
    expect(withScopedIds(['ipni:1', 'col:X'], 'ipni', '2')).toEqual(['ipni:2', 'col:X']);
  });
  test('takes several ids separated by commas, ignoring blanks and repeats', () => {
    expect(withScopedIds(['ipni:1', 'col:X', 'ipni:2'], 'ipni', '1, 3,,3')).toEqual([
      'ipni:1',
      'ipni:3',
      'col:X',
    ]);
  });
  test('is case-insensitive on the scope it replaces', () => {
    expect(withScopedIds(['col:X', 'IPNI:1'], 'ipni', '2')).toEqual(['col:X', 'ipni:2']);
  });
  test('appends to a list with no existing entry for the scope', () => {
    expect(withScopedIds(['col:X'], 'ipni', '123')).toEqual(['col:X', 'ipni:123']);
    expect(withScopedIds([], 'ipni', '123')).toEqual(['ipni:123']);
  });
  test('an empty value removes the ids of the scope', () => {
    expect(withScopedIds(['col:X'], 'ipni', '')).toEqual(['col:X']);
    expect(withScopedIds(['col:X', 'ipni:1', 'ipni:2'], 'ipni', '')).toEqual(['col:X']);
  });
});

describe('gbifTileUrl', () => {
  test('contains the density path and the checklistKey + taxonKey values', () => {
    const url = gbifTileUrl('6W3C4', UUID);
    expect(url).toContain('/v2/map/occurrence/density/{z}/{x}/{y}@1x.png');
    expect(url).toContain(`checklistKey=${UUID}`);
    expect(url).toContain('taxonKey=6W3C4');
    expect(url.startsWith('https://api.gbif.org')).toBe(true);
  });
  test('url-encodes the taxonKey value', () => {
    expect(gbifTileUrl('a b', UUID)).toContain('taxonKey=a%20b');
  });
});

describe('gbifCountUrl', () => {
  test('contains the count path, limit=0, and the checklistKey + taxonKey values', () => {
    const url = gbifCountUrl('6W3C4', UUID);
    expect(url).toContain('/v1/occurrence/search');
    expect(url).toContain('limit=0');
    expect(url).toContain(`checklistKey=${UUID}`);
    expect(url).toContain('taxonKey=6W3C4');
    expect(url.startsWith('https://api.gbif.org')).toBe(true);
  });
  test('url-encodes the taxonKey value', () => {
    expect(gbifCountUrl('a b', UUID)).toContain('taxonKey=a%20b');
  });
});

describe('areaGeojsonUrl', () => {
  test('builds the exact gazetteer:areaId vocab URL', () => {
    expect(areaGeojsonUrl('tdwg', 'AB')).toBe(
      'https://api.checklistbank.org/vocab/area/tdwg:AB',
    );
  });
  test('url-encodes a special character in the areaId segment', () => {
    expect(areaGeojsonUrl('tdwg', 'A/B')).toContain('A%2FB');
    expect(areaGeojsonUrl('tdwg', 'A/B')).not.toContain('A/B');
  });
});
