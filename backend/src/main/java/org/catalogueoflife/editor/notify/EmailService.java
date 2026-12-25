package org.catalogueoflife.editor.notify;

import org.catalogueoflife.editor.config.AfterCommit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.task.TaskExecutor;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Service;

// Best-effort outgoing email. Sends only when a JavaMailSender is configured (spring.mail.host) AND
// coldp.mail.from is set; otherwise it just logs. Never throws -- callers (notifications) treat email
// as a side effect that must not break the triggering action. Mails go out in the background and, if
// there is a transaction, only once it is committed: a mail server that is slow or down must not keep a
// request waiting or a database connection busy, and nobody should hear of a change that was undone.
@Service
public class EmailService {

  private static final Logger log = LoggerFactory.getLogger(EmailService.class);

  private final ObjectProvider<JavaMailSender> mailSender;
  private final String from;
  private final TaskExecutor executor;

  public EmailService(ObjectProvider<JavaMailSender> mailSender,
      @Value("${coldp.mail.from:}") String from,
      @Qualifier(MailAsyncConfig.EXECUTOR_BEAN) TaskExecutor executor) {
    this.mailSender = mailSender;
    this.from = from;
    this.executor = executor;
  }

  public void send(String to, String subject, String text) {
    send(to, null, null, subject, text);
  }

  // cc / replyTo are optional: null or blank -> the header is simply not set.
  public void send(String to, String cc, String replyTo, String subject, String text) {
    if (to == null || to.isBlank()) return;
    JavaMailSender sender = mailSender.getIfAvailable();
    if (sender == null || from == null || from.isBlank()) {
      log.info("email suppressed (mail not configured): to={} cc={} subject=\"{}\"", to, cc, subject);
      return;
    }
    SimpleMailMessage msg = new SimpleMailMessage();
    msg.setFrom(from);
    msg.setTo(to);
    if (cc != null && !cc.isBlank()) msg.setCc(cc);
    if (replyTo != null && !replyTo.isBlank()) msg.setReplyTo(replyTo);
    msg.setSubject(subject);
    msg.setText(text);
    AfterCommit.run(() -> {
      try {
        executor.execute(() -> deliver(sender, msg, to));
      } catch (TaskRejectedException e) {
        log.warn("too many emails waiting, dropped the one to {}: {}", to, subject);
      }
    });
  }

  private static void deliver(JavaMailSender sender, SimpleMailMessage msg, String to) {
    try {
      sender.send(msg);
    } catch (Exception e) {
      log.warn("failed to send email to {}: {}", to, e.toString());
    }
  }
}
