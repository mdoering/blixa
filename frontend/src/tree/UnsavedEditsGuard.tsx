import { Button, Group, Modal, Text } from '@mantine/core';
import { useCallback } from 'react';
import { useBeforeUnload, useBlocker, type Location } from 'react-router-dom';

// Whether going from one location to the other closes the name in the Details form. The name is the
// URL's ?usage= (see useSelectedUsage). Clearing it on the same page only happens after deleting the
// name, when there is nothing left to save.
function leavesName(from: Location, to: Location): boolean {
  if (from.pathname !== to.pathname) return true;
  const next = new URLSearchParams(to.search).get('usage');
  return next != null && next !== new URLSearchParams(from.search).get('usage');
}

export interface UnsavedEditsGuardProps {
  // Whether the form has edits that would be lost.
  unsaved: boolean;
  name: string | null;
  // Called when the user chooses to drop the edits and leave.
  onDiscard: () => void;
}

// Asks before unsaved edits of the Details form are lost: by selecting another name, opening another
// page, going back, or closing the browser tab (where the browser shows its own question).
export default function UnsavedEditsGuard({ unsaved, name, onDiscard }: UnsavedEditsGuardProps) {
  const blocker = useBlocker(
    useCallback(
      ({ currentLocation, nextLocation }: { currentLocation: Location; nextLocation: Location }) =>
        unsaved && leavesName(currentLocation, nextLocation),
      [unsaved],
    ),
  );
  useBeforeUnload(
    useCallback(
      (e: BeforeUnloadEvent) => {
        if (unsaved) e.preventDefault();
      },
      [unsaved],
    ),
  );

  return (
    <Modal
      opened={blocker.state === 'blocked'}
      onClose={() => blocker.reset?.()}
      title="Unsaved changes"
      size="sm"
    >
      <Text size="sm">You changed {name ?? 'this name'} but haven&apos;t saved it yet.</Text>
      <Group justify="flex-end" mt="md">
        <Button
          variant="default"
          onClick={() => {
            onDiscard();
            blocker.proceed?.();
          }}
        >
          Discard changes
        </Button>
        <Button data-autofocus onClick={() => blocker.reset?.()}>
          Keep editing
        </Button>
      </Group>
    </Modal>
  );
}
