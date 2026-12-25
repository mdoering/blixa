import { Box, Stack } from '@mantine/core';
import { useQuery } from '@tanstack/react-query';
import { useMemo, useState } from 'react';
import { getPath } from '../api/tree';
import { getUsage, searchUsages } from '../api/usages';
import type { NameUsage } from '../api/types';
import EntitySelect, { type Option } from '../child/EntitySelect';
import ClassificationTree from './ClassificationTree';

export interface TaxonPickerProps {
  pid: number;
  value: number | null;
  onChange: (id: number | null) => void;
  // This name, and with it everything below, can't be picked.
  disabledId?: number;
  maxHeight?: number;
}

const option = (u: NameUsage): Option => ({
  value: String(u.id),
  label: [u.scientificName ?? `#${u.id}`, u.authorship].filter(Boolean).join(' '),
});

// Picks an accepted name, by searching for it or in the tree, which opens at the name found.
export default function TaxonPicker({ pid, value, onChange, disabledId, maxHeight = 320 }: TaxonPickerProps) {
  const [found, setFound] = useState<number | null>(null);
  // Shares its key with TaxonDetail, so a name already open costs no extra request.
  const { data: picked } = useQuery({
    queryKey: ['usage', pid, value],
    queryFn: () => getUsage(pid, value as number),
    enabled: value != null,
  });
  const { data: path } = useQuery({
    queryKey: ['treePath', pid, found],
    queryFn: () => getPath(pid, found as number),
    enabled: found != null && found === value,
  });
  const revealPath = useMemo(() => path?.map((n) => n.id), [path]);

  return (
    <Stack gap="xs">
      <EntitySelect
        value={value == null ? null : String(value)}
        onChange={(v) => {
          const id = v == null ? null : Number(v);
          setFound(id);
          onChange(id);
        }}
        current={picked && picked.id === value ? option(picked) : null}
        ariaLabel="Search for an accepted name"
        placeholder="Search for an accepted name…"
        emptyMessage="Type part of a name"
        queryKey={['acceptedPicker', pid]}
        load={(q) =>
          q
            ? searchUsages(pid, { q, status: 'ACCEPTED', limit: 50, offset: 0 }).then((page) =>
                page.items.filter((u) => u.id !== disabledId).map(option),
              )
            : Promise.resolve([])
        }
      />
      <Box
        style={{
          maxHeight,
          overflowY: 'auto',
          border: '1px solid var(--mantine-color-gray-3)',
          borderRadius: 4,
          padding: 4,
        }}
      >
        <ClassificationTree
          pid={pid}
          selectedId={value}
          onSelect={onChange}
          disabledId={disabledId}
          revealPath={revealPath}
        />
      </Box>
    </Stack>
  );
}
