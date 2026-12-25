import { ActionIcon, Badge, Box, Group, Loader, Stack, Text, ThemeIcon, Tooltip, UnstyledButton } from '@mantine/core';
import { IconChevronDown, IconChevronRight, IconLock } from '@tabler/icons-react';
import { useEffect, useRef, useState } from 'react';
import { useInfiniteQuery, useQuery } from '@tanstack/react-query';
import { getChildren } from '../api/tree';
import { listLocks } from '../api/locks';
import type { TreeNode } from '../api/types';
import NameActionMenu from '../names/NameActionMenu';
import { useNodeToReveal } from './ClassificationTree';

// Children are fetched a page at a time; a node with more shows a "Load more" row (see below).
const CHILDREN_PAGE = 50;

const INDENT_PX = 20;

export interface TreeNodeRowProps {
  pid: number;
  node: TreeNode;
  depth: number;
  selectedId: number | null;
  onSelect: (id: number) => void;
  canEdit?: boolean;
  // Called after this row's (or any descendant row's) delete succeeds, with the deleted usage's
  // id -- lets the page clear its selection if the deleted row was the one selected.
  onAfterDelete?: (deletedId: number) => void;
  // See ClassificationTree: when this row's node matches, it (and its subtree) is disabled as a
  // Move target -- non-selectable and non-expandable.
  disabledId?: number;
  // Threaded down from the "Show unassessed" toggle so every children fetch includes (or excludes)
  // UNASSESSED nodes consistently with the level above.
  includeUnassessed?: boolean;
  // See ClassificationTree: root to selected usage, so that a deep-linked one becomes visible.
  revealPath?: readonly number[];
}

