import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { expect, test, vi } from 'vitest';
import { renderWithProviders } from '../test/utils';
import { server, http, HttpResponse } from '../test/server';
import NameActionMenu from './NameActionMenu';

const usage = { id: 10, scientificName: 'Panthera leo', status: 'ACCEPTED' };
const synonymUsage = { id: 11, scientificName: 'Felis leo', status: 'SYNONYM' };

test('a non-editor sees no action menu at all', () => {
  renderWithProviders(
    <NameActionMenu pid={3} usage={usage} canEdit={false} onSelect={() => {}} />,
  );
  expect(screen.queryByLabelText('Actions')).not.toBeInTheDocument();
});

test('an editor sees add-child/add-synonym/a single change-status entry/delete actions', async () => {
  renderWithProviders(<NameActionMenu pid={3} usage={usage} canEdit onSelect={() => {}} />);

  await userEvent.click(screen.getByLabelText('Actions'));

  expect(await screen.findByText('Add child')).toBeInTheDocument();
  expect(screen.getByText('Add synonym')).toBeInTheDocument();
  expect(screen.getByText(/^Move/)).toBeInTheDocument();
  // "Change status" is a single collapsed entry -- the 4 status options are not flat top-level
  // items until the submenu is opened (see the next test).
  expect(screen.getByText('Change status')).toBeInTheDocument();
  expect(screen.queryByText('Accepted')).not.toBeInTheDocument();
  expect(screen.queryByText('Synonym')).not.toBeInTheDocument();
  expect(screen.queryByText('Misapplied')).not.toBeInTheDocument();
  expect(screen.queryByText('Unassessed')).not.toBeInTheDocument();
  expect(screen.getByText('Delete')).toBeInTheDocument();
});

test('the change-status submenu greys out the usage\'s current status', async () => {
  renderWithProviders(<NameActionMenu pid={3} usage={usage} canEdit onSelect={() => {}} />);

  await userEvent.click(screen.getByLabelText('Actions'));
  await userEvent.click(await screen.findByText('Change status'));

  // `usage` is ACCEPTED -- that option is disabled (can't "change" to the status it already has)
  // while the others remain clickable.
  expect(await screen.findByText('Accepted')).toBeInTheDocument();
  expect(screen.getByText('Accepted').closest('button')).toBeDisabled();
  expect(screen.getByText('Synonym').closest('button')).toBeEnabled();
  expect(screen.getByText('Misapplied').closest('button')).toBeEnabled();
  expect(screen.getByText('Unassessed').closest('button')).toBeEnabled();
});

test('unassessed <-> synonym/misapplied are disabled with a hint (only Demote/Promote cross over)', async () => {
  const { unmount } = renderWithProviders(
    <NameActionMenu pid={3} usage={{ ...usage, status: 'UNASSESSED' }} canEdit onSelect={() => {}} />,
  );
  await userEvent.click(screen.getByLabelText('Actions'));
  await userEvent.click(await screen.findByText('Change status'));
  expect((await screen.findByText('Synonym')).closest('button')).toBeDisabled();
  expect(screen.getByText('Misapplied').closest('button')).toBeDisabled();
  expect(screen.getByText('Accepted').closest('button')).toBeEnabled();
  expect(screen.getAllByText('Accept it first, then demote it')).toHaveLength(2);
  unmount();

  renderWithProviders(
    <NameActionMenu pid={3} usage={{ ...usage, status: 'SYNONYM' }} canEdit onSelect={() => {}} />,
  );
  await userEvent.click(screen.getByLabelText('Actions'));
  await userEvent.click(await screen.findByText('Change status'));
  expect((await screen.findByText('Unassessed')).closest('button')).toBeDisabled();
  expect(screen.getByText('Promote it first')).toBeInTheDocument();
  expect(screen.getByText('Misapplied').closest('button')).toBeEnabled();
  expect(screen.getByText('Accepted').closest('button')).toBeEnabled();
});

test('changing the status keeps every other field, identifiers and gender agreement included', async () => {
  let sent: Record<string, unknown> | undefined;
  server.use(
    http.get('/api/projects/3/usages/10', () =>
      HttpResponse.json({
        id: 10,
        version: 4,
        status: 'ACCEPTED',
        scientificName: 'Panthera leo',
        rank: 'species',
        alternativeId: ['col:4CGXP', 'gbif:5219404'],
        genderAgreement: true,
      }),
    ),
    http.put('/api/projects/3/usages/10', async ({ request }) => {
      sent = (await request.json()) as Record<string, unknown>;
      return HttpResponse.json({ id: 10, version: 5 });
    }),
  );
  renderWithProviders(<NameActionMenu pid={3} usage={usage} canEdit onSelect={() => {}} />);

  await userEvent.click(screen.getByLabelText('Actions'));
  await userEvent.click(await screen.findByText('Change status'));
  await userEvent.click(await screen.findByText('Unassessed'));

  await waitFor(() => expect(sent).toBeDefined());
  expect(sent).toMatchObject({
    status: 'UNASSESSED',
    version: 4,
    alternativeId: ['col:4CGXP', 'gbif:5219404'],
    genderAgreement: true,
  });
});

