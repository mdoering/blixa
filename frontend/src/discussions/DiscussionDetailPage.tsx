import { Anchor, Badge, Box, Button, Divider, Group, Paper, Stack, Text, Title } from '@mantine/core';
import { IconArrowLeft, IconHeart, IconHeartFilled, IconPencil } from '@tabler/icons-react';
import { useState } from 'react';
import { keepPreviousData, useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Link, Navigate, useParams } from 'react-router-dom';
import { notifications } from '@mantine/notifications';
import { isGone, messageFor } from '../api/client';
import { getProject } from '../api/projects';
import { useMe } from '../auth/useMe';
import {
  createComment,
  followDiscussion,
  getDiscussion,
  listComments,
  setDiscussionStatus,
  unfollowDiscussion,
  type Comment,
  type DiscussionStatus,
} from '../api/discussions';
import LoadError from '../components/LoadError';
import UserAvatar from '../components/UserAvatar';
import MentionMarkdown from './MentionMarkdown';
import MentionTextarea from './MentionTextarea';
import CommentItem from './CommentItem';
import DiscussionForm from './DiscussionForm';
import LinkedChangesSection from './LinkedChangesSection';

const STATUS_COLOR: Record<DiscussionStatus, string> = {
  REVIEW: 'yellow',
  OPEN: 'blue',
  REJECTED: 'gray',
  RESOLVED: 'green',
};
const titleCase = (s: string) => s.charAt(0) + s.slice(1).toLowerCase();

