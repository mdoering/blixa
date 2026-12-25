import { screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { QueryClient } from '@tanstack/react-query';
import type { ReactNode } from 'react';
import { expect, test } from 'vitest';
import { Route, Routes } from 'react-router-dom';
import { renderWithProviders } from '../test/utils';
import { server, http, HttpResponse } from '../test/server';
import { readActiveObjectiveId, writeActiveObjectiveId } from '../api/activeObjective';
import ActiveObjectiveSelector from '../components/ActiveObjectiveSelector';
import DiscussionDetailPage from './DiscussionDetailPage';

const project = { id: 3, title: 'P', role: 'owner' };

const discussion = {
  id: 1,
  projectId: 3,
  title: 'Placement of cats',
  body: 'The parent of #7 is wrong.',
  status: 'OPEN',
  visibility: 'INTERNAL',
  authorId: 9,
  authorOrcid: null,
  authorName: 'alice',
  createdVia: 'UI',
  createdAt: '2026-07-20T00:00:00Z',
  updatedAt: '2026-07-20T00:00:00Z',
  version: 0,
  mentions: { usages: { '7': 'Panthera leo' }, users: {} },
};

const comment = {
  id: 1,
  projectId: 3,
  discussionId: 1,
  body: 'I agree.',
  authorId: 9,
  authorOrcid: null,
  authorName: 'bob',
  createdAt: '2026-07-20T00:00:00Z',
  updatedAt: '2026-07-20T00:00:00Z',
  version: 0,
  mentions: { usages: {}, users: {} },
};

function renderDetail(queryClient?: QueryClient, header: ReactNode = null) {
  return renderWithProviders(
    <>
      {header}
      <Routes>
        <Route path="/projects/:projectId/discussions/:id" element={<DiscussionDetailPage />} />
        <Route path="/projects/:projectId/discussions" element={<div>ALL DISCUSSIONS</div>} />
      </Routes>
    </>,
    { route: '/projects/3/discussions/1', queryClient },
  );
}

test('renders the body with a mention link and the comments', async () => {
  server.use(
    http.get('/api/projects/3', () => HttpResponse.json(project)),
    http.get('/api/projects/3/discussions/1', () => HttpResponse.json(discussion)),
    http.get('/api/projects/3/discussions/1/comments', () => HttpResponse.json([comment])),
  );
  renderDetail();

  expect(await screen.findByRole('heading', { name: 'Placement of cats' })).toBeInTheDocument();
  const mention = await screen.findByRole('link', { name: 'Panthera leo' });
  expect(mention).toHaveAttribute('href', '/projects/3/names?usage=7');
  expect(screen.getByText('I agree.')).toBeInTheDocument();
  expect(screen.getByText('bob')).toBeInTheDocument();
});

test('the Follow button follows the discussion', async () => {
  let followed = false;
  server.use(
    http.get('/api/projects/3', () => HttpResponse.json(project)),
    http.get('/api/projects/3/discussions/1', () =>
      HttpResponse.json({ ...discussion, following: false, followerCount: 1 }),
    ),
    http.get('/api/projects/3/discussions/1/comments', () => HttpResponse.json([])),
    http.post('/api/projects/3/discussions/1/follow', () => {
      followed = true;
      return new HttpResponse(null, { status: 200 });
    }),
  );
  renderDetail();

  await screen.findByRole('heading', { name: 'Placement of cats' });
  await userEvent.click(screen.getByRole('button', { name: /Follow/ }));
  await waitFor(() => expect(followed).toBe(true));
});

test('a public discussion shows the Public badge and a public-page link', async () => {
  server.use(
    http.get('/api/projects/3', () => HttpResponse.json(project)),
    http.get('/api/projects/3/discussions/1', () =>
      HttpResponse.json({ ...discussion, visibility: 'PUBLIC' }),
    ),
    http.get('/api/projects/3/discussions/1/comments', () => HttpResponse.json([])),
  );
  renderDetail();

  await screen.findByRole('heading', { name: 'Placement of cats' });
  expect(screen.getByText('Public')).toBeInTheDocument();
  const link = screen.getByRole('link', { name: /View public page/ });
  expect(link).toHaveAttribute('href', '/p/3/discussions/1');
});

test('a REVIEW discussion can be accepted', async () => {
  let statusBody: unknown = null;
  server.use(
    http.get('/api/projects/3', () => HttpResponse.json(project)),
    http.get('/api/projects/3/discussions/1', () =>
      HttpResponse.json({ ...discussion, status: 'REVIEW' }),
    ),
    http.get('/api/projects/3/discussions/1/comments', () => HttpResponse.json([])),
    http.post('/api/projects/3/discussions/1/status', async ({ request }) => {
      statusBody = await request.json();
      return HttpResponse.json({ ...discussion, status: 'OPEN' });
    }),
  );
  renderDetail();

  await screen.findByRole('heading', { name: 'Placement of cats' });
  await userEvent.click(screen.getByRole('button', { name: 'Accept' }));
  await waitFor(() => expect(statusBody).toEqual({ status: 'OPEN' }));
});

test('posting a comment sends the body', async () => {
  let posted: unknown = null;
  server.use(
    http.get('/api/projects/3', () => HttpResponse.json(project)),
    http.get('/api/projects/3/discussions/1', () => HttpResponse.json(discussion)),
    http.get('/api/projects/3/discussions/1/comments', () => HttpResponse.json([])),
    http.post('/api/projects/3/discussions/1/comments', async ({ request }) => {
      posted = await request.json();
      return HttpResponse.json({ ...comment, body: 'Nice point' }, { status: 201 });
    }),
  );
  renderDetail();

  await screen.findByRole('heading', { name: 'Placement of cats' });
  await userEvent.type(screen.getByLabelText('Add a comment'), 'Nice point');
  await userEvent.click(screen.getByRole('button', { name: 'Comment' }));

  await waitFor(() => expect(posted).toEqual({ body: 'Nice point' }));
});

test('a failed refresh keeps the page and a comment being written; a deleted discussion leaves', async () => {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  server.use(
    http.get('/api/projects/3', () => HttpResponse.json(project)),
    http.get('/api/projects/3/discussions/1', () => HttpResponse.json(discussion)),
    http.get('/api/projects/3/discussions/1/comments', () => HttpResponse.json([])),
  );
  renderDetail(queryClient);
  await userEvent.type(await screen.findByLabelText('Add a comment'), 'half a thought');

  const refresh = () => queryClient.invalidateQueries({ queryKey: ['discussion', 3, 1] });
  server.use(http.get('/api/projects/3/discussions/1', () => HttpResponse.error()));
  await refresh();
  await waitFor(() => expect(queryClient.getQueryState(['discussion', 3, 1])?.status).toBe('error'));
  expect(screen.getByLabelText('Add a comment')).toHaveValue('half a thought');

  server.use(http.get('/api/projects/3/discussions/1', () => new HttpResponse(null, { status: 404 })));
  await refresh();
  expect(await screen.findByText('ALL DISCUSSIONS')).toBeInTheDocument();
});

test('resolving the active objective takes it off the header at once', async () => {
  writeActiveObjectiveId(3, 1);
  let status = 'OPEN';
  const current = () => ({ ...discussion, status });
  server.use(
    http.get('/api/projects/3', () => HttpResponse.json(project)),
    http.get('/api/projects/3/discussions', () =>
      HttpResponse.json(status === 'OPEN' ? { items: [current()], total: 1 } : { items: [], total: 0 }),
    ),
    http.get('/api/projects/3/discussions/1', () => HttpResponse.json(current())),
    http.get('/api/projects/3/discussions/1/comments', () => HttpResponse.json([])),
    http.put('/api/projects/3/discussions/1', () => HttpResponse.json(current())),
    http.post('/api/projects/3/discussions/1/status', async ({ request }) => {
      status = ((await request.json()) as { status: string }).status;
      return HttpResponse.json(current());
    }),
  );
  renderDetail(undefined, <ActiveObjectiveSelector pid={3} />);
  const selector = await screen.findByRole('button', { name: 'Active objective' });
  await waitFor(() => expect(selector).toHaveTextContent('Placement of cats'));

  await userEvent.click(await screen.findByRole('button', { name: 'Edit' }));
  await userEvent.click(await screen.findByRole('textbox', { name: 'Status' }));
  await userEvent.click(await screen.findByRole('option', { name: 'Resolved' }));
  await userEvent.click(screen.getByRole('button', { name: 'Save' }));

  await waitFor(() => expect(selector).toHaveTextContent('No objective'));
  expect(readActiveObjectiveId(3)).toBeNull();
});
