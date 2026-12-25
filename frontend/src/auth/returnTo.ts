// The page a visitor wanted when they were sent to sign in, which always ends on /projects or
// /dashboard. Kept for this browser tab only.
const KEY = 'blixa.returnTo';

export function saveReturnTo(path: string): void {
  try {
    sessionStorage.setItem(KEY, path);
  } catch {
    /* storage unavailable: they land on the start page */
  }
}

export function readReturnTo(): string | null {
  try {
    return sessionStorage.getItem(KEY);
  } catch {
    return null;
  }
}

export function clearReturnTo(): void {
  try {
    sessionStorage.removeItem(KEY);
  } catch {
    /* storage unavailable */
  }
}
