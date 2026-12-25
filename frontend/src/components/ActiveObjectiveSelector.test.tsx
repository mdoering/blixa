import { afterEach, expect, test, vi } from 'vitest';
import { act, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { notifications } from '@mantine/notifications';
import { renderWithProviders } from '../test/utils';
import * as discussionsApi from '../api/discussions';
import {
  activeObjectiveKey,
  readActiveObjectiveId,
  writeActiveObjectiveId,
} from '../api/activeObjective';
import { server, http, HttpResponse } from '../test/server';
import ActiveObjectiveSelector from './ActiveObjectiveSelector';

afterEach(() => {
  vi.restoreAllMocks();
  localStorage.clear();
  notifications.clean();
});

function mockOpenObjectives(items: { id: number; title: string }[]) {
  return vi.spyOn(discussionsApi, 'listDiscussions').mockResolvedValue({
    items: items.map((i) => ({ id: i.id, title: i.title, status: 'OPEN' })),
    total: items.length,
  } as unknown as discussionsApi.DiscussionPage);
}

test('defaults to "No objective" and lets you pick one (which activates it)', async () => {
  mockOpenObjectives([
    { id: 5, title: 'Revise Felidae' },
    { id: 6, title: 'Check synonyms' },
  ]);
  renderWithProviders(<ActiveObjectiveSelector pid={3} />);

  const trigger = await screen.findByRole('button', { name: 'Active objective' });
  expect(trigger).toHaveTextContent('No objective');

  await userEvent.click(trigger);
  await userEvent.click(await screen.findByText('Revise Felidae'));

  await waitFor(() => expect(readActiveObjectiveId(3)).toBe(5));
  expect(trigger).toHaveTextContent('Revise Felidae');
});

test('creating a new objective activates it', async () => {
  // Dynamic mock mirroring the backend: a created objective appears in the OPEN list's refetch.
  const open: { id: number; title: string; status: string }[] = [];
  vi.spyOn(discussionsApi, 'listDiscussions').mockImplementation(
    async () => ({ items: [...open], total: open.length }) as unknown as discussionsApi.DiscussionPage,
  );
  const create = vi.spyOn(discussionsApi, 'createDiscussion').mockImplementation(async (_pid, payload) => {
    const created = { id: 9, title: payload.title, status: 'OPEN' };
    open.unshift(created);
    return created as unknown as discussionsApi.Discussion;
  });

  renderWithProviders(<ActiveObjectiveSelector pid={3} />);
  await userEvent.click(await screen.findByRole('button', { name: 'Active objective' }));
  await userEvent.click(await screen.findByText(/New objective/));

  await userEvent.type(await screen.findByLabelText('Title'), 'New work');
  await userEvent.click(screen.getByRole('button', { name: /create/i }));

  await waitFor(() => expect(create).toHaveBeenCalledWith(3, { title: 'New work', body: null }));
  await waitFor(() => expect(readActiveObjectiveId(3)).toBe(9));
});

function mockDiscussion(id: number, body: object | null) {
  server.use(
    http.get(`/api/projects/3/discussions/${id}`, () =>
      body ? HttpResponse.json(body) : HttpResponse.json({ error: 'not found' }, { status: 404 }),
    ),
  );
}

test.each([
  ['resolved', { id: 999, title: 'Old work', status: 'RESOLVED' }],
  ['deleted', null],
])('drops a stored objective that was %s, and says so', async (_what, body) => {
  writeActiveObjectiveId(3, 999); // stale: not in the OPEN list below
  mockDiscussion(999, body);
  mockOpenObjectives([{ id: 5, title: 'Revise Felidae' }]);

  renderWithProviders(<ActiveObjectiveSelector pid={3} />);
  await screen.findByRole('button', { name: 'Active objective' });

  await waitFor(() => expect(readActiveObjectiveId(3)).toBeNull());
  expect(screen.getByRole('button', { name: 'Active objective' })).toHaveTextContent('No objective');
  expect(await screen.findByText(/Your work objective is no longer open/)).toBeInTheDocument();
});

test('keeps an open objective that is not on the list, e.g. one of more than 100', async () => {
  writeActiveObjectiveId(3, 999);
  mockDiscussion(999, { id: 999, title: 'Older work', status: 'OPEN' });
  mockOpenObjectives([{ id: 5, title: 'Revise Felidae' }]);

  renderWithProviders(<ActiveObjectiveSelector pid={3} />);
  const trigger = await screen.findByRole('button', { name: 'Active objective' });
  await waitFor(() => expect(trigger).toHaveTextContent('Older work'));
  expect(readActiveObjectiveId(3)).toBe(999);
});

test('keeps the objective if looking it up fails', async () => {
  writeActiveObjectiveId(3, 999);
  let asked = 0;
  server.use(
    http.get('/api/projects/3/discussions/999', () => {
      asked += 1;
      return HttpResponse.error();
    }),
  );
  mockOpenObjectives([]);

  renderWithProviders(<ActiveObjectiveSelector pid={3} />);
  const trigger = await screen.findByRole('button', { name: 'Active objective' });
  await waitFor(() => expect(asked).toBe(1));
  await waitFor(() => expect(trigger).toHaveTextContent('Discussion #999'));
  expect(readActiveObjectiveId(3)).toBe(999);
});

test('follows a change made elsewhere: by the api client, or in another tab', async () => {
  mockOpenObjectives([{ id: 5, title: 'Revise Felidae' }]);
  renderWithProviders(<ActiveObjectiveSelector pid={3} />);
  const trigger = await screen.findByRole('button', { name: 'Active objective' });

  act(() => writeActiveObjectiveId(3, 5));
  await waitFor(() => expect(trigger).toHaveTextContent('Revise Felidae'));

  localStorage.removeItem(activeObjectiveKey(3));
  act(() => void window.dispatchEvent(new StorageEvent('storage')));
  expect(trigger).toHaveTextContent('No objective');
});
