import { notifications } from '@mantine/notifications';
import { readActiveObjectiveId, writeActiveObjectiveId } from './activeObjective';

// The backend's error code for a write or lock that names an objective which isn't open any more
// (ObjectiveNotOpenException).
export const OBJECTIVE_NOT_OPEN = 'objective_not_open';

// Stops working on an objective that turned out to be closed -- the backend refuses every write that
// still names it -- and says so, because later changes are no longer tagged. Does nothing if the user
// has moved on to another objective meanwhile.
export function dropClosedObjective(pid: number, id: number): void {
  if (readActiveObjectiveId(pid) !== id) return;
  writeActiveObjectiveId(pid, null);
  notifications.show({
    id: `objective-closed-${pid}-${id}`,
    color: 'orange',
    message: 'Your work objective is no longer open. From now on, changes are saved without one.',
  });
}
