import { useEffect, useRef, useState } from 'react';
import maplibregl from 'maplibre-gl';
import 'maplibre-gl/dist/maplibre-gl.css';
import { Alert } from '@mantine/core';
import type { Feature } from 'geojson';
import type { MapAreaGroup, MapAreaRecord, MapChildren, MapPointRecord } from '../../api/map';
import { areaFeatures } from './areaFeatures';
import { gbifTileUrl } from './mapUrls';
import { boundsOfFeatures } from './mapBounds';
import { areaPopupHtml, type AreaPopupProps } from './distributionStyle';

// The ONLY module that imports maplibre-gl. Kept behind React.lazy from DistributionMapPanel so
// the ~230KB (gzip) maplibre bundle lands in its own chunk and stays out of the main entry.

const POSITRON_STYLE = 'https://basemaps.cartocdn.com/gl/positron-gl-style/style.json';

// Distribution polygons are coloured per-feature by establishment means (see distributionStyle,
// mirroring ChecklistBank); focal vs descendants are distinguished by fill opacity + outline width
// instead of hue. Type-specimen points keep distinct focal/children hues.
const TYPE_FOCAL_COLOR = '#e03131'; // red.7
const TYPE_CHILDREN_COLOR = '#f08c00'; // orange.7

export interface LayerVisibility {
  distFocal: boolean;
  distChildren: boolean;
  typeFocal: boolean;
  typeChildren: boolean;
}

export interface MapViewProps {
  colId: string | null;
  checklistKey: string;
  distributions: MapAreaRecord[];
  typeSpecimens: MapPointRecord[];
  // Everything below the taxon, once one of its layers has been switched on.
  descendants: MapChildren | undefined;
  layers: LayerVisibility;
  gbifEnabled: boolean;
  gbifAvailable: boolean;
}

// All layers this map may have, from bottom to top. They are added as their data arrives.
const LAYER_ORDER = [
  'dist-children-fill',
  'dist-children-line',
  'dist-focal-fill',
  'dist-focal-line',
  'type-children',
  'type-focal',
  'gbif-density',
];
const AREA_LAYERS = ['dist-focal-fill', 'dist-children-fill'];
// Records shown for one click. The same area can have several, e.g. native and introduced species.
const MAX_IN_POPUP = 5;

function pointsToFeatures(points: MapPointRecord[]): Feature[] {
  return points
    .filter((p) => p.latitude != null && p.longitude != null)
    .map((p) => ({
      type: 'Feature' as const,
      geometry: { type: 'Point' as const, coordinates: [p.longitude as number, p.latitude as number] },
      properties: { name: p.name, locality: p.locality, status: p.status },
    }));
}

function addLayer(map: maplibregl.Map, layer: maplibregl.LayerSpecification) {
  const above = LAYER_ORDER.slice(LAYER_ORDER.indexOf(layer.id) + 1).find((id) => map.getLayer(id));
  map.addLayer(layer, above);
}

// Sets the features of a source; true if the source is new and still needs its layers.
function setFeatures(map: maplibregl.Map, id: string, features: Feature[]): boolean {
  const data = { type: 'FeatureCollection' as const, features };
  const source = map.getSource<maplibregl.GeoJSONSource>(id);
  if (source) {
    source.setData(data);
    return false;
  }
  if (features.length === 0) return false;
  map.addSource(id, { type: 'geojson', data });
  return true;
}

function showAreas(
  map: maplibregl.Map,
  key: 'dist-focal' | 'dist-children',
  features: Feature[],
  fillOpacity: number,
  lineWidth: number,
) {
  if (!setFeatures(map, key, features)) return;
  addLayer(map, {
    id: `${key}-fill`,
    type: 'fill',
    source: key,
    // Per-feature establishment colour, precomputed onto each feature's `color` property.
    paint: { 'fill-color': ['get', 'color'], 'fill-opacity': fillOpacity },
  });
  addLayer(map, {
    id: `${key}-line`,
    type: 'line',
    source: key,
    paint: { 'line-color': ['get', 'color'], 'line-width': lineWidth },
  });
}

function showPoints(map: maplibregl.Map, key: 'type-focal' | 'type-children', features: Feature[], color: string) {
  if (!setFeatures(map, key, features)) return;
  addLayer(map, {
    id: key,
    type: 'circle',
    source: key,
    paint: {
      'circle-radius': 5,
      'circle-color': color,
      'circle-stroke-width': 1,
      'circle-stroke-color': '#fff',
    },
  });
}

function applyVisibility(map: maplibregl.Map, layers: LayerVisibility, gbif: boolean) {
  const visible: Record<string, boolean> = {
    'dist-focal-fill': layers.distFocal,
    'dist-focal-line': layers.distFocal,
    'dist-children-fill': layers.distChildren,
    'dist-children-line': layers.distChildren,
    'type-focal': layers.typeFocal,
    'type-children': layers.typeChildren,
    'gbif-density': gbif,
  };
  for (const [id, on] of Object.entries(visible)) {
    if (map.getLayer(id)) map.setLayoutProperty(id, 'visibility', on ? 'visible' : 'none');
  }
}

