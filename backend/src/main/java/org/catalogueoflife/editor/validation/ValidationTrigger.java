package org.catalogueoflife.editor.validation;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.event.EventListener;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

// The decoupling seam for Task 3: the write services (NameUsageService, ReferenceService,
// TreeService) publish a ValidationEvent from inside their existing @Transactional methods. The
// usages named by one transaction's events are collected and, only once that transaction has
// committed, revalidated on the dedicated pool from ValidationAsyncConfig rather than the request
// thread -- so a save is never slowed down by validation, and a rolled-back write triggers no
// validation at all.
//
// One task per TRANSACTION, not per event, is load-bearing: a single request can touch thousands of
// usages (deleting a reference that many names cite, a bulk insert, a subtree delete), and one task
// each used to overflow the bounded queue, so the usages past it kept stale issues for good.
@Component
public class ValidationTrigger {

  private static final Logger log = LoggerFactory.getLogger(ValidationTrigger.class);

  private final ValidationService validationService;
  private final Executor executor;

  public ValidationTrigger(ValidationService validationService,
      @Qualifier(ValidationAsyncConfig.EXECUTOR_BEAN) Executor executor) {
    this.validationService = validationService;
    this.executor = executor;
  }

  @EventListener
  public void onValidationEvent(ValidationEvent event) {
    collect(event.projectId(), List.of(event.entityId()));
  }

  @EventListener
  public void onBulkValidationEvent(BulkValidationEvent event) {
    collect(event.projectId(), event.usageIds());
  }

  private void collect(int projectId, List<Integer> usageIds) {
    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
      // Published outside a transaction: the write it reports is already visible.
      submit(projectId, new LinkedHashSet<>(usageIds));
      return;
    }
    // Looked up among the CURRENT transaction's synchronizations, so an inner REQUIRES_NEW
    // transaction gets a collector of its own and its usages follow its own commit or rollback.
    Collector collector = TransactionSynchronizationManager.getSynchronizations().stream()
        .filter(Collector.class::isInstance).map(Collector.class::cast)
        .findFirst().orElse(null);
    if (collector == null) {
      collector = new Collector();
      TransactionSynchronizationManager.registerSynchronization(collector);
    }
    collector.usagesByProject.computeIfAbsent(projectId, p -> new LinkedHashSet<>()).addAll(usageIds);
  }

  private final class Collector implements TransactionSynchronization {
    private final Map<Integer, Set<Integer>> usagesByProject = new LinkedHashMap<>();

    @Override
    public void afterCompletion(int status) {
      if (status == STATUS_COMMITTED) {
        usagesByProject.forEach(ValidationTrigger.this::submit);
      }
    }
  }

  private void submit(int projectId, Set<Integer> usageIds) {
    try {
      executor.execute(() -> revalidate(projectId, usageIds));
    } catch (TaskRejectedException e) {
      log.error("validation queue is full: {} usages of project {} keep their old issues until the "
          + "next edit or revalidation", usageIds.size(), projectId, e);
    }
  }

  // The try/catch is load-bearing: there is no caller left to propagate an exception to, the write
  // it reacts to is already committed ("a rule exception is logged, never propagated to the user"),
  // and it sits INSIDE the loop so one failing usage doesn't cost the rest of the batch its
  // revalidation.
  private void revalidate(int projectId, Set<Integer> usageIds) {
    for (int usageId : usageIds) {
      try {
        validationService.revalidateUsage(projectId, usageId);
      } catch (Exception e) {
        log.warn("auto-revalidate failed for project {} usage {}: {}", projectId, usageId,
            e.getMessage(), e);
      }
    }
  }

  // Subtree recompute when an objective-tagged lock is released or swept (SubtreeValidationEvent).
  // Same exception-swallowing contract as revalidate, but fallbackExecution = true:
  // LockService.release publishes from inside a transaction (so AFTER_COMMIT applies), while
  // LockRetentionSweep publishes from a plain @Scheduled method with no transaction -- without the
  // fallback the sweep's events would be silently dropped rather than executed.
  @Async(ValidationAsyncConfig.EXECUTOR_BEAN)
  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  public void onSubtreeValidationEvent(SubtreeValidationEvent event) {
    try {
      validationService.revalidateSubtree(event.projectId(), event.rootUsageId());
    } catch (Exception e) {
      log.warn("auto-revalidate subtree failed for project {} root {}: {}", event.projectId(),
          event.rootUsageId(), e.getMessage(), e);
    }
  }
}