test('add-child/add-synonym are hidden for a non-accepted usage (backend 400s both)', async () => {
  renderWithProviders(
    <NameActionMenu pid={3} usage={synonymUsage} canEdit onSelect={() => {}} />,
  );

  await userEvent.click(screen.getByLabelText('Actions'));

  await screen.findByText('Change status'); // menu is open
  expect(screen.queryByText('Add child')).not.toBeInTheDocument();
  expect(screen.queryByText('Add synonym')).not.toBeInTheDocument();
  expect(screen.queryByText(/^Move/)).not.toBeInTheDocument();
  expect(screen.getByText('Delete')).toBeInTheDocument();
});

test('"Add child" opens the create modal in child mode, anchored on this usage', async () => {
  renderWithProviders(<NameActionMenu pid={3} usage={usage} canEdit onSelect={() => {}} />);

  await userEvent.click(screen.getByLabelText('Actions'));
  await userEvent.click(await screen.findByText('Add child'));

  // The create modal is open (its fields are present) and shows this usage as the anchor.
  expect(await screen.findByLabelText('Scientific name')).toBeInTheDocument();
  expect(screen.getByText('Panthera leo')).toBeInTheDocument();
});

test('"Delete" asks for confirmation before calling DELETE', async () => {
  let deleteCalled = false;
  server.use(
    http.delete('/api/projects/3/usages/10', () => {
      deleteCalled = true;
      return new HttpResponse(null, { status: 204 });
    }),
  );
  const onSelect = vi.fn();
  renderWithProviders(<NameActionMenu pid={3} usage={usage} canEdit onSelect={onSelect} />);

  await userEvent.click(screen.getByLabelText('Actions'));
  await userEvent.click(await screen.findByText('Delete'));

  const dialog = await screen.findByRole('dialog');
  expect(deleteCalled).toBe(false); // not yet -- still awaiting confirmation
  await userEvent.click(within(dialog).getByRole('button', { name: 'Delete' }));

  await waitFor(() => expect(deleteCalled).toBe(true));
  expect(onSelect).not.toHaveBeenCalled();
});

test('"Synonym" on an accepted usage opens the guided Demote modal', async () => {
  server.use(
    http.get('/api/projects/3/usages/10', () =>
      HttpResponse.json({ id: 10, version: 1, status: 'ACCEPTED', scientificName: 'Panthera leo', synonymIds: [] }),
    ),
    http.get('/api/projects/3/tree/children/10', () => HttpResponse.json([])),
    http.get('/api/projects/3/tree/roots', () => HttpResponse.json([])),
  );
  renderWithProviders(<NameActionMenu pid={3} usage={usage} canEdit onSelect={() => {}} />);

  await userEvent.click(screen.getByLabelText('Actions'));
  await userEvent.click(await screen.findByText('Change status'));
  await userEvent.click(await screen.findByText('Synonym'));

  // The Demote modal's title ("Demote <name> to a synonym") is unique to the opened modal.
  expect(await screen.findByText(/to a synonym/)).toBeInTheDocument();
});

test('a confirmed delete calls onAfterDelete with the deleted usage id', async () => {
  server.use(
    http.delete('/api/projects/3/usages/10', () => new HttpResponse(null, { status: 204 })),
  );
  const onAfterDelete = vi.fn();
  renderWithProviders(
    <NameActionMenu pid={3} usage={usage} canEdit onSelect={() => {}} onAfterDelete={onAfterDelete} />,
  );

  await userEvent.click(screen.getByLabelText('Actions'));
  await userEvent.click(await screen.findByText('Delete'));

  const dialog = await screen.findByRole('dialog');
  await userEvent.click(within(dialog).getByRole('button', { name: 'Delete' }));

  await waitFor(() => expect(onAfterDelete).toHaveBeenCalledWith(10));
});

test('"Accept subtree…" accepts the unassessed names below after confirmation', async () => {
  let posted: unknown = null;
  server.use(
    http.post('/api/projects/3/usages/bulk-status', async ({ request }) => {
      posted = await request.json();
      return HttpResponse.json({ changed: 4 });
    }),
  );
  renderWithProviders(
    <NameActionMenu pid={3} usage={{ ...usage, status: 'UNASSESSED' }} canEdit onSelect={() => {}} />,
  );

  await userEvent.click(screen.getByLabelText('Actions'));
  await userEvent.click(await screen.findByText('Accept subtree…'));

  const dialog = await screen.findByRole('dialog');
  expect(dialog).toHaveTextContent('Panthera leo');
  expect(posted).toBeNull(); // not yet -- still awaiting confirmation
  await userEvent.click(within(dialog).getByRole('button', { name: 'Accept' }));

  await waitFor(() => expect(posted).toEqual({ subtreeOf: 10, status: 'ACCEPTED' }));
  expect(await screen.findByText('4 names accepted')).toBeInTheDocument();
});

test('"Accept subtree…" is offered on taxa only, not on synonyms', async () => {
  renderWithProviders(<NameActionMenu pid={3} usage={synonymUsage} canEdit onSelect={() => {}} />);
  await userEvent.click(screen.getByLabelText('Actions'));
  await screen.findByText('Delete');
  expect(screen.queryByText('Accept subtree…')).not.toBeInTheDocument();
});
