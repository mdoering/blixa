import type { InfiniteData, Query, QueryClient } from '@tanstack/react-query';
import type { PathNode, TreeNode } from '../api/types';

const isTreeList = (query: Query, pid: number) =>
  (query.queryKey[0] === 'treeRoots' || query.queryKey[0] === 'treeChildren') && query.queryKey[1] === pid;

const parentOf = (query: Query) => (query.queryKey[0] === 'treeChildren' ? (query.queryKey[2] as number) : null);

const nodesOf = (query: Query) =>
  (query.state.data as InfiniteData<TreeNode[]> | undefined)?.pages.flat() ?? [];

// Loads the tree again after a change. `around` are the names that changed and the parents they moved
// to (null: the top level): only the lists that show one of them, one of their former siblings or
// children are loaded, not every open level of a large tree. Without it, everything is.
// No need to wait for this before going on.
export function refreshTree(
  queryClient: QueryClient,
  pid: number,
  around?: (number | null | undefined)[],
): Promise<unknown> {
  const lists = queryClient.getQueryCache().findAll({ predicate: (q) => isTreeList(q, pid) });
  let affected: (query: Query) => boolean = () => true;
  let onPath: (node: PathNode) => boolean = () => true;
  if (around) {
    const ids = new Set(around.filter((id) => id !== undefined));
    // The list of children of a name's present parent, and the parent's own row with its number of children.
    for (const list of lists) {
      if (nodesOf(list).some((n) => around.includes(n.id))) ids.add(parentOf(list));
    }
    // A name shown on its own, below the siblings loaded so far, is in none of the lists.
    for (const id of around) {
      const path = queryClient.getQueryData<PathNode[]>(['treePath', pid, id]);
      if (path?.length) ids.add(path[path.length - 2]?.id ?? null);
    }
    affected = (q) => ids.has(parentOf(q)) || nodesOf(q).some((n) => ids.has(n.id));
    onPath = (node) => around.includes(node.id);
  }
  return Promise.all([
    queryClient.invalidateQueries({ predicate: (q) => isTreeList(q, pid) && affected(q) }),
    queryClient.invalidateQueries({
      predicate: (q) => {
        if (q.queryKey[1] !== pid) return false;
        if (q.queryKey[0] === 'treeNode') return !around || around.includes(q.queryKey[2] as number);
        if (q.queryKey[0] !== 'treePath') return false;
        const path = q.state.data as PathNode[] | undefined;
        return !path || path.some(onPath);
      },
    }),
  ]);
}
