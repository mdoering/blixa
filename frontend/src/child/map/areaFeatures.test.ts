import { expect, test } from 'vitest';
import { server, http, HttpResponse } from '../../test/server';
import type { MapAreaGroup, MapAreaRecord } from '../../api/map';
import { areaFeatures } from './areaFeatures';

const record = (areaId: string | null, extra: Partial<MapAreaRecord> = {}): MapAreaRecord => ({
  usageId: 1,
  name: 'Aus bus',
  gazetteer: 'tdwg',
  areaId,
  area: null,
  establishmentMeans: null,
  threatStatus: null,
  referenceId: null,
  remarks: null,
  ...extra,
});
const shape = (id: string) => ({
  type: 'Feature',
  properties: { id },
  geometry: { type: 'Point', coordinates: [1, 2] },
});

function mockAreas() {
  const asked: string[] = [];
  let running = 0;
  const peak = { value: 0 };
  server.use(
    http.get('https://api.checklistbank.org/vocab/area/:id', async ({ params }) => {
      asked.push(String(params.id));
      peak.value = Math.max(peak.value, ++running);
      await new Promise((r) => setTimeout(r, 5));
      running--;
      if (String(params.id).includes('BAD')) return new HttpResponse(null, { status: 503 });
      return HttpResponse.json(shape(String(params.id)));
    }),
  );
  return { asked, peak };
}

test('fetches the shape of an area once, however many records have it', async () => {
  const { asked } = mockAreas();
  const group: MapAreaGroup = {
    gazetteer: 'tdwg',
    areaId: 'ONE',
    area: null,
    establishmentMeans: 'introduced',
    nameCount: 3,
    names: ['Aus cus', 'Aus dus'],
  };
  const features = await areaFeatures([
    record('ONE', { establishmentMeans: 'native' }),
    group,
    record('TWO'),
    record(null, { area: 'Alps' }),
  ]);
  expect(asked.sort()).toEqual(['tdwg:ONE', 'tdwg:TWO']);
  expect(features.map((f) => f.properties?.color)).toEqual(['#87C55F', '#FE88B1', '#66C5CC']);
  expect(features[0].properties).toMatchObject({ id: 'tdwg:ONE', name: 'Aus bus' });
  expect(features[1].properties).toMatchObject({ names: 'Aus cus\nAus dus', nameCount: 3 });

  await areaFeatures([record('ONE')]); // another taxon
  expect(asked).toHaveLength(2);
});

test('a few at a time, and an area that failed is asked for again next time', async () => {
  const { asked, peak } = mockAreas();
  const features = await areaFeatures([
    ...Array.from({ length: 30 }, (_, i) => record(`P${i}`)),
    record('BAD'),
  ]);
  expect(features).toHaveLength(30);
  expect(peak.value).toBeLessThanOrEqual(6);
  await areaFeatures([record('BAD')]);
  expect(asked.filter((a) => a === 'tdwg:BAD')).toHaveLength(2);
});
