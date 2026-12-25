import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { expect, test } from 'vitest';
import { Route, Routes } from 'react-router-dom';
import { renderWithProviders } from '../test/utils';
import { server, http, HttpResponse } from '../test/server';
import NameSearchPage from './NameSearchPage';

const abiesAlba = {
  id: 1,
  parentId: null,
  status: 'ACCEPTED',
  scientificName: 'Abies alba',
  authorship: 'Mill.',
  rank: 'species',
  version: 0,
};

const abiesNigra = {
  id: 2,
  parentId: null,
  status: 'SYNONYM',
  scientificName: 'Abies nigra',
  authorship: null,
  rank: 'species',
  version: 0,
};

// Fuller detail shape TaxonDetail's own GET returns (used by the deep-link test below).
const abiesAlbaDetail = {
  ...abiesAlba,
  namePhrase: null,
  extinct: null,
  environment: null,
  temporalRangeStart: null,
  temporalRangeEnd: null,
  uninomial: null,
  genus: 'Abies',
  infragenericEpithet: null,
  specificEpithet: 'alba',
  infraspecificEpithet: null,
  cultivarEpithet: null,
  notho: null,
  combinationAuthorship: null,
  combinationExAuthorship: null,
  combinationAuthorshipYear: null,
  basionymAuthorship: null,
  basionymExAuthorship: null,
  basionymAuthorshipYear: null,
  sanctioningAuthor: null,
  nomStatus: null,
  publishedInReferenceId: null,
  publishedInYear: null,
  publishedInPage: null,
  publishedInPageLink: null,
  gender: null,
  etymology: null,
  nameType: 'SCIENTIFIC',
  parseState: 'COMPLETE',
  remarks: null,
  formattedName: 'Abies alba Mill.',
  acceptedParentIds: [],
  synonymIds: [],
};

// Both rows satisfy the (much larger) NameUsage shape structurally-enough for the table's
// columns (scientificName/authorship/rank/status) and for NameActionMenu's minimal usage shape;
// TaxonDetail's own request is mocked separately below with the fuller shape it needs.
const project = {
  id: 9,
  title: 'Life',
  alias: null,
  description: null,
  nomCode: null,
  license: null,
  geographicScope: null,
  taxonomicScope: null,
  role: 'owner',
};

function renderPage() {
  return renderWithProviders(
    <Routes>
      <Route path="/projects/:projectId/names" element={<NameSearchPage />} />
    </Routes>,
    { route: '/projects/9/names' },
  );
}

test('rows render from the search results', async () => {
  server.use(
    http.get('/api/projects/9', () => HttpResponse.json(project)),
    http.get('/api/projects/9/usages', () =>
      HttpResponse.json({ items: [abiesAlba, abiesNigra], total: 2 }),
    ),
  );
  renderPage();

  expect(await screen.findByText('Abies alba')).toBeInTheDocument();
  expect(screen.getByText('Abies nigra')).toBeInTheDocument();
  expect(screen.getByText('Mill.')).toBeInTheDocument();

  // Status chips are the title-case 3-letter abbreviation (not the old ALL-CAPS form), rendered
  // as a plain badge with no hover-tooltip popover around it.
  expect(screen.getByText('Acc')).toBeInTheDocument();
  expect(screen.getByText('Syn')).toBeInTheDocument();
  expect(screen.queryByText('ACC')).not.toBeInTheDocument();
  expect(screen.queryByText('SYN')).not.toBeInTheDocument();

  // The Status column header renders its full word (the column was widened so it isn't clipped).
  expect(screen.getByText('Status')).toBeInTheDocument();
});

test('the page heading is an h3, matching the References page', async () => {
  server.use(
    http.get('/api/projects/9', () => HttpResponse.json(project)),
    http.get('/api/projects/9/usages', () =>
      HttpResponse.json({ items: [abiesAlba, abiesNigra], total: 2 }),
    ),
  );
  renderPage();

  expect(
    await screen.findByRole('heading', { name: 'Names', level: 3 }),
  ).toBeInTheDocument();
});