// Opens a popover with every distribution record at the clicked spot.
function showRecords(map: maplibregl.Map, e: maplibregl.MapMouseEvent) {
  const layers = AREA_LAYERS.filter((id) => map.getLayer(id));
  if (layers.length === 0) return;
  // An area can consist of several shapes, all with the same record.
  const records = new Set(
    map.queryRenderedFeatures(e.point, { layers }).map((f) => areaPopupHtml(f.properties as AreaPopupProps)),
  );
  if (records.size === 0) return;
  const shown = [...records].slice(0, MAX_IN_POPUP);
  if (records.size > shown.length) shown.push(`<div>and ${records.size - shown.length} more records</div>`);
  new maplibregl.Popup({ closeButton: true, closeOnClick: true })
    .setLngLat(e.lngLat)
    .setHTML(`<div style="max-height:220px;overflow-y:auto">${shown.join('<hr>')}</div>`)
    .addTo(map);
}

export default function MapView({
  colId,
  checklistKey,
  distributions,
  typeSpecimens,
  descendants,
  layers,
  gbifEnabled,
  gbifAvailable,
}: MapViewProps) {
  const containerRef = useRef<HTMLDivElement | null>(null);
  const [failed, setFailed] = useState(false);
  // The map once its style is loaded, which is when layers can be added.
  const [map, setMap] = useState<maplibregl.Map | null>(null);
  // Everything drawn so far, which the view is fitted to.
  const drawnRef = useRef<Feature[]>([]);
  const gbifOn = gbifEnabled && gbifAvailable;
  // Latest visibility props, for layers that get added later.
  const visRef = useRef({ layers, gbifOn });
  visRef.current = { layers, gbifOn };

  // Build (or rebuild) the map whenever the taxon's own data changes.
  useEffect(() => {
    if (!containerRef.current) return;
    let created: maplibregl.Map;
    try {
      created = new maplibregl.Map({
        container: containerRef.current,
        style: POSITRON_STYLE,
        center: [0, 20],
        zoom: 1,
        attributionControl: { compact: true },
      });
      created.addControl(new maplibregl.NavigationControl(), 'top-right');
    } catch {
      // WebGL unavailable / init failure: degrade to a notice, never crash the panel.
      setFailed(true);
      return;
    }
    drawnRef.current = [];
    created.on('click', (e) => showRecords(created, e));
    created.on('mousemove', (e) => {
      const ids = AREA_LAYERS.filter((id) => created.getLayer(id));
      const over = ids.length > 0 && created.queryRenderedFeatures(e.point, { layers: ids }).length > 0;
      created.getCanvas().style.cursor = over ? 'pointer' : '';
    });
    created.on('error', () => {
      /* tile / source errors are non-fatal; keep the basemap */
    });
    created.on('load', () => {
      // GBIF occurrence-density raster (only meaningful once matched to COL). Always added and then
      // shown or hidden like every other layer: maplibre doesn't request tiles for a hidden one.
      if (colId) {
        created.addSource('gbif', {
          type: 'raster',
          tiles: [gbifTileUrl(colId, checklistKey)],
          tileSize: 512,
        });
        addLayer(created, {
          id: 'gbif-density',
          type: 'raster',
          source: 'gbif',
          paint: { 'raster-opacity': 0.7 },
        });
        applyVisibility(created, visRef.current.layers, visRef.current.gbifOn);
      }
      setMap(created);
    });
    return () => {
      setMap(null);
      try {
        created.remove();
      } catch {
        /* already gone */
      }
    };
  }, [colId, checklistKey, distributions, typeSpecimens]);

  // The taxon's own records are more opaque with a thicker outline, those below it fainter: hue is
  // reserved for the establishment means.
  useEffect(
    () => (map ? show(map, 'focal', distributions, typeSpecimens) : undefined),
    [map, distributions, typeSpecimens],
  );
  useEffect(
    () =>
      map && descendants
        ? show(map, 'children', descendants.distributions, descendants.typeSpecimens)
        : undefined,
    [map, descendants],
  );

  // Adds the areas and specimens to the map as soon as the shapes are there. Returns the clean-up.
  function show(
    on: maplibregl.Map,
    group: 'focal' | 'children',
    areas: (MapAreaRecord | MapAreaGroup)[],
    points: MapPointRecord[],
  ) {
    let cancelled = false;
    areaFeatures(areas)
      .then((shapes) => {
        if (cancelled) return;
        const focal = group === 'focal';
        const pointFeatures = pointsToFeatures(points);
        showAreas(on, `dist-${group}`, shapes, focal ? 0.55 : 0.3, focal ? 2 : 1);
        showPoints(on, `type-${group}`, pointFeatures, focal ? TYPE_FOCAL_COLOR : TYPE_CHILDREN_COLOR);
        applyVisibility(on, visRef.current.layers, visRef.current.gbifOn);
        const added = [...shapes, ...pointFeatures];
        drawnRef.current = [...drawnRef.current, ...added];
        const bounds = added.length > 0 ? boundsOfFeatures(drawnRef.current) : null;
        if (bounds) on.fitBounds(bounds, { padding: 40, maxZoom: 6, duration: focal ? 0 : 500 });
      })
      .catch(() => setFailed(true));
    return () => {
      cancelled = true;
    };
  }

  // Cheap visibility updates when a checkbox toggles, or the GBIF preflight count resolves.
  useEffect(() => {
    if (map) applyVisibility(map, layers, gbifOn);
  }, [map, layers, gbifOn]);

  if (failed) {
    return (
      <Alert color="yellow" variant="light">
        The map could not be initialised in this browser (WebGL may be unavailable).
      </Alert>
    );
  }
  return <div ref={containerRef} style={{ height: 360, width: '100%', borderRadius: 4 }} />;
}