export default function TreeNodeRow({
  pid,
  node,
  depth,
  selectedId,
  onSelect,
  canEdit = false,
  onAfterDelete,
  disabledId,
  includeUnassessed = false,
  revealPath,
}: TreeNodeRowProps) {
  const [expanded, setExpanded] = useState(false);
  const rowRef = useRef<HTMLDivElement>(null);
  const [hovered, setHovered] = useState(false);
  const [menuOpened, setMenuOpened] = useState(false);
  const disabled = disabledId === node.id;
  // A disabled node's whole subtree is off-limits as a target, so it can't be expanded to reach it.
  const hasChildren = node.childCount > 0 && !disabled;
  const selected = selectedId === node.id;
  // UNASSESSED ("provisionally accepted") nodes only appear when the toggle is on; mark them so they
  // read as provisional/awaiting-review rather than part of the accepted backbone.
  const unassessed = node.status === 'UNASSESSED';

  // Open this node when it lies on the path to the selected usage (it stays user-collapsible), and
  // bring the selected row into view once it renders -- a no-op when it's already visible.
  const revealedChildId = revealPath?.[revealPath.indexOf(node.id) + 1 || revealPath.length];
  const onRevealPath = revealedChildId !== undefined;
  useEffect(() => {
    if (onRevealPath) setExpanded(true);
  }, [onRevealPath]);
  useEffect(() => {
    if (selected) rowRef.current?.scrollIntoView?.({ block: 'nearest' });
  }, [selected]);

  // Lazy + paged: children are only fetched once this node is expanded (and stay cached
  // afterwards), a page of CHILDREN_PAGE at a time. node.childCount is the true total, so we know
  // exactly how many remain -- a "Load N more" row fetches the next page and appends. Without this
  // a node with >50 children was silently truncated.
  const {
    data: childrenPages,
    isLoading,
    isFetching,
    fetchNextPage,
    isFetchingNextPage,
  } = useInfiniteQuery({
    queryKey: ['treeChildren', pid, node.id, includeUnassessed],
    queryFn: ({ pageParam }) =>
      getChildren(pid, node.id, { unassessed: includeUnassessed, limit: CHILDREN_PAGE, offset: pageParam }),
    initialPageParam: 0,
    getNextPageParam: (_last, allPages) => {
      const loaded = allPages.reduce((n, p) => n + p.length, 0);
      return loaded < node.childCount ? loaded : undefined;
    },
    enabled: expanded && hasChildren,
  });
  const children = childrenPages?.pages.flat() ?? [];
  const revealed = useNodeToReveal(
    pid, revealedChildId, children, !!childrenPages && !isFetching, includeUnassessed);
  const remaining = node.childCount - children.length - (revealed ? 1 : 0);

  // Every row asks for the same project-wide lock list -- the tree is lazy-recursive (each row
  // fetches its own children), so there's no single container to fetch this once and thread down
  // through the recursion. TanStack Query dedupes same-key requests, so N rows sharing
  // ['locks', pid] still cost a single network fetch (see TaxonDetail for the same pattern).
  const { data: locks } = useQuery({
    queryKey: ['locks', pid],
    queryFn: () => listLocks(pid),
    refetchInterval: 20_000,
  });
  const lock = locks?.find((l) => l.entityType === 'name_usage' && l.entityId === node.id);

  const childRow = (child: TreeNode) => (
    <TreeNodeRow
      key={child.id}
      pid={pid}
      node={child}
      depth={depth + 1}
      selectedId={selectedId}
      onSelect={onSelect}
      canEdit={canEdit}
      onAfterDelete={onAfterDelete}
      disabledId={disabledId}
      includeUnassessed={includeUnassessed}
      revealPath={revealPath}
    />
  );

  return (
    // content-visibility virtualization-lite: the browser skips layout + paint of this node's
    // subtree while it's scrolled off-screen, so a deeply-expanded tree scrolls smoothly without a
    // full windowing rewrite. Nested (every TreeNodeRow gets it), so each node skips independently;
    // `contain-intrinsic-size: auto <h>` reserves a row's height when skipped and remembers the real
    // size once rendered (avoids scrollbar jumpiness). Rows stay in the DOM — this cuts paint/layout
    // cost, not React reconciliation; a full react-virtual windowing is the heavier follow-up.
    <Stack gap={0} style={{ contentVisibility: 'auto', containIntrinsicSize: 'auto 32px' }}>
      <Group
        ref={rowRef}
        gap={4}
        wrap="nowrap"
        pl={depth * INDENT_PX}
        py={2}
        onMouseEnter={() => setHovered(true)}
        onMouseLeave={() => setHovered(false)}
        onContextMenu={(e) => {
          if (!canEdit) return;
          e.preventDefault();
          setMenuOpened(true);
        }}
      >
        {hasChildren ? (
          <ActionIcon
            variant="subtle"
            color="gray"
            size="sm"
            aria-label={expanded ? 'Collapse' : 'Expand'}
            onClick={() => setExpanded((e) => !e)}
          >
            {expanded ? <IconChevronDown size={14} /> : <IconChevronRight size={14} />}
          </ActionIcon>
        ) : (
          <div style={{ width: 28, flexShrink: 0 }} />
        )}
        <Group
          gap={6}
          wrap="nowrap"
          onClick={() => !disabled && onSelect(node.id)}
          style={{
            cursor: disabled ? 'not-allowed' : 'pointer',
            opacity: disabled ? 0.45 : 1,
            flex: 1,
            borderRadius: 4,
            paddingInline: 4,
            backgroundColor: selected ? 'var(--mantine-color-blue-light)' : undefined,
          }}
        >
          {node.rank && (
            <Badge size="xs" variant="light" color="gray" style={{ flexShrink: 0 }}>
              {node.rank}
            </Badge>
          )}
          {lock && (
            <Tooltip label={`${lock.username} is editing`} withArrow>
              <ThemeIcon
                size="xs"
                variant="light"
                color={lock.heldByMe ? 'gray' : 'orange'}
                aria-label={`${lock.username} is editing`}
                style={{ flexShrink: 0 }}
              >
                <IconLock size={12} />
              </ThemeIcon>
            </Tooltip>
          )}
          {unassessed && (
            <Tooltip label="Unassessed — provisionally accepted, awaiting review" withArrow>
              <Badge size="xs" variant="light" color="blue" style={{ flexShrink: 0 }}>
                Unassessed
              </Badge>
            </Tooltip>
          )}
          <Text size="sm" fw={selected ? 700 : 400} fs={unassessed ? 'italic' : undefined} truncate>
            {node.scientificName}
          </Text>
          {node.authorship && (
            <Text c="dimmed" size="xs" truncate>
              {node.authorship}
            </Text>
          )}
        </Group>
        <Box style={{ opacity: hovered || selected || menuOpened ? 1 : 0, flexShrink: 0 }}>
          <NameActionMenu
            pid={pid}
            usage={node}
            canEdit={canEdit}
            onSelect={onSelect}
            opened={menuOpened}
            onChange={setMenuOpened}
            onAfterDelete={onAfterDelete}
          />
        </Box>
      </Group>
      {expanded && (
        <Stack gap={0}>
          {isLoading && (
            <Text size="xs" c="dimmed" pl={(depth + 1) * INDENT_PX + 28}>
              <Loader size="xs" mr={4} style={{ verticalAlign: 'middle' }} />
              Loading…
            </Text>
          )}
          {/* Children render in full per loaded page; virtualization of the rendered rows is a
              separate follow-up. */}
          {children.map(childRow)}
          {remaining > 0 && !isLoading && (
            <UnstyledButton
              onClick={() => fetchNextPage()}
              disabled={isFetchingNextPage}
              pl={(depth + 1) * INDENT_PX + 28}
              py={4}
            >
              <Group gap={6} wrap="nowrap">
                {isFetchingNextPage ? (
                  <Loader size="xs" />
                ) : (
                  <IconChevronDown size={14} />
                )}
                <Text size="xs" c="dimmed">
                  {isFetchingNextPage ? 'Loading…' : `Load ${remaining} more`}
                </Text>
              </Group>
            </UnstyledButton>
          )}
          {revealed && childRow(revealed)}
        </Stack>
      )}
    </Stack>
  );
}
