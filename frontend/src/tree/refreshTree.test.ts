import { QueryClient } from '@tanstack/react-query';
import { beforeEach, expect, test } from 'vitest';
import type { PathNode, TreeNode } from '../api/types';
import { refreshTree } from './refreshTree';

// Animalia 1 > Felidae 2 > Panthera 3 > leo 4, tigris 5; Felidae 2 > Felis 6 > catus 7; Plantae 8
let client: QueryClient;
const list = (key: unknown[], ...ids: number[]) =>
  client.setQueryData(key, {
    pages: [ids.map((id) => ({ id }) as TreeNode)],
    pageParams: [0],
  });
const path = (id: number, ...ids: number[]) =>
  client.setQueryData(['treePath', 9, id], ids.map((i) => ({ id: i }) as PathNode));

beforeEach(() => {
  client = new QueryClient();
  list(['treeRoots', 9, false], 1, 8);
  list(['treeChildren', 9, 1, false], 2);
  list(['treeChildren', 9, 2, false], 3, 6);
  list(['treeChildren', 9, 3, false], 4, 5);
  list(['treeChildren', 9, 6, false], 7);
  list(['treeChildren', 10, 3, false], 4); // another project
  path(4, 1, 2, 3, 4);
  path(7, 1, 2, 6, 7);
});

const stale = () =>
  client
    .getQueryCache()
    .getAll()
    .filter((q) => q.state.isInvalidated)
    .map((q) => (q.queryKey[0] === 'treeRoots' ? 'roots' : `${q.queryKey[0]} ${q.queryKey[2]}`))
    .sort();

test('a changed name: its siblings, and the row of its parent with the number of children', async () => {
  await refreshTree(client, 9, [4]);
  expect(stale()).toEqual(['treeChildren 2', 'treeChildren 3', 'treePath 4']);
});

test('a moved name: the old and the new parent', async () => {
  await refreshTree(client, 9, [4, 6]);
  expect(stale()).toEqual([
    'treeChildren 1', // the row of 2, parent of the target, as if the target had moved itself
    'treeChildren 2',
    'treeChildren 3',
    'treeChildren 6',
    'treePath 4',
    'treePath 7',
  ]);
});

test('a name that becomes a root', async () => {
  await refreshTree(client, 9, [7, null]);
  expect(stale()).toEqual(['roots', 'treeChildren 2', 'treeChildren 6', 'treePath 7']);
});

test('nothing for a new synonym, everything of the project if the change is not known', async () => {
  await refreshTree(client, 9, []);
  expect(stale()).toEqual([]);
  await refreshTree(client, 9);
  expect(stale()).toHaveLength(7);
});

test('a name beyond the loaded siblings: its parent is known from its path', async () => {
  path(99, 1, 2, 6, 99);
  client.setQueryData(['treeNode', 9, 99, false], { id: 99 });
  await refreshTree(client, 9, [99, 3]);
  expect(stale()).toEqual([
    'treeChildren 1',
    'treeChildren 2',
    'treeChildren 3',
    'treeChildren 6',
    'treeNode 99',
    'treePath 4',
    'treePath 99',
  ]);
});
