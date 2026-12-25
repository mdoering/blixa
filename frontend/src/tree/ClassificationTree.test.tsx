import { screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { expect, test, vi } from 'vitest';
import { renderWithProviders } from '../test/utils';
import { server, http, HttpResponse } from '../test/server';
import ClassificationTree from './ClassificationTree';

const animalia = {
  id: 1,
  scientificName: 'Animalia',
  authorship: null,
  rank: 'KINGDOM',
  status: 'ACCEPTED',
  ordinal: 1,
  childCount: 1,
};
const plantae = {
  id: 2,
  scientificName: 'Plantae',
  authorship: null,
  rank: 'KINGDOM',
  status: 'ACCEPTED',
  ordinal: 2,
  childCount: 0,
};
const chordata = {
  id: 3,
  scientificName: 'Chordata',
  authorship: 'Bateson, 1885',
  rank: 'PHYLUM',
  status: 'ACCEPTED',
  ordinal: 1,
  childCount: 0,
};

function mockRootsAndChildren() {
  server.use(
    http.get('/api/projects/7/tree/roots', () => HttpResponse.json([animalia, plantae])),
    http.get('/api/projects/7/tree/children/1', () => HttpResponse.json([chordata])),
  );
}

test('renders roots and only shows a chevron for nodes with children', async () => {
  mockRootsAndChildren();
  renderWithProviders(<ClassificationTree pid={7} selectedId={null} onSelect={() => {}} />);

  expect(await screen.findByText('Animalia')).toBeInTheDocument();
  expect(screen.getByText('Plantae')).toBeInTheDocument();
  // Animalia (childCount 1) gets exactly one expand chevron; Plantae (childCount 0) gets none.
  expect(screen.getAllByRole('button', { name: /expand/i })).toHaveLength(1);
});

test('expanding a node lazily loads and renders its children', async () => {
  mockRootsAndChildren();
  renderWithProviders(<ClassificationTree pid={7} selectedId={null} onSelect={() => {}} />);

  await screen.findByText('Animalia');
  expect(screen.queryByText('Chordata')).not.toBeInTheDocument();

  await userEvent.click(screen.getByRole('button', { name: /expand/i }));
  expect(await screen.findByText('Chordata')).toBeInTheDocument();
});

test('clicking a label fires onSelect with the node id', async () => {
  mockRootsAndChildren();
  const onSelect = vi.fn();
  renderWithProviders(<ClassificationTree pid={7} selectedId={null} onSelect={onSelect} />);

  await userEvent.click(await screen.findByText('Animalia'));
  expect(onSelect).toHaveBeenCalledWith(1);
});

test('shows a lock indicator on a row with an active foreign lock', async () => {
  mockRootsAndChildren();
  server.use(
    http.get('/api/projects/7/locks', () =>
      HttpResponse.json([
        {
          id: 1,
          entityType: 'name_usage',
          entityId: 1,
          userId: 9,
          username: 'alice',
          acquiredAt: '2026-07-12T00:00:00Z',
          expiresAt: '2026-07-12T00:05:00Z',
          heldByMe: false,
          discussionId: null,
          discussionTitle: null,
        },
      ]),
    ),
  );
  renderWithProviders(<ClassificationTree pid={7} selectedId={null} onSelect={() => {}} />);

  await screen.findByText('Animalia');
  expect(await screen.findByLabelText('alice is editing')).toBeInTheDocument();
  // Plantae (id 2) has no lock -- only one indicator renders.
  expect(screen.getAllByLabelText(/is editing/)).toHaveLength(1);
});

test('shows no lock indicator when the lock list is empty', async () => {
  mockRootsAndChildren();
  renderWithProviders(<ClassificationTree pid={7} selectedId={null} onSelect={() => {}} />);

  await screen.findByText('Animalia');
  expect(screen.queryByLabelText(/is editing/)).not.toBeInTheDocument();
});

test('a node with more children than one page shows "Load N more" and appends the next page', async () => {
  const parent = { ...animalia, childCount: 3 }; // 3 children, but the first page returns only 2
  const kid = (id: number, name: string) => ({
    id,
    scientificName: name,
    authorship: null,
    rank: 'PHYLUM',
    status: 'ACCEPTED',
    ordinal: id,
    childCount: 0,
  });
  server.use(
    http.get('/api/projects/7/tree/roots', () => HttpResponse.json([parent])),
    http.get('/api/projects/7/tree/children/1', ({ request }) => {
      const offset = new URL(request.url).searchParams.get('offset');
      if (offset === '2') return HttpResponse.json([kid(12, 'Third')]);
      return HttpResponse.json([kid(10, 'First'), kid(11, 'Second')]);
    }),
  );
  renderWithProviders(<ClassificationTree pid={7} selectedId={null} onSelect={() => {}} />);

  await userEvent.click(await screen.findByRole('button', { name: /expand/i }));
  expect(await screen.findByText('First')).toBeInTheDocument();
  expect(screen.getByText('Second')).toBeInTheDocument();
  // 2 of 3 loaded -> a precise "Load 1 more" row (childCount is the true total).
  const loadMore = await screen.findByRole('button', { name: /load 1 more/i });

  await userEvent.click(loadMore);
  expect(await screen.findByText('Third')).toBeInTheDocument();
  // all 3 loaded -> the row is gone.
  expect(screen.queryByRole('button', { name: /load .* more/i })).not.toBeInTheDocument();
});

test('with includeUnassessed, requests the unassessed layer and visually marks those nodes', async () => {
  let rootsUrl = '';
  const provisional = {
    id: 5,
    scientificName: 'Provisia nova',
    authorship: null,
    rank: 'SPECIES',
    status: 'UNASSESSED',
    ordinal: 3,
    childCount: 0,
  };
  server.use(
    http.get('/api/projects/7/tree/roots', ({ request }) => {
      rootsUrl = request.url;
      return HttpResponse.json([animalia, provisional]);
    }),
    http.get('/api/projects/7/tree/children/1', () => HttpResponse.json([chordata])),
  );
  renderWithProviders(
    <ClassificationTree pid={7} selectedId={null} onSelect={() => {}} includeUnassessed />,
  );

  expect(await screen.findByText('Provisia nova')).toBeInTheDocument();
  // the tree asked the backend to include the unassessed layer...
  expect(rootsUrl).toContain('unassessed=true');
  // ...and only the unassessed node carries the marker (the accepted root does not).
  expect(screen.getAllByText('Unassessed')).toHaveLength(1);
});

test('a selected name beyond the loaded siblings is shown below "Load more"', async () => {
  const node = (id: number, name: string, childCount = 0) => ({
    id, scientificName: name, authorship: null, rank: 'SPECIES', status: 'ACCEPTED', ordinal: null, childCount,
  });
  const roots = Array.from({ length: 50 }, (_, i) => node(100 + i, `Root ${i}`));
  const names = Array.from({ length: 50 }, (_, i) => node(200 + i, `Aus b${i}`));
  let asked = 0;
  server.use(
    http.get('/api/projects/7/tree/roots', () => HttpResponse.json(roots)),
    http.get('/api/projects/7/tree/children/900', () => HttpResponse.json(names)),
    http.get('/api/projects/7/tree/nodes/:id', ({ params }) => {
      asked++;
      return HttpResponse.json(
        params.id === '900' ? node(900, 'Zygota', 800) : node(Number(params.id), 'Aus zzz'),
      );
    }),
  );
  renderWithProviders(
    <ClassificationTree pid={7} selectedId={999} onSelect={() => {}} revealPath={[900, 999]} />,
  );
  // neither the root nor its child is among the first 50
  const selected = await screen.findByText('Aus zzz', {}, { timeout: 4000 }); // 100 rows take a while
  expect(screen.getAllByText('Aus zzz')).toHaveLength(1);
  const more = screen.getByRole('button', { name: 'Load 749 more' });
  expect(more.compareDocumentPosition(selected) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
  expect(asked).toBe(2);
});
