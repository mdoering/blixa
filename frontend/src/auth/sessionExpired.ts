import { useSyncExternalStore } from 'react';
import type { QueryClient } from '@tanstack/react-query';

// Set when the server no longer knows a user who was signed in on this page, so that the page can stay
// open with whatever was typed into it (see SessionExpiredDialog).
let expired = false;
const listeners = new Set<() => void>();

export function setSessionExpired(value: boolean): void {
  expired = value;
  listeners.forEach((l) => l());
}

export function useSessionExpired(): boolean {
  return useSyncExternalStore(
    (listener) => {
      listeners.add(listener);
      return () => listeners.delete(listener);
    },
    () => expired,
  );
}

// For a 401 on any request but that for the user itself.
export function onUnauthenticated(queryClient: QueryClient): void {
  if (queryClient.getQueryData(['me'])) setSessionExpired(true);
  else queryClient.setQueryData(['me'], null);
}
