import { createContext, ReactElement, ReactNode, useContext } from 'react';
import { render } from '@testing-library/react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { createMemoryRouter, RouterProvider } from 'react-router-dom';
import { MantineProvider } from '@mantine/core';
import { ModalsProvider } from '@mantine/modals';
import { Notifications } from '@mantine/notifications';
import { theme } from '../theme';

// A data router takes its routes up front, so the rendered element reaches its one catch-all route
// through a context, which also lets a test rerender with other props.
const Routed = createContext<ReactNode>(null);
function RoutedElement() {
  return <>{useContext(Routed)}</>;
}

export function renderWithProviders(
  ui: ReactElement,
  opts: { route?: string; queryClient?: QueryClient } = {},
) {
  const queryClient =
    opts.queryClient ??
    new QueryClient({
      defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
    });
  // Same router type as main.tsx: useBlocker doesn't work in a plain MemoryRouter.
  const router = createMemoryRouter([{ path: '*', element: <RoutedElement /> }], {
    initialEntries: [opts.route ?? '/'],
  });
  const wrapper = ({ children }: { children: ReactNode }) => (
    <MantineProvider theme={theme}>
      <ModalsProvider>
        <Notifications />
        <QueryClientProvider client={queryClient}>
          <Routed.Provider value={children}>
            <RouterProvider router={router} />
          </Routed.Provider>
        </QueryClientProvider>
      </ModalsProvider>
    </MantineProvider>
  );
  return render(ui, { wrapper });
}

// Alias for newer tests that import `render` directly (mirrors RTL's own naming) rather than the
// more explicit `renderWithProviders` used throughout the existing suite -- both point at the
// same implementation so existing tests are unaffected.
export { renderWithProviders as render };

// Re-exported so newer tests can pull `screen`/`waitFor` from this one module alongside `render`
// instead of a separate `@testing-library/react` import -- existing tests importing them directly
// from `@testing-library/react` are unaffected.
export { screen, waitFor } from '@testing-library/react';
