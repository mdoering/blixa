import { QueryClient } from '@tanstack/react-query';
import { screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { expect, test } from 'vitest';
import { Route, Routes } from 'react-router-dom';
import { renderWithProviders } from '../test/utils';
import { server, http, HttpResponse } from '../test/server';
import ProjectLayout from './ProjectLayout';

function renderAt(route: string, queryClient?: QueryClient) {
  return renderWithProviders(
    <Routes>
      <Route path="/projects/:projectId" element={<ProjectLayout />}>
        <Route index element={<div>SECTION CONTENT</div>} />
      </Route>
    </Routes>,
    { route, queryClient },
  );
}

test('renders the child section once the project loads', async () => {
  server.use(
    http.get('/api/projects/3', () =>
      HttpResponse.json({ id: 3, title: 'Felidae', role: 'owner' }),
    ),
  );
  renderAt('/projects/3');
  expect(await screen.findByText('SECTION CONTENT')).toBeInTheDocument();
  // No tab strip any more — navigation lives in the sidebar.
  expect(screen.queryByRole('tab')).not.toBeInTheDocument();
});

test('shows a not-found alert when the project 404s', async () => {
  server.use(http.get('/api/projects/999', () => new HttpResponse(null, { status: 404 })));
  renderAt('/projects/999');
  expect(await screen.findByText('Project not found')).toBeInTheDocument();
});

test('a failed first load is not reported as "not found" and can be retried', async () => {
  let up = false;
  server.use(
    http.get('/api/projects/3', () =>
      up ? HttpResponse.json({ id: 3, title: 'Felidae', role: 'owner' }) : HttpResponse.error(),
    ),
  );
  renderAt('/projects/3');
  expect(await screen.findByText('Could not load the project')).toBeInTheDocument();
  expect(screen.queryByText('Project not found')).not.toBeInTheDocument();

  up = true;
  await userEvent.click(screen.getByRole('button', { name: 'Try again' }));
  expect(await screen.findByText('SECTION CONTENT')).toBeInTheDocument();
});

test('a failed background refresh keeps the page; a 404 then still ends it', async () => {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  let answer = () => HttpResponse.json({ id: 3, title: 'Felidae', role: 'owner' }) as Response;
  server.use(http.get('/api/projects/3', () => answer()));
  renderAt('/projects/3', queryClient);
  await screen.findByText('SECTION CONTENT');

  const refresh = () => queryClient.invalidateQueries({ queryKey: ['project', 3] });
  for (const failure of [() => HttpResponse.error(), () => new HttpResponse(null, { status: 502 })]) {
    answer = failure;
    await refresh();
    await waitFor(() => expect(queryClient.getQueryState(['project', 3])?.status).toBe('error'));
    expect(screen.getByText('SECTION CONTENT')).toBeInTheDocument();
  }

  answer = () => new HttpResponse(null, { status: 404 });
  await refresh();
  expect(await screen.findByText('Project not found')).toBeInTheDocument();
});
