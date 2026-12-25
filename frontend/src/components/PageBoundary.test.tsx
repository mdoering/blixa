import { afterEach, beforeEach, expect, test, vi } from 'vitest';
import userEvent from '@testing-library/user-event';
import { Link, Route, Routes } from 'react-router-dom';
import { render, screen } from '../test/utils';
import PageBoundary from './PageBoundary';

let message = '';
function Broken(): never {
  throw new Error(message);
}

function renderPages() {
  render(
    <>
      <Link to="/ok">Other page</Link>
      <PageBoundary>
        <Routes>
          <Route path="/broken" element={<Broken />} />
          <Route path="/ok" element={<div>FINE</div>} />
        </Routes>
      </PageBoundary>
    </>,
    { route: '/broken' },
  );
}

beforeEach(() => vi.spyOn(console, 'error').mockImplementation(() => {}));
afterEach(() => vi.restoreAllMocks());

test('an error in a page leaves the navigation, and the next page works', async () => {
  message = 'x is undefined';
  renderPages();
  expect(screen.getByText('Something went wrong')).toBeInTheDocument();
  expect(screen.getByText('x is undefined')).toBeInTheDocument();

  await userEvent.click(screen.getByText('Other page'));
  expect(screen.getByText('FINE')).toBeInTheDocument();
  expect(screen.queryByText('Something went wrong')).not.toBeInTheDocument();
});

test('a script gone after an update asks to reload', () => {
  message = 'Failed to fetch dynamically imported module: https://blixa/assets/TreePage-1.js';
  renderPages();
  expect(screen.getByText('Blixa was updated')).toBeInTheDocument();
  expect(screen.getByRole('button', { name: 'Reload' })).toBeInTheDocument();
});