test('setting the status filter re-queries with status= and shows the filtered set', async () => {
  const seenStatuses: (string | null)[] = [];
  server.use(
    http.get('/api/projects/9', () => HttpResponse.json(project)),
    http.get('/api/projects/9/usages', ({ request }) => {
      const url = new URL(request.url);
      const status = url.searchParams.get('status');
      seenStatuses.push(status);
      if (status === 'SYNONYM') {
        return HttpResponse.json({ items: [abiesNigra], total: 1 });
      }
      return HttpResponse.json({ items: [abiesAlba, abiesNigra], total: 2 });
    }),
  );
  renderPage();

  await screen.findByText('Abies alba');

  await userEvent.click(screen.getByPlaceholderText('Status'));
  await userEvent.click(await screen.findByRole('option', { name: 'Synonym' }));

  await waitFor(() => expect(seenStatuses).toContain('SYNONYM'));
  await waitFor(() => expect(screen.queryByText('Abies alba')).not.toBeInTheDocument());
  expect(screen.getByText('Abies nigra')).toBeInTheDocument();
});

test('total drives the pager row count', async () => {
  server.use(
    http.get('/api/projects/9', () => HttpResponse.json(project)),
    http.get('/api/projects/9/usages', () =>
      HttpResponse.json({ items: [abiesAlba, abiesNigra], total: 37 }),
    ),
  );
  renderPage();

  await screen.findByText('Abies alba');
  expect(await screen.findByText(/of 37/)).toBeInTheDocument();
});

test('clicking a row shows the taxon detail on the right', async () => {
  server.use(
    http.get('/api/projects/9', () => HttpResponse.json(project)),
    http.get('/api/projects/9/usages', () =>
      HttpResponse.json({ items: [abiesAlba, abiesNigra], total: 2 }),
    ),
    http.get('/api/projects/9/usages/1', () =>
      HttpResponse.json({
        id: 1,
        parentId: null,
        status: 'ACCEPTED',
        namePhrase: null,
        extinct: null,
        environment: null,
        temporalRangeStart: null,
        temporalRangeEnd: null,
        scientificName: 'Abies alba',
        authorship: 'Mill.',
        rank: 'species',
        uninomial: null,
        genus: 'Abies',
        infragenericEpithet: null,
        specificEpithet: 'alba',
        infraspecificEpithet: null,
        cultivarEpithet: null,
        notho: null,
        combinationAuthorship: null,
        combinationExAuthorship: null,
        combinationAuthorshipYear: null,
        basionymAuthorship: null,
        basionymExAuthorship: null,
        basionymAuthorshipYear: null,
        sanctioningAuthor: null,
        nomStatus: null,
        publishedInReferenceId: null,
        publishedInYear: null,
        publishedInPage: null,
        publishedInPageLink: null,
        gender: null,
        etymology: null,
        nameType: 'SCIENTIFIC',
        parseState: 'COMPLETE',
        remarks: null,
        formattedName: 'Abies alba Mill.',
        acceptedParentIds: [],
        synonymIds: [],
        version: 0,
      }),
    ),
    http.get('/api/projects/9/usages/1/synonyms', () => HttpResponse.json([])),
    http.get('/api/projects/9/issues', () => HttpResponse.json([])),
  );
  renderPage();

  expect(screen.getByText('Select a name to see its details.')).toBeInTheDocument();

  await userEvent.click(await screen.findByText('Abies alba'));

  await screen.findByLabelText('Scientific name');
  expect(screen.getByLabelText('Scientific name')).toHaveValue('Abies alba');
});

test('deleting the currently-selected row clears the detail pane', async () => {
  server.use(
    http.get('/api/projects/9', () => HttpResponse.json(project)),
    http.get('/api/projects/9/usages', () =>
      HttpResponse.json({ items: [abiesAlba, abiesNigra], total: 2 }),
    ),
    http.get('/api/projects/9/usages/1', () =>
      HttpResponse.json({
        id: 1,
        parentId: null,
        status: 'ACCEPTED',
        namePhrase: null,
        extinct: null,
        environment: null,
        temporalRangeStart: null,
        temporalRangeEnd: null,
        scientificName: 'Abies alba',
        authorship: 'Mill.',
        rank: 'species',
        uninomial: null,
        genus: 'Abies',
        infragenericEpithet: null,
        specificEpithet: 'alba',
        infraspecificEpithet: null,
        cultivarEpithet: null,
        notho: null,
        combinationAuthorship: null,
        combinationExAuthorship: null,
        combinationAuthorshipYear: null,
        basionymAuthorship: null,
        basionymExAuthorship: null,
        basionymAuthorshipYear: null,
        sanctioningAuthor: null,
        nomStatus: null,
        publishedInReferenceId: null,
        publishedInYear: null,
        publishedInPage: null,
        publishedInPageLink: null,
        gender: null,
        etymology: null,
        nameType: 'SCIENTIFIC',
        parseState: 'COMPLETE',
        remarks: null,
        formattedName: 'Abies alba Mill.',
        acceptedParentIds: [],
        synonymIds: [],
        version: 0,
      }),
    ),
    http.get('/api/projects/9/usages/1/synonyms', () => HttpResponse.json([])),
    http.get('/api/projects/9/issues', () => HttpResponse.json([])),
    http.delete('/api/projects/9/usages/1', () => new HttpResponse(null, { status: 204 })),
  );
  renderPage();

  // Select the row -- the detail pane shows it.
  await userEvent.click(await screen.findByText('Abies alba'));
  await screen.findByLabelText('Scientific name');

  // Delete that same (selected) row via its action menu.
  const actionButtons = await screen.findAllByLabelText('Actions');
  await userEvent.click(actionButtons[0]);
  await userEvent.click(await screen.findByText('Delete'));
  const dialog = await screen.findByRole('dialog');
  await userEvent.click(within(dialog).getByRole('button', { name: 'Delete' }));

  // The selection is cleared -- the detail pane falls back to the placeholder instead of
  // continuing to render the now-deleted usage.
  await waitFor(() =>
    expect(screen.getByText('Select a name to see its details.')).toBeInTheDocument(),
  );
});

