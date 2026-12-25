import { screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { Link, useLocation } from 'react-router-dom';
import { expect, test, vi } from 'vitest';
import { renderWithProviders } from '../test/utils';
import UnsavedEditsGuard from './UnsavedEditsGuard';
import { useSelectedUsage } from './useSelectedUsage';

function Page({ unsaved, onDiscard = () => {} }: { unsaved: boolean; onDiscard?: () => void }) {
  const { pathname, search } = useLocation();
  const [, select] = useSelectedUsage();
  return (
    <>
      <UnsavedEditsGuard unsaved={unsaved} name="Aus bus" onDiscard={onDiscard} />
      <output>{pathname + search}</output>
      <button onClick={() => select(11)}>other name</button>
      <button onClick={() => select(null)}>deleted</button>
      <Link to="/projects/4/names?usage=10">same name, other page</Link>
    </>
  );
}

const route = '/projects/4/tree?usage=10';
const location = () => screen.getByRole('status', { hidden: true }).textContent;

test('selecting another name asks first; Keep editing stays, Discard changes leaves', async () => {
  const onDiscard = vi.fn();
  renderWithProviders(<Page unsaved onDiscard={onDiscard} />, { route });

  await userEvent.click(screen.getByRole('button', { name: 'other name' }));
  await userEvent.click(await screen.findByRole('button', { name: 'Keep editing' }));
  await waitFor(() => expect(screen.queryByText('Unsaved changes')).not.toBeInTheDocument());
  expect(location()).toBe(route);
  expect(onDiscard).not.toHaveBeenCalled();

  await userEvent.click(screen.getByRole('button', { name: 'other name' }));
  await userEvent.click(await screen.findByRole('button', { name: 'Discard changes' }));
  await waitFor(() => expect(location()).toBe('/projects/4/tree?usage=11'));
  expect(onDiscard).toHaveBeenCalledTimes(1);
});

test('opening another page asks too, even for the same name', async () => {
  renderWithProviders(<Page unsaved />, { route });
  await userEvent.click(screen.getByRole('link'));
  expect(await screen.findByText('Unsaved changes')).toBeInTheDocument();
  expect(location()).toBe(route);
});

test('does not ask after the name was deleted, or when nothing is unsaved', async () => {
  const { unmount } = renderWithProviders(<Page unsaved />, { route });
  await userEvent.click(screen.getByRole('button', { name: 'deleted' }));
  await waitFor(() => expect(location()).toBe('/projects/4/tree'));
  unmount();

  renderWithProviders(<Page unsaved={false} />, { route });
  await userEvent.click(screen.getByRole('button', { name: 'other name' }));
  await waitFor(() => expect(location()).toBe('/projects/4/tree?usage=11'));
});

test('closing the browser tab is only held up by unsaved edits', () => {
  const { rerender } = renderWithProviders(<Page unsaved />, { route });
  const leave = () => {
    const e = new Event('beforeunload', { cancelable: true });
    window.dispatchEvent(e);
    return !e.defaultPrevented;
  };
  expect(leave()).toBe(false);
  rerender(<Page unsaved={false} />);
  expect(leave()).toBe(true);
});
