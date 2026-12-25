import { Button, Group, Menu, Modal, Stack, Text, TextInput } from '@mantine/core';
import { useDisclosure } from '@mantine/hooks';
import { IconChevronDown, IconPlus, IconTarget } from '@tabler/icons-react';
import { notifications } from '@mantine/notifications';
import { useEffect, useState, useSyncExternalStore } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { isGone, messageFor } from '../api/client';
import {
  readActiveObjectiveId,
  subscribeActiveObjective,
  writeActiveObjectiveId,
} from '../api/activeObjective';
import { dropClosedObjective } from '../api/closedObjective';
import {
  createDiscussion,
  getDiscussion,
  listDiscussions,
  type DiscussionPage,
} from '../api/discussions';

// The prominent top-right selector for the active work objective (an OPEN discussion). While an
// objective is active, this project's subsequent tracked changes + locks attach to it (the api()
// client sends X-Objective-Id). "No objective" is the default and first-class -- picking one is an
// opt-in that never gates ordinary editing. A stale stored id (its discussion closed/gone) is
// reconciled to None so it can't 400 every write; if a write finds out first, the api() client does
// the same.
export default function ActiveObjectiveSelector({ pid }: { pid: number }) {
  const queryClient = useQueryClient();
  const activeId = useSyncExternalStore(subscribeActiveObjective, () => readActiveObjectiveId(pid));
  const [createOpen, createHandlers] = useDisclosure(false);
  const [newTitle, setNewTitle] = useState('');

  const { data: objectives, refetch } = useQuery({
    queryKey: ['objectives', pid],
    queryFn: () => listDiscussions(pid, { status: 'OPEN', limit: 100, offset: 0 }),
  });
  const openObjectives = objectives?.items ?? [];

  const setActive = (id: number | null) => writeActiveObjectiveId(pid, id);

  // Reconcile a stale selection: once the OPEN list has loaded and the stored id isn't among them,
  // look at the discussion itself, and drop it if it was resolved or deleted -- otherwise every write
  // would 400. It can also be open: created in another tab a moment ago, or beyond the listed ones.
  const listed = openObjectives.find((d) => d.id === activeId);
  const unlisted = objectives != null && activeId != null && !listed;
  const lookup = useQuery({
    queryKey: ['discussion', pid, activeId],
    queryFn: () => getDiscussion(pid, activeId as number),
    enabled: unlisted,
  });
  const closed =
    unlisted &&
    !lookup.isFetching &&
    (isGone(lookup.error) || (lookup.data != null && lookup.data.status !== 'OPEN'));
  useEffect(() => {
    if (closed && activeId != null) dropClosedObjective(pid, activeId);
  }, [closed, pid, activeId]);

  const activeTitle =
    activeId == null ? null : (listed?.title ?? lookup.data?.title ?? `Discussion #${activeId}`);

  const createMut = useMutation({
    mutationFn: () => createDiscussion(pid, { title: newTitle.trim(), body: null }),
    onSuccess: (created) => {
      // Seed the new objective into the OPEN list *before* activating it, so the reconciliation
      // above knows it is open, without looking it up.
      queryClient.setQueryData<DiscussionPage>(['objectives', pid], (old) =>
        old ? { ...old, items: [created, ...old.items], total: old.total + 1 } : { items: [created], total: 1 },
      );
      setActive(created.id);
      queryClient.invalidateQueries({ queryKey: ['objectives', pid] });
      queryClient.invalidateQueries({ queryKey: ['discussions', pid] });
      setNewTitle('');
      createHandlers.close();
    },
    onError: (e) => notifications.show({ color: 'red', message: messageFor(e, 'Could not create objective') }),
  });

  return (
    <>
      <Menu position="bottom-end" withinPortal shadow="md" width={280} onOpen={() => refetch()}>
        <Menu.Target>
          <Button
            variant={activeId != null ? 'light' : 'subtle'}
            color={activeId != null ? 'grape' : 'gray'}
            size="sm"
            leftSection={<IconTarget size={16} />}
            rightSection={<IconChevronDown size={14} />}
            aria-label="Active objective"
          >
            <Text size="sm" truncate maw={180}>
              {activeTitle ?? 'No objective'}
            </Text>
          </Button>
        </Menu.Target>
        <Menu.Dropdown>
          <Menu.Label>Working on</Menu.Label>
          <Menu.Item onClick={() => setActive(null)} disabled={activeId == null}>
            No objective
          </Menu.Item>
          {openObjectives.length > 0 && <Menu.Divider />}
          {openObjectives.map((d) => (
            <Menu.Item
              key={d.id}
              onClick={() => setActive(d.id)}
              fw={d.id === activeId ? 700 : undefined}
            >
              <Text size="sm" truncate maw={240}>
                {d.title}
              </Text>
            </Menu.Item>
          ))}
          <Menu.Divider />
          <Menu.Item leftSection={<IconPlus size={14} />} onClick={createHandlers.open}>
            New objective…
          </Menu.Item>
        </Menu.Dropdown>
      </Menu>

      <Modal opened={createOpen} onClose={createHandlers.close} title="New objective" size="md">
        <Stack>
          <TextInput
            label="Title"
            placeholder="e.g. Revise genus Abies"
            data-autofocus
            value={newTitle}
            onChange={(e) => setNewTitle(e.currentTarget.value)}
            onKeyDown={(e) => {
              if (e.key === 'Enter' && newTitle.trim()) createMut.mutate();
            }}
          />
          <Text size="xs" c="dimmed">
            Creates an internal discussion you'll work under. Your subsequent changes attach to it.
          </Text>
          <Group justify="flex-end">
            <Button variant="default" onClick={createHandlers.close}>
              Cancel
            </Button>
            <Button
              loading={createMut.isPending}
              disabled={!newTitle.trim()}
              onClick={() => createMut.mutate()}
            >
              Create &amp; activate
            </Button>
          </Group>
        </Stack>
      </Modal>
    </>
  );
}
