import { screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { expect, test, vi } from 'vitest';
import { renderWithProviders } from '../test/utils';
import { server, http, HttpResponse } from '../test/server';
import DemoteModal from './DemoteModal';

const bus = {
  id: 6,
  scientificName: 'Bus',
  authorship: null,
  rank: 'genus',
  status: 'ACCEPTED',
  ordinal: 1,
  childCount: 0,
};

function mockNode(opts: { synonymIds?: number[]; children?: number; node?: object; counts?: object } = {}) {
  server.use(
    http.get('/api/projects/7/usages/9', () =>
      HttpResponse.json({ id: 9, version: 2, status: 'ACCEPTED', scientificName: 'Aus', synonymIds: opts.synonymIds ?? [], ...opts.node }),
    ),
    http.get('/api/projects/7/usages/9/counts', () =>
      HttpResponse.json({ children: opts.children ?? 0, ...opts.counts }),
    ),
    http.get('/api/projects/7/tree/roots', () => HttpResponse.json([bus])),
  );
}

test('picks a target and POSTs the demote with conditional children/synonyms choices', async () => {
  let body: unknown = null;
  mockNode({ synonymIds: [11], children: 70 });
  server.use(
    http.post('/api/projects/7/usages/9/demote', async ({ request }) => {
      body = await request.json();
      return HttpResponse.json({ id: 9 });
    }),
  );
  const onClose = vi.fn();
  renderWithProviders(
    <DemoteModal pid={7} usage={{ id: 9, scientificName: 'Aus' }} initialStatus="SYNONYM" opened onClose={onClose} />,
  );

  // The conditional radio groups appear because the node has children + a synonym.
  expect(await screen.findByText(/Its 70 children/)).toBeInTheDocument();
  expect(screen.getByText('Its former parent')).toBeInTheDocument(); // children radio option
  expect(screen.getByText('Set unassessed')).toBeInTheDocument(); // synonyms radio option

  // Demote is disabled until a target is picked.
  expect(screen.getByRole('button', { name: 'Demote' })).toBeDisabled();
  await userEvent.click(await screen.findByText('Bus'));
  const btn = screen.getByRole('button', { name: 'Demote' });
  await waitFor(() => expect(btn).toBeEnabled());
  await userEvent.click(btn);

  await waitFor(() => expect(onClose).toHaveBeenCalled());
  expect(body).toEqual({
    acceptedId: 6,
    status: 'SYNONYM',
    childrenTo: 'new-accepted',
    synonymsTo: 'new-accepted',
    version: 2,
  });
});

test('omits childrenTo/synonymsTo when the node has neither', async () => {
  let body: unknown = null;
  mockNode();
  server.use(
    http.post('/api/projects/7/usages/9/demote', async ({ request }) => {
      body = await request.json();
      return HttpResponse.json({ id: 9 });
    }),
  );
  renderWithProviders(
    <DemoteModal pid={7} usage={{ id: 9, scientificName: 'Aus' }} initialStatus="MISAPPLIED" opened onClose={() => {}} />,
  );
  await userEvent.click(await screen.findByText('Bus'));
  await userEvent.click(screen.getByRole('button', { name: 'Demote' }));
  await waitFor(() => expect(body).toEqual({ acceptedId: 6, status: 'MISAPPLIED', version: 2 }));
});

test('warns which data the name loses as a synonym', async () => {
  mockNode({ counts: { vernaculars: 1, distributions: 3, typeMaterial: 2 }, node: { extinct: false } });
  renderWithProviders(
    <DemoteModal pid={7} usage={{ id: 9, scientificName: 'Aus' }} initialStatus="SYNONYM" opened onClose={() => {}} />,
  );
  // types stay with a synonym, so they aren't listed
  expect(await screen.findByText(/A synonym can't have/)).toHaveTextContent(
    "A synonym can't have 1 vernacular name, 3 distributions, extinct, environment or temporal range.",
  );
});

test('does not warn when there is nothing to lose', async () => {
  mockNode({ counts: { typeMaterial: 2 } });
  renderWithProviders(
    <DemoteModal pid={7} usage={{ id: 9, scientificName: 'Aus' }} initialStatus="SYNONYM" opened onClose={() => {}} />,
  );
  await userEvent.click(await screen.findByText('Bus'));
  await waitFor(() => expect(screen.getByRole('button', { name: 'Demote' })).toBeEnabled());
  expect(screen.queryByText('Some data will be deleted')).not.toBeInTheDocument();
});
