package org.catalogueoflife.editor.discussion;

import org.catalogueoflife.editor.notify.EmailService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

// Emails the followers of a discussion when something changes. Best-effort: never throws, so a
// notification problem can't break the comment/status write that triggered it.
@Service
public class DiscussionNotifier {

  private final DiscussionFollowMapper follows;
  private final EmailService email;
  private final String baseUrl;

  public DiscussionNotifier(DiscussionFollowMapper follows, EmailService email,
      @Value("${coldp.mail.base-url:}") String baseUrl) {
    this.follows = follows;
    this.email = email;
    this.baseUrl = baseUrl;
  }

  public void notifyNewComment(int projectId, int discussionId, String title, int actorUserId,
      String actorName) {
    String who = actorName == null || actorName.isBlank() ? "Someone" : actorName;
    notifyFollowers(projectId, discussionId, actorUserId,
        "New comment on \"" + title + "\"",
        who + " commented on a discussion you follow.");
  }

  public void notifyStatusChange(int projectId, int discussionId, String title, int actorUserId,
      String actorName, String newStatus) {
    String who = actorName == null || actorName.isBlank() ? "Someone" : actorName;
    notifyFollowers(projectId, discussionId, actorUserId,
        "\"" + title + "\" is now " + newStatus,
        who + " set a discussion you follow to " + newStatus + ".");
  }

  private void notifyFollowers(int projectId, int discussionId, int actorUserId, String subject,
      String line) {
    try {
      String link = baseUrl + "/projects/" + projectId + "/discussions/" + discussionId;
      for (String address : follows.followerEmails(projectId, discussionId, actorUserId)) {
        email.send(address, subject, line + "\n\n" + link);
      }
    } catch (Exception e) {
      // best-effort: swallow any failure so the triggering action still succeeds
    }
  }
}
