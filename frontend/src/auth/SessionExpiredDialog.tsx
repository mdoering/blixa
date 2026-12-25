import { useEffect } from 'react';
import { Button, Group, Modal, Stack, Text } from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { useQueryClient } from '@tanstack/react-query';
import { getMe, orcidLoginUrl } from '../api/auth';
import { useConfig } from '../api/config';
import type { Me } from '../api/types';
import { setSessionExpired } from './sessionExpired';

// Shown over the page when the session ended while it was open. Signing in happens in another tab, as
// leaving this one would lose what was typed. Back in this tab, the dialog goes away by itself.
export default function SessionExpiredDialog({ user }: { user: Me }) {
  const queryClient = useQueryClient();
  const { data: config } = useConfig();

  async function check(asked: boolean) {
    let me: Me;
    try {
      me = await getMe();
    } catch {
      if (asked) notifications.show({ color: 'red', message: 'You are not signed in yet.' });
      return;
    }
    if (me.id !== user.id) {
      window.location.reload(); // someone else: nothing on this page is meant for them
      return;
    }
    queryClient.setQueryData(['me'], me);
    setSessionExpired(false);
    queryClient.invalidateQueries({ predicate: (query) => query.queryKey[0] !== 'me' });
  }

  useEffect(() => {
    const onFocus = () => void check(false);
    window.addEventListener('focus', onFocus);
    return () => window.removeEventListener('focus', onFocus);
  });

  return (
    <Modal opened onClose={() => setSessionExpired(false)} title="Your session has ended" zIndex={1000}>
      <Stack>
        <Text size="sm">
          Sign in again in a new tab, then come back here. What you typed on this page is still there.
        </Text>
        <Group justify="flex-end">
          <Button variant="default" onClick={() => void check(true)}>
            I have signed in
          </Button>
          <Button
            component="a"
            href={config?.orcidEnabled ? orcidLoginUrl() : '/signin'}
            target="_blank"
            rel="noopener"
          >
            Sign in
          </Button>
        </Group>
      </Stack>
    </Modal>
  );
}
