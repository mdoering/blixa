import { Alert, Button, Center, Loader, Text } from '@mantine/core';
import { Component, Suspense, type ReactNode } from 'react';
import { useLocation, useRouteError } from 'react-router-dom';

// How the browsers say that a script of this page is gone from the server, which has a newer version.
const SCRIPT_MISSING = /dynamically imported module|module script failed|unable to preload css/i;

export function PageError({ error }: { error: unknown }) {
  const message = error instanceof Error ? error.message : String(error);
  const outdated = SCRIPT_MISSING.test(message);
  return (
    <Alert color={outdated ? 'blue' : 'red'} title={outdated ? 'Blixa was updated' : 'Something went wrong'}>
      <Text size="sm">
        {outdated
          ? 'Reload the page to go on with the new version.'
          : 'This page could not be shown. Reload it, or go to another one.'}
      </Text>
      {!outdated && (
        <Text size="xs" c="dimmed" mt={4}>
          {message}
        </Text>
      )}
      <Button mt="sm" size="xs" variant="default" onClick={() => window.location.reload()}>
        Reload
      </Button>
    </Alert>
  );
}

// For errors outside any PageBoundary.
export function AppError() {
  const error = useRouteError();
  return (
    <Center p="xl">
      <PageError error={error} />
    </Center>
  );
}

interface BoundaryProps {
  // The error is forgotten once this changes.
  resetKey: string;
  children: ReactNode;
}

class ErrorBoundary extends Component<BoundaryProps, { error: unknown }> {
  state = { error: null };

  static getDerivedStateFromError(error: unknown) {
    return { error };
  }

  componentDidUpdate(previous: BoundaryProps) {
    if (this.state.error && previous.resetKey !== this.props.resetKey) this.setState({ error: null });
  }

  render() {
    return this.state.error ? <PageError error={this.state.error} /> : this.props.children;
  }
}

// Around the content of a layout: shows a loader while the script of a page is loading, and an error in
// a page instead of a blank window. The navigation around it stays.
export default function PageBoundary({ children }: { children: ReactNode }) {
  const { pathname } = useLocation();
  return (
    <ErrorBoundary resetKey={pathname}>
      <Suspense
        fallback={
          <Center m={48}>
            <Loader />
          </Center>
        }
      >
        {children}
      </Suspense>
    </ErrorBoundary>
  );
}
