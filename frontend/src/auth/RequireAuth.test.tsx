import { beforeEach, expect, test } from 'vitest';
import { act } from '@testing-library/react';
import { QueryClient } from '@tanstack/react-query';
import userEvent from '@testing-library/user-event';
import { Route, Routes, useSearchParams } from 'react-router-dom';
import { render, screen, waitFor } from '../test/utils';
import { server, http, HttpResponse } from '../test/server';
import RequireAuth from './RequireAuth';
import { onUnauthenticated, setSessionExpired } from './sessionExpired';

const me = (state: string) =>
  http.get('/api/me', () =>
    HttpResponse.json({ id: 1, username: 'u', email: '', orcid: '', displayName: 'U', admin: false, state }),
  );

function Form() {
  const [params] = useSearchParams();
  return (
    <>
      <div>usage {params.get('usage')}</div>
      <input aria-label="Remarks" />
    </>
  );
}

beforeEach(() => {
  localStorage.clear();
  sessionStorage.clear();
  setSessionExpired(false);
});

function renderAt(route: string, queryClient?: QueryClient) {
  return render(
    <Routes>
      <Route element={<RequireAuth />}>
        <Route path="/projects" element={<div>PROJECTS</div>} />
        <Route path="/form" element={<Form />} />
      </Route>
      <Route path="/invite/:token" element={<div>INVITE PAGE</div>} />
      <Route path="/signin" element={<div>SIGN IN</div>} />
    </Routes>,
    { route, queryClient },
  );
}

test('a stored invitation resumes before the PENDING approval gate', async () => {
  localStorage.setItem('blixa.pendingInvite', 'tok1');
  server.use(me('PENDING'));
  renderAt('/projects');
  expect(await screen.findByText('INVITE PAGE')).toBeInTheDocument();
});

test('a stored invitation also resumes for an ACTIVE user', async () => {
  localStorage.setItem('blixa.pendingInvite', 'tok1');
  server.use(me('ACTIVE'));
  renderAt('/projects');
  expect(await screen.findByText('INVITE PAGE')).toBeInTheDocument();
});

test('without a stored invitation the protected route renders', async () => {
  server.use(me('ACTIVE'));
  renderAt('/projects');
  expect(await screen.findByText('PROJECTS')).toBeInTheDocument();
});

const noOrcid = http.get('/api/config', () => HttpResponse.json({ orcidEnabled: false }));

test('a signed-out visitor is sent to sign in', async () => {
  server.use(noOrcid, http.get('/api/me', () => new HttpResponse(null, { status: 401 })));
  renderAt('/projects');
  expect(await screen.findByText('SIGN IN')).toBeInTheDocument();
});

test('an unreachable server is not a sign-out: offer to try again', async () => {
  let up = false;
  server.use(
    noOrcid,
    http.get('/api/me', () =>
      up ? HttpResponse.json({ id: 1, username: 'u', state: 'ACTIVE' }) : new HttpResponse(null, { status: 502 }),
    ),
  );
  renderAt('/projects');
  expect(await screen.findByText('Could not load your account')).toBeInTheDocument();
  expect(screen.queryByText('SIGN IN')).not.toBeInTheDocument();

  up = true;
  await userEvent.click(screen.getByRole('button', { name: 'Try again' }));
  expect(await screen.findByText('PROJECTS')).toBeInTheDocument();
});

test('a failed refresh keeps the page, a session that ended does not', async () => {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  server.use(noOrcid, me('ACTIVE'));
  renderAt('/projects', queryClient);
  await screen.findByText('PROJECTS');

  server.use(http.get('/api/me', () => HttpResponse.error()));
  await queryClient.invalidateQueries({ queryKey: ['me'] });
  await waitFor(() => expect(queryClient.getQueryState(['me'])?.status).toBe('error'));
  expect(screen.getByText('PROJECTS')).toBeInTheDocument();

  server.use(http.get('/api/me', () => new HttpResponse(null, { status: 401 })));
  await queryClient.invalidateQueries({ queryKey: ['me'] });
  expect(await screen.findByText('Your session has ended')).toBeInTheDocument();
  expect(screen.getByText('PROJECTS')).toBeInTheDocument();
});

test('a session that ends keeps the page and what was typed until they are signed in again', async () => {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  server.use(noOrcid, me('ACTIVE'));
  renderAt('/form', queryClient);
  await userEvent.type(await screen.findByLabelText('Remarks'), 'half a sentence');

  server.use(http.get('/api/me', () => new HttpResponse(null, { status: 401 })));
  act(() => onUnauthenticated(queryClient)); // what main.tsx does for a 401 on any other request
  const signIn = await screen.findByRole('link', { name: 'Sign in' });
  expect(signIn).toHaveAttribute('target', '_blank');
  window.dispatchEvent(new Event('focus'));
  await userEvent.click(screen.getByRole('button', { name: 'I have signed in' }));
  expect(await screen.findByText('You are not signed in yet.')).toBeInTheDocument();

  server.use(me('ACTIVE'));
  window.dispatchEvent(new Event('focus'));
  await waitFor(() => expect(screen.queryByText('Your session has ended')).not.toBeInTheDocument());
  expect(screen.getByLabelText('Remarks')).toHaveValue('half a sentence');
});

test('signing in leads back to the page the visitor wanted', async () => {
  server.use(noOrcid, http.get('/api/me', () => new HttpResponse(null, { status: 401 })));
  const { unmount } = renderAt('/form?usage=7');
  await screen.findByText('SIGN IN');
  unmount();

  server.use(me('ACTIVE'));
  renderAt('/projects'); // where the backend sends everyone after signing in
  expect(await screen.findByText('usage 7')).toBeInTheDocument();
  expect(sessionStorage.getItem('blixa.returnTo')).toBeNull();
});

test('after signing out on purpose, the next sign-in starts afresh', async () => {
  localStorage.setItem('blixa:signedOut', '1');
  server.use(noOrcid, http.get('/api/me', () => new HttpResponse(null, { status: 401 })));
  renderAt('/form?usage=7');
  await screen.findByText('SIGN IN');
  expect(sessionStorage.getItem('blixa.returnTo')).toBeNull();
});

test('a 401 when nobody was signed in on this page leads to sign-in', async () => {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  server.use(noOrcid, me('ACTIVE'));
  renderAt('/projects', queryClient);
  await screen.findByText('PROJECTS');
  queryClient.setQueryData(['me'], null);
  expect(await screen.findByText('SIGN IN')).toBeInTheDocument();
});
