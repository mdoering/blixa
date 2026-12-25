import { Alert, Button, Text } from '@mantine/core';

export interface LoadErrorProps {
  title: string;
  onRetry: () => void;
  retrying: boolean;
}

// Shown in place of something that could not be loaded at all because the request failed: the network
// is down, or the server is restarting. Not for an answer such as 404 (see isGone), and not when an
// earlier load succeeded: then keep showing that.
export default function LoadError({ title, onRetry, retrying }: LoadErrorProps) {
  return (
    <Alert color="red" title={title}>
      <Text size="sm">Blixa could not be reached. Check your connection, or try again in a moment.</Text>
      <Button mt="sm" size="xs" variant="default" onClick={() => onRetry()} loading={retrying}>
        Try again
      </Button>
    </Alert>
  );
}
