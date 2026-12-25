import { lazy } from 'react';
import { Navigate, Route, Routes } from 'react-router-dom';
import LoginPage from './auth/LoginPage';
import RequireAuth from './auth/RequireAuth';
import AppLayout from './components/AppLayout';
import PublicLayout from './components/PublicLayout';
import PageBoundary from './components/PageBoundary';
import LandingPage from './pages/LandingPage';
import ProjectLayout from './projects/ProjectLayout';

// Each page is a script of its own, loaded when it is first opened.
const InviteAcceptPage = lazy(() => import('./invite/InviteAcceptPage'));
const PublicProjectPage = lazy(() => import('./pages/PublicProjectPage'));
const PublicDiscussionPage = lazy(() => import('./pages/PublicDiscussionPage'));
const DashboardPage = lazy(() => import('./dashboard/DashboardPage'));
const ProjectListPage = lazy(() => import('./projects/ProjectListPage'));
const ProjectMetadataPage = lazy(() => import('./projects/ProjectMetadataPage'));
const MembersPage = lazy(() => import('./projects/MembersPage'));
const TreePage = lazy(() => import('./tree/TreePage'));
const NameSearchPage = lazy(() => import('./names/NameSearchPage'));
const IssuesPage = lazy(() => import('./issues/IssuesPage'));
const HistoryPage = lazy(() => import('./history/HistoryPage'));
const ReferencesPage = lazy(() => import('./references/ReferencesPage'));
const DiscussionsPage = lazy(() => import('./discussions/DiscussionsPage'));
const DiscussionDetailPage = lazy(() => import('./discussions/DiscussionDetailPage'));
const CurrentWorkPage = lazy(() => import('./lock/CurrentWorkPage'));
const AdminUsersPage = lazy(() => import('./admin/AdminUsersPage'));
const HomotypicConflictsPage = lazy(() => import('./homotypy/HomotypicConflictsPage'));
const RelationConflictsPage = lazy(() => import('./homotypy/RelationConflictsPage'));
const HelpPage = lazy(() => import('./help/HelpPage'));

export default function App() {
  return (
    <Routes>
      {/* /login is a backend path (Spring OAuth2 callback + local-login POST, proxied to the API in
          both dev and prod), so the SPA login page lives at /signin to avoid being shadowed. */}
      <Route path="/signin" element={<LoginPage />} />
      {/* Emailed project invitations: public (works signed out), outside RequireAuth so a brand-new
          PENDING account can accept rather than hit the approval gate. */}
      <Route
        path="/invite/:token"
        element={
          <PageBoundary>
            <InviteAcceptPage />
          </PageBoundary>
        }
      />
      <Route element={<PublicLayout />}>
        <Route index element={<LandingPage />} />
        <Route path="p/:idOrAlias" element={<PublicProjectPage />} />
        <Route path="p/:pid/discussions/:id" element={<PublicDiscussionPage />} />
        <Route path="help" element={<HelpPage />} />
        <Route path="help/:page" element={<HelpPage />} />
      </Route>
      <Route element={<RequireAuth />}>
        <Route element={<AppLayout />}>
          <Route path="dashboard" element={<DashboardPage />} />
          <Route path="projects" element={<ProjectListPage />} />
          <Route path="admin/users" element={<AdminUsersPage />} />
          <Route path="projects/:projectId" element={<ProjectLayout />}>
            <Route index element={<Navigate to="metadata" replace />} />
            <Route path="tree" element={<TreePage />} />
            <Route path="names" element={<NameSearchPage />} />
            <Route path="references" element={<ReferencesPage />} />
            <Route path="issues" element={<IssuesPage />} />
            <Route path="discussions" element={<DiscussionsPage />} />
            <Route path="discussions/:id" element={<DiscussionDetailPage />} />
            <Route path="homotypic-conflicts/:rootId" element={<HomotypicConflictsPage />} />
            <Route path="relation-conflicts" element={<RelationConflictsPage />} />
            <Route path="relation-conflicts/:rootId" element={<RelationConflictsPage />} />
            <Route path="history" element={<HistoryPage />} />
            <Route path="activity" element={<CurrentWorkPage />} />
            <Route path="metadata" element={<ProjectMetadataPage />} />
            <Route path="members" element={<MembersPage />} />
          </Route>
        </Route>
      </Route>
      <Route path="*" element={<Navigate to="/" replace />} />
    </Routes>
  );
}
