import { Suspense, lazy, useState } from 'react';
import { Alert, Button, Center, Checkbox, Group, Loader, Paper, Stack, Text } from '@mantine/core';
import { IconMap } from '@tabler/icons-react';
import { useQuery } from '@tanstack/react-query';
import { getMapChildren, getMapData } from '../../api/map';
import { getProject } from '../../api/projects';
import MatchColModal from './MatchColModal';
import { GBIF_CHECKLIST_KEY, getGbifCount } from './mapUrls';
import { legendFor } from './distributionStyle';
import type { LayerVisibility } from './MapView';

// maplibre-gl lives entirely inside MapView; lazy-load it so its ~230KB (gzip) bundle stays out
// of the main entry chunk.
const LazyMapView = lazy(() => import('./MapView'));

const MAX_NOT_MAPPABLE = 30;

interface Props {
  pid: number;
  usageId: number;
  canEdit: boolean;
}

export default function DistributionMapPanel({ pid, usageId, canEdit }: Props) {
  const mapQuery = useQuery({
    queryKey: ['map', pid, usageId],
    queryFn: () => getMapData(pid, usageId),
  });
  const { data: project } = useQuery({
    queryKey: ['project', pid],
    queryFn: () => getProject(pid),
  });

  const [layers, setLayers] = useState<LayerVisibility>({
    distFocal: true,
    distChildren: false,
    typeFocal: true,
    typeChildren: false,
  });
  // GBIF default follows the project setting + a COL match; null = "follow default", otherwise a
  // user override. Kept user-toggleable either way.
  const [gbifOverride, setGbifOverride] = useState<boolean | null>(null);

  const [matchOpen, setMatchOpen] = useState(false);

  // Everything below the taxon is asked for once one of its layers is switched on: for a large group,
  // that is a lot of data.
  const childrenQuery = useQuery({
    queryKey: ['mapChildren', pid, usageId],
    queryFn: () => getMapChildren(pid, usageId),
    enabled: layers.distChildren || layers.typeChildren,
  });
  const descendants = childrenQuery.data;

  const mapData = mapQuery.data;
  const colId = mapData?.colId ?? null;

  // Preflight: does GBIF actually have any occurrences for this COL id? Loading or a failed
  // count both resolve `data` to undefined, which we treat as "available" (optimistic) — a
  // transient GBIF hiccup must not hide the layer. Only a CONFIRMED zero greys it out.
  const countQuery = useQuery({
    queryKey: ['gbifCount', colId],
    enabled: !!colId,
    queryFn: () => getGbifCount(colId as string),
  });
  const gbifAvailable = countQuery.data === undefined ? true : countQuery.data > 0;

  const gbifDefault = !!(project?.gbifOccurrenceLayer && colId);
  const gbifOn = gbifOverride ?? gbifDefault;

  const toggle = (key: keyof LayerVisibility) => (checked: boolean) =>
    setLayers((prev) => ({ ...prev, [key]: checked }));

  if (mapQuery.isLoading) {
    return (
      <Center h={120}>
        <Loader size="sm" />
      </Center>
    );
  }
  if (!mapData) {
    return (
      <Alert color="red" variant="light">
        Could not load map data.
      </Alert>
    );
  }

  const areas = [
    ...mapData.distributions,
    ...(layers.distChildren ? (descendants?.distributions ?? []) : []),
  ];
  // Free-text areas without a gazetteer code cannot be drawn on the map.
  const notMappable = [...new Set(areas.filter((d) => !d.areaId).flatMap((d) => d.area ?? []))];
  // Establishment-means colour legend for the coded distributions actually present.
  const legend = legendFor(areas.filter((d) => d.areaId));
  const specimensLeftOut =
    layers.typeChildren && descendants
      ? descendants.typeSpecimenCount - descendants.typeSpecimens.length
      : 0;

  return (
    <Paper withBorder p="sm">
      <Stack gap="xs">
        <Group justify="space-between" align="center">
          <Group gap="lg">
            <Checkbox
              label="Distribution (focal)"
              checked={layers.distFocal}
              onChange={(e) => toggle('distFocal')(e.currentTarget.checked)}
            />
            <Checkbox
              label="Distribution (children)"
              checked={layers.distChildren}
              onChange={(e) => toggle('distChildren')(e.currentTarget.checked)}
            />
            <Checkbox
              label="Type specimens (focal)"
              checked={layers.typeFocal}
              onChange={(e) => toggle('typeFocal')(e.currentTarget.checked)}
            />
            <Checkbox
              label="Type specimens (children)"
              checked={layers.typeChildren}
              onChange={(e) => toggle('typeChildren')(e.currentTarget.checked)}
            />
            {colId && !gbifAvailable && (
              <Checkbox label="GBIF occurrences (none)" checked={false} disabled />
            )}
            {colId && gbifAvailable && (
              <Checkbox
                label="GBIF occurrences"
                checked={gbifOn}
                onChange={(e) => setGbifOverride(e.currentTarget.checked)}
              />
            )}
            {childrenQuery.isLoading && <Loader size="xs" aria-label="Loading the children" />}
          </Group>
        </Group>

        {childrenQuery.isError && (
          <Text size="xs" c="red">
            Could not load the children. Switch the layer off and on to try again.
          </Text>
        )}

        {!colId && (
          <Alert color="blue" variant="light" icon={<IconMap size={16} />} title="Not matched to COL yet">
            <Group justify="space-between" align="center">
              <Text size="sm">
                This taxon is not linked to a Catalogue of Life id, so GBIF occurrences cannot be shown.
              </Text>
              {canEdit && (
                <Button size="xs" variant="light" onClick={() => setMatchOpen(true)}>
                  Match to COL
                </Button>
              )}
            </Group>
          </Alert>
        )}

        <Suspense
          fallback={
            <Center h={360}>
              <Loader size="sm" />
            </Center>
          }
        >
          <LazyMapView
            colId={colId}
            checklistKey={GBIF_CHECKLIST_KEY}
            distributions={mapData.distributions}
            typeSpecimens={mapData.typeSpecimens}
            descendants={descendants}
            layers={layers}
            gbifEnabled={gbifOn && !!colId}
            gbifAvailable={gbifAvailable}
          />
        </Suspense>

        {legend.length > 0 && (
          <Group gap="md" mt={4}>
            {legend.map((e) => (
              <Group key={e.label} gap={6} wrap="nowrap">
                <span
                  aria-hidden
                  style={{
                    width: 12,
                    height: 12,
                    borderRadius: 2,
                    background: e.color,
                    display: 'inline-block',
                  }}
                />
                <Text size="xs" c="dimmed">
                  {e.label}
                </Text>
              </Group>
            ))}
          </Group>
        )}

        {notMappable.length > 0 && (
          <Text size="xs" c="dimmed">
            Not mappable (free-text area only): {notMappable.slice(0, MAX_NOT_MAPPABLE).join(', ')}
            {notMappable.length > MAX_NOT_MAPPABLE &&
              ` and ${(notMappable.length - MAX_NOT_MAPPABLE).toLocaleString('en')} more`}
          </Text>
        )}

        {specimensLeftOut > 0 && descendants && (
          <Text size="xs" c="dimmed">
            Showing {descendants.typeSpecimens.length.toLocaleString('en')} of{' '}
            {descendants.typeSpecimenCount.toLocaleString('en')} type specimens of the children. Open a
            smaller group to see all of its specimens.
          </Text>
        )}
      </Stack>

      <MatchColModal pid={pid} usageId={usageId} opened={matchOpen} onClose={() => setMatchOpen(false)} />
    </Paper>
  );
}
