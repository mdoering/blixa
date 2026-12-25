package org.catalogueoflife.editor.discussion;

import java.util.List;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface DiscussionFollowMapper {

  @Insert("""
      INSERT INTO discussion_follow (project_id, discussion_id, user_id)
      VALUES (#{projectId}, #{discussionId}, #{userId})
      ON CONFLICT DO NOTHING
      """)
  void follow(@Param("projectId") int projectId, @Param("discussionId") int discussionId,
      @Param("userId") int userId);

  @Delete("""
      DELETE FROM discussion_follow
      WHERE project_id = #{projectId} AND discussion_id = #{discussionId} AND user_id = #{userId}
      """)
  void unfollow(@Param("projectId") int projectId, @Param("discussionId") int discussionId,
      @Param("userId") int userId);

  @Select("""
      SELECT count(*) > 0 FROM discussion_follow
      WHERE project_id = #{projectId} AND discussion_id = #{discussionId} AND user_id = #{userId}
      """)
  boolean isFollowing(@Param("projectId") int projectId, @Param("discussionId") int discussionId,
      @Param("userId") int userId);

  @Select("SELECT count(*) FROM discussion_follow WHERE project_id = #{projectId} AND discussion_id = #{discussionId}")
  int countFollowers(@Param("projectId") int projectId, @Param("discussionId") int discussionId);

  // The addresses of the followers to tell of something: those with one who can still open the
  // discussion, except the user who did it.
  @Select("""
      SELECT u.email FROM discussion_follow f
      JOIN project_member m ON m.project_id = f.project_id AND m.user_id = f.user_id
      JOIN app_user u ON u.id = f.user_id AND u.state = 'ACTIVE'
      WHERE f.project_id = #{projectId} AND f.discussion_id = #{discussionId}
        AND f.user_id <> #{actorUserId} AND btrim(u.email) <> ''
      """)
  List<String> followerEmails(@Param("projectId") int projectId,
      @Param("discussionId") int discussionId, @Param("actorUserId") int actorUserId);
}
