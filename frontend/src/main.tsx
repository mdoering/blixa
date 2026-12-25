import React from 'react';
import ReactDOM from 'react-dom/client';
import { MutationCache, QueryCache, QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { createBrowserRouter, RouterProvider } from 'react-router-dom';
import '@mantine/core/styles.css';
import '@mantine/notifications/styles.css';
import 'mantine-react-table/styles.css';
import { MantineProvider } from '@mantine/core';
import { ModalsProvider } from '@mantine/modals';
import { Notifications } from '@mantine/notifications';
import App from './App';
import { ApiError } from './api/client';
import { onUnauthenticated } from './auth/sessionExpired';
import { AppError } from './components/PageBoundary';
import { theme } from './theme';

function markUnauthenticatedOn401(error: unknown) {
  if (error instanceof ApiError && error.status === 401) {
    onUnauthenticated(queryClient);
  }
}

const queryClient = new QueryClient({
  queryCache: new QueryCache({
    onError: (error, query) => {
      // Don't act on the ['me'] query's own 401 (RequireAuth handles that) — avoids a refetch loop.
      if (query.queryKey[0] !== 'me') markUnauthenticatedOn401(error);
    },
  }),
  mutationCache: new MutationCache({ onError: markUnauthenticatedOn401 }),
  defaultOptions: { queries: { retry: false, refetchOnWindowFocus: false } },
});

// A data router, which useBlocker needs (see tree/UnsavedEditsGuard). App declares the actual routes.
const router = createBrowserRouter([{ path: '*', element: <App />, errorElement: <AppError /> }]);

ReactDOM.createRoot(document.getElementById('root')!).render(
  <React.StrictMode>
    <MantineProvider theme={theme} defaultColorScheme="light">
      <ModalsProvider>
        <Notifications />
        <QueryClientProvider client={queryClient}>
          <RouterProvider router={router} />
        </QueryClientProvider>
      </ModalsProvider>
    </MantineProvider>
  </React.StrictMode>,
);
