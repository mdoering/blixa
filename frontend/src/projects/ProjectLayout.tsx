import { Alert, Center, Loader } from '@mantine/core';
import { useQuery } from '@tanstack/react-query';
import { Outlet, useParams } from 'react-router-dom';
import { isGone } from '../api/client';
import { getProject } from '../api/projects';
import LoadError from '../components/LoadError';
import PageBoundary from '../components/PageBoundary';

// Thin guard for the project routes: loads the project (shared ['project', id] key so section pages
// dedupe), shows a loader / not-found, and otherwise renders the active section via <Outlet/>. The
// section navigation and project title now live in the shell (sidebar + header switcher).
export default function ProjectLayout() {
  const { projectId } = useParams();
  const id = Number(projectId);
  const { data, error, isLoading, isFetching, refetch } = useQuery({
    queryKey: ['project', id],
    queryFn: () => getProject(id),
    enabled: Number.isFinite(id),
  });

  if (isLoading)
    return (
      <Center style={{ margin: 48 }}>
        <Loader />
      </Center>
    );
  if (isGone(error) || !Number.isFinite(id)) return <Alert color="red">Project not found</Alert>;
  // A failed refresh in the background is no reason to take the page, and any open edits, away.
  if (data) {
    return (
      <PageBoundary>
        <Outlet />
      </PageBoundary>
    );
  }
  return <LoadError title="Could not load the project" onRetry={refetch} retrying={isFetching} />;
}