// A single discussion thread: rendered markdown body (with #nameID / @orcid mention links), status +
// author, editor/author controls, and the comment thread with a composer.
export default function DiscussionDetailPage() {
  const { projectId, id } = useParams();
  const pid = Number(projectId);
  const did = Number(id);
  const qc = useQueryClient();
  const { data: me } = useMe();
  const { data: project } = useQuery({ queryKey: ['project', pid], queryFn: () => getProject(pid) });
  const isEditor = project ? ['owner', 'editor'].includes(project.role) : false;

  const {
    data: discussion,
    error,
    refetch,
    isFetching,
  } = useQuery({
    queryKey: ['discussion', pid, did],
    queryFn: () => getDiscussion(pid, did),
    retry: false,
  });
  const { data: comments } = useQuery({
    queryKey: ['comments', pid, did],
    queryFn: () => listComments(pid, did),
    placeholderData: keepPreviousData,
  });

  const [editOpen, setEditOpen] = useState(false);
  const [newComment, setNewComment] = useState('');

  const post = useMutation({
    mutationFn: () => createComment(pid, did, newComment),
    onSuccess: async () => {
      setNewComment('');
      await qc.invalidateQueries({ queryKey: ['comments', pid, did] });
    },
    onError: (e) => notifications.show({ color: 'red', message: messageFor(e, 'Could not comment') }),
  });

  const changeStatus = useMutation({
    mutationFn: (s: DiscussionStatus) => setDiscussionStatus(pid, did, s),
    onSuccess: async () => {
      // open discussions double as work objectives (header selector, History filter)
      await qc.invalidateQueries({ queryKey: ['objectives', pid] });
      await qc.invalidateQueries({ queryKey: ['discussion', pid, did] });
    },
    onError: (e) => notifications.show({ color: 'red', message: messageFor(e, 'Could not update') }),
  });

  const toggleFollow = useMutation({
    mutationFn: () =>
      discussion?.following ? unfollowDiscussion(pid, did) : followDiscussion(pid, did),
    onSuccess: async () => {
      await qc.invalidateQueries({ queryKey: ['discussion', pid, did] });
    },
    onError: (e) => notifications.show({ color: 'red', message: messageFor(e, 'Could not update follow') }),
  });

  // deleted (or not found) -> back to the list
  if (isGone(error)) return <Navigate to={`/projects/${pid}/discussions`} replace />;
  if (!discussion) {
    return error ? (
      <LoadError title="Could not load the discussion" onRetry={refetch} retrying={isFetching} />
    ) : null;
  }

  const canManageDiscussion = isEditor || (me != null && discussion.authorId === me.id);
  const canManageComment = (c: Comment) => isEditor || (me != null && c.authorId === me.id);

  return (
    <Box maw={800}>
      <Anchor component={Link} to={`/projects/${pid}/discussions`} size="sm">
        <Group gap={4}>
          <IconArrowLeft size={14} />
          Back to discussions
        </Group>
      </Anchor>

      <Group justify="space-between" mt="sm" mb="xs" align="flex-start">
        <Title order={3} m={0}>
          {discussion.title}
        </Title>
        <Group gap="xs">
          <Button
            size="xs"
            variant={discussion.following ? 'light' : 'default'}
            color="pink"
            leftSection={
              discussion.following ? <IconHeartFilled size={14} /> : <IconHeart size={14} />
            }
            onClick={() => toggleFollow.mutate()}
            loading={toggleFollow.isPending}
          >
            {discussion.following ? 'Following' : 'Follow'}
            {discussion.followerCount ? ` (${discussion.followerCount})` : ''}
          </Button>
          {discussion.visibility === 'PUBLIC' && (
            <Anchor
              href={`/p/${pid}/discussions/${did}`}
              target="_blank"
              rel="noopener noreferrer"
              size="sm"
            >
              View public page ↗
            </Anchor>
          )}
          {canManageDiscussion && (
            <Button
              variant="default"
              size="xs"
              leftSection={<IconPencil size={14} />}
              onClick={() => setEditOpen(true)}
            >
              Edit
            </Button>
          )}
        </Group>
      </Group>

      <Group gap="xs" mb="md">
        <Badge color={STATUS_COLOR[discussion.status]} variant="light">
          {titleCase(discussion.status)}
        </Badge>
        {discussion.visibility === 'PUBLIC' && (
          <Badge color="teal" variant="outline">
            Public
          </Badge>
        )}
        <UserAvatar name={discussion.authorName ?? discussion.authorOrcid} size="sm" />
        <Text size="sm" c="dimmed">
          #{discussion.id} · {discussion.authorName ?? discussion.authorOrcid ?? 'Unknown'} ·{' '}
          {new Date(discussion.createdAt).toLocaleString()}
        </Text>
      </Group>

      {discussion.status === 'REVIEW' && canManageDiscussion && (
        <Group gap="xs" mb="md">
          <Text size="sm" c="dimmed">
            Submitted for review.
          </Text>
          <Button
            size="xs"
            color="green"
            onClick={() => changeStatus.mutate('OPEN')}
            loading={changeStatus.isPending}
          >
            Accept
          </Button>
          <Button
            size="xs"
            variant="default"
            onClick={() => changeStatus.mutate('REJECTED')}
            loading={changeStatus.isPending}
          >
            Reject
          </Button>
        </Group>
      )}

      <Paper withBorder p="md" radius="md" mb="lg">
        {discussion.body ? (
          <MentionMarkdown pid={pid} text={discussion.body} mentions={discussion.mentions} />
        ) : (
          <Text c="dimmed" fs="italic">
            No description.
          </Text>
        )}
      </Paper>

      <Title order={5} mb="sm">
        Comments
      </Title>
      <Stack gap="sm" mb="md">
        {(comments ?? []).map((c) => (
          <CommentItem key={c.id} pid={pid} comment={c} canManage={canManageComment(c)} />
        ))}
        {(comments ?? []).length === 0 && (
          <Text c="dimmed" size="sm">
            No comments yet.
          </Text>
        )}
      </Stack>

      <Paper withBorder p="sm" radius="md">
        <MentionTextarea
          pid={pid}
          aria-label="Add a comment"
          placeholder="Add a comment…  (markdown; #Name and @user autocomplete)"
          autosize
          minRows={2}
          value={newComment}
          onChange={setNewComment}
        />
        <Group justify="flex-end" mt="xs">
          <Button size="xs" onClick={() => post.mutate()} loading={post.isPending} disabled={!newComment.trim()}>
            Comment
          </Button>
        </Group>
      </Paper>

      <Divider my="lg" />
      <LinkedChangesSection pid={pid} did={did} canEdit={isEditor} />

      {editOpen && (
        <DiscussionForm
          pid={pid}
          discussion={discussion}
          opened
          canManage={canManageDiscussion}
          isEditor={isEditor}
          onClose={() => setEditOpen(false)}
        />
      )}
    </Box>
  );
}
