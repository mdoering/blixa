import { useEffect } from 'react';
import { Navigate, Outlet, useLocation } from 'react-router-dom';
import { Center, Container, Loader } from '@mantine/core';
import { ApiError } from '../api/client';
import LoadError from '../components/LoadError';
import { useMe } from './useMe';
import PendingApprovalPage from './PendingApprovalPage';
import SignInRedirect from './SignInRedirect';
import SessionExpiredDialog from './SessionExpiredDialog';
import { clearReturnTo, readReturnTo, saveReturnTo } from './returnTo';
import { setSessionExpired, useSessionExpired } from './sessionExpired';
import { clearSignedOut, isSignedOut } from './signedOut';
import { readPendingInvite } from '../invite/pendingInvite';

export default function RequireAuth() {
  const { data, error, isLoading, isFetching, refetch } = useMe();
  const { pathname, search, hash } = useLocation();
  const here = pathname + search + hash;
  // Only an answer of the server means "not signed in": a 401 here, or on another request, after
  // which main.tsx sets the user to null. If the server can't be reached, stay on the page.
  const unauthenticated = error instanceof ApiError && error.status === 401;
  const signIn = !isLoading && (data === null || (!data && unauthenticated));
  const expired = useSessionExpired();
  useEffect(() => {
    if (data && unauthenticated) setSessionExpired(true);
  }, [data, unauthenticated]);
  useEffect(() => {
    if (data) {
      // Signed in again: later sign-ins no longer need to force ORCID re-authentication.
      clearSignedOut();
      if (data.state === 'ACTIVE') clearReturnTo();
    } else if (signIn && !isSignedOut()) {
      saveReturnTo(here);
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [data, signIn]);
  if (isLoading)
    return (
      <Center style={{ margin: 48 }}>
        <Loader />
      </Center>
    );
  if (signIn) return <SignInRedirect />;
  if (!data) {
    return (
      <Container size="sm" py="xl">
        <LoadError title="Could not load your account" onRetry={refetch} retrying={isFetching} />
      </Container>
    );
  }
  // Back from the ORCID round-trip with an invitation in hand (InviteAcceptPage stored its token
  // before sending the visitor to sign in; a fresh login always lands on /projects): resume it
  // before any other gate, so a brand-new PENDING account can accept instead of waiting for approval.
  // InviteAcceptPage clears the token once a signed-in user sees it, so this can't loop.
  const pendingInvite = readPendingInvite();
  if (pendingInvite) return <Navigate to={`/invite/${encodeURIComponent(pendingInvite)}`} replace />;
  // Authenticated but not yet ACTIVE (a pending ORCID self-signup or a disabled account): the API
  // 403s every protected route, so show the gate instead of the app chrome.
  if (data.state && data.state !== 'ACTIVE') return <PendingApprovalPage state={data.state} />;
  // Back from signing in: on to the page they were after. The effect above clears it.
  const returnTo = readReturnTo();
  if (returnTo && returnTo !== here) return <Navigate to={returnTo} replace />;
  return (
    <>
      <Outlet />
      {expired && <SessionExpiredDialog user={data} />}
    </>
  );
}
