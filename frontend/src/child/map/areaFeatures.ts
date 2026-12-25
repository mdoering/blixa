import type { Feature, GeoJSON as GeoJson } from 'geojson';
import type { MapAreaGroup, MapAreaRecord } from '../../api/map';
import { colorForEstablishment } from './distributionStyle';
import { areaGeojsonUrl } from './mapUrls';

// Area shapes are large (hundreds of kB for some countries) and the same few hundred come back for one
// taxon after the other, so each is fetched once, a few at a time.
const PARALLEL = 6;
const MAX_CACHED = 400;
const shapes = new Map<string, Promise<Feature[]>>();

async function fetchShape(gazetteer: string, areaId: string): Promise<Feature[]> {
  const res = await fetch(areaGeojsonUrl(gazetteer, areaId), {
    headers: { Accept: 'application/geo+json' },
  });
  if (!res.ok) throw new Error(`HTTP ${res.status}`);
  // The gazetteer area endpoint content-negotiates between a plain vocab-term JSON and real GeoJSON
  // on the same path. Only trust shapes we recognise as GeoJSON.
  const json = (await res.json()) as GeoJson;
  if (json.type === 'FeatureCollection') return json.features;
  if (json.type === 'Feature') return [json];
  return [];
}

function shapeOf(gazetteer: string, areaId: string): Promise<Feature[]> {
  const key = `${gazetteer}:${areaId}`;
  let shape = shapes.get(key);
  if (shape) {
    shapes.delete(key); // to the end: used last
  } else {
    // A failure isn't kept, so that the next map asks again. The area is missing on this one.
    shape = fetchShape(gazetteer, areaId).catch(() => {
      shapes.delete(key);
      return [];
    });
  }
  shapes.set(key, shape);
  if (shapes.size > MAX_CACHED) shapes.delete(shapes.keys().next().value as string);
  return shape;
}

// The shapes of all coded areas, each carrying its record for the popover and its colour. Areas without
// a code or an unknown one have no shape.
export async function areaFeatures(areas: (MapAreaRecord | MapAreaGroup)[]): Promise<Feature[]> {
  const coded = areas.filter((a) => a.gazetteer && a.areaId);
  const result: Feature[][] = new Array(coded.length);
  let next = 0;
  const worker = async () => {
    while (next < coded.length) {
      const i = next++;
      const area = coded[i];
      const shape = await shapeOf(area.gazetteer as string, area.areaId as string);
      const properties = {
        ...area,
        // maplibre keeps only strings, numbers and booleans as they are
        ...('names' in area ? { names: area.names.join('\n') } : {}),
        color: colorForEstablishment(area.establishmentMeans),
      };
      result[i] = shape.map((f) => ({ ...f, properties: { ...f.properties, ...properties } }));
    }
  };
  await Promise.all(Array.from({ length: PARALLEL }, worker));
  return result.flat();
}