test('?usage= deep-link preselects that usage in the detail pane (no click)', async () => {
  server.use(
    http.get('/api/projects/9', () => HttpResponse.json(project)),
    http.get('/api/projects/9/usages', () =>
      HttpResponse.json({ items: [abiesAlba, abiesNigra], total: 2 }),
    ),
    http.get('/api/projects/9/usages/1', () => HttpResponse.json(abiesAlbaDetail)),
    http.get('/api/projects/9/usages/1/synonyms', () => HttpResponse.json([])),
    http.get('/api/projects/9/issues', () => HttpResponse.json([])),
  );
  renderWithProviders(
    <Routes>
      <Route path="/projects/:projectId/names" element={<NameSearchPage />} />
    </Routes>,
    { route: '/projects/9/names?usage=1' },
  );

  // The detail form appears without any interaction, seeded from the ?usage= param.
  expect(await screen.findByLabelText('Scientific name')).toHaveValue('Abies alba');
});

test('shows a lock indicator on a row with an active lock', async () => {
  server.use(
    http.get('/api/projects/9', () => HttpResponse.json(project)),
    http.get('/api/projects/9/usages', () =>
      HttpResponse.json({ items: [abiesAlba, abiesNigra], total: 2 }),
    ),
    http.get('/api/projects/9/locks', () =>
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
  renderPage();

  await screen.findByText('Abies alba');
  expect(await screen.findByLabelText('alice is editing')).toBeInTheDocument();
  expect(screen.getAllByLabelText(/is editing/)).toHaveLength(1);
});

test('the row action menu opens', async () => {
  server.use(
    http.get('/api/projects/9', () => HttpResponse.json(project)),
    http.get('/api/projects/9/usages', () =>
      HttpResponse.json({ items: [abiesAlba, abiesNigra], total: 2 }),
    ),
  );
  renderPage();

  await screen.findByText('Abies alba');

  const actionButtons = await screen.findAllByLabelText('Actions');
  await userEvent.click(actionButtons[0]);

  expect(await screen.findByText('Add child')).toBeInTheDocument();
  expect(screen.getByText('Add synonym')).toBeInTheDocument();
  expect(screen.getByText('Delete')).toBeInTheDocument();
});

test('bulk status change: a same-status selection posts the parent-preserving target', async () => {
  let posted: unknown = null;
  const abiesNigraAccepted = { ...abiesNigra, status: 'ACCEPTED' };
  server.use(
    http.get('/api/projects/9', () => HttpResponse.json(project)),
    http.get('/api/projects/9/usages', () =>
      HttpResponse.json({ items: [abiesAlba, abiesNigraAccepted], total: 2 }),
    ),
    http.post('/api/projects/9/usages/bulk-status', async ({ request }) => {
      posted = await request.json();
      return HttpResponse.json({ changed: 2 });
    }),
  );
  renderPage();
  await screen.findByText('Abies alba');

  // Select both rows (both ACCEPTED) via their row checkboxes ([0] is the header select-all).
  const checkboxes = screen.getAllByRole('checkbox');
  await userEvent.click(checkboxes[1]);
  await userEvent.click(checkboxes[2]);

  // Uniform status -> the button offers the single parent-preserving target (accepted -> unassessed).
  const btn = await screen.findByRole('button', { name: /mark 2 as unassessed/i });
  expect(btn).toBeEnabled();
  await userEvent.click(btn);
  await waitFor(() => expect(posted).toEqual({ ids: [1, 2], status: 'UNASSESSED' }));
});

test('bulk status change is greyed out when the selection mixes statuses', async () => {
  server.use(
    http.get('/api/projects/9', () => HttpResponse.json(project)),
    // abiesAlba is ACCEPTED, abiesNigra is SYNONYM -> a mixed selection
    http.get('/api/projects/9/usages', () =>
      HttpResponse.json({ items: [abiesAlba, abiesNigra], total: 2 }),
    ),
  );
  renderPage();
  await screen.findByText('Abies alba');

  const checkboxes = screen.getAllByRole('checkbox');
  await userEvent.click(checkboxes[1]);
  await userEvent.click(checkboxes[2]);

  // The Merge action is available (2 selected), but the status-change control is greyed out because
  // the selected rows don't share a single status.
  expect(await screen.findByRole('button', { name: /merge 2 selected/i })).toBeInTheDocument();
  expect(screen.getByRole('button', { name: /change status/i })).toBeDisabled();
});

test('select all matching: a status-filtered selection spanning pages posts the filter', async () => {
  let posted: unknown = null;
  const una1 = { ...abiesAlba, status: 'UNASSESSED' };
  const una2 = { ...abiesNigra, status: 'UNASSESSED' };
  server.use(
    http.get('/api/projects/9', () => HttpResponse.json(project)),
    http.get('/api/projects/9/usages', () => HttpResponse.json({ items: [una1, una2], total: 25 })),
    http.post('/api/projects/9/usages/bulk-status', async ({ request }) => {
      posted = await request.json();
      return HttpResponse.json({ changed: 25 });
    }),
  );
  renderPage();
  await screen.findByText('Abies alba');
  await userEvent.click(screen.getByPlaceholderText('Status'));
  await userEvent.click(await screen.findByRole('option', { name: 'Unassessed' }));

  // tick the whole page ([0] is the header select-all), then widen to every match
  await userEvent.click(screen.getAllByRole('checkbox')[0]);
  await userEvent.click(await screen.findByRole('button', { name: /select all 25 matching/i }));
  expect(await screen.findByText(/all 25 matching names are selected/i)).toBeInTheDocument();
  // merging needs concrete rows, so it's not offered for a filter selection
  expect(screen.queryByRole('button', { name: /merge/i })).not.toBeInTheDocument();

  await userEvent.click(screen.getByRole('button', { name: /mark 25 as accepted/i }));
  await waitFor(() =>
    expect(posted).toEqual({ filter: { status: 'UNASSESSED' }, status: 'ACCEPTED' }),
  );
});

test('select all matching needs a status filter to know the target status', async () => {
  server.use(
    http.get('/api/projects/9', () => HttpResponse.json(project)),
    http.get('/api/projects/9/usages', () =>
      HttpResponse.json({ items: [abiesAlba, { ...abiesNigra, status: 'ACCEPTED' }], total: 25 }),
    ),
  );
  renderPage();
  await screen.findByText('Abies alba');

  await userEvent.click(screen.getAllByRole('checkbox')[0]);
  await userEvent.click(await screen.findByRole('button', { name: /select all 25 matching/i }));
  expect(screen.getByRole('button', { name: /change status/i })).toBeDisabled();

  // clearing the selection leaves the filter mode
  await userEvent.click(screen.getByRole('button', { name: /clear selection/i }));
  expect(screen.queryByText(/all 25 matching names are selected/i)).not.toBeInTheDocument();
});

test('a click in a dialog opened from a row does not select the row', async () => {
  server.use(
    http.get('/api/projects/9', () => HttpResponse.json(project)),
    http.get('/api/projects/9/usages', () => HttpResponse.json({ items: [abiesAlba], total: 1 })),
    http.get('/api/projects/9/usages/1/counts', () => HttpResponse.json({ children: 0 })),
    // http.get('/api/projects/9/usages/1') is not mocked: selecting the row would ask for it
  );
  renderPage();
  await screen.findByText('Abies alba');
  await userEvent.click(screen.getByRole('button', { name: 'Actions' }));
  await userEvent.click(await screen.findByRole('menuitem', { name: 'Delete' }));
  const dialog = await screen.findByRole('dialog');
  await userEvent.click(within(dialog).getByText(/This can't be undone/));
  await userEvent.click(within(dialog).getByRole('radio', { name: 'This taxon and its synonyms' }));
  await userEvent.click(within(dialog).getByRole('button', { name: 'Cancel' }));
  expect(screen.getByText(/select a name/i)).toBeInTheDocument();
});
