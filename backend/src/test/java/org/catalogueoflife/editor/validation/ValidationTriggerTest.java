package org.catalogueoflife.editor.validation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

// How events become tasks, without a database: the synchronization callbacks are fired by hand the
// way a transaction manager would. AutoRevalidateIT covers the same path for real.
class ValidationTriggerTest {

  private final ValidationService service = mock(ValidationService.class);
  private final List<Runnable> tasks = new ArrayList<>();
  private final ValidationTrigger trigger = new ValidationTrigger(service, tasks::add);

  @AfterEach
  void clear() {
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.clearSynchronization();
    }
  }

  private void complete(int status) {
    List<TransactionSynchronization> syncs = TransactionSynchronizationManager.getSynchronizations();
    TransactionSynchronizationManager.clearSynchronization();
    syncs.forEach(s -> s.afterCompletion(status));
  }

  @Test
  void oneTaskPerTransactionHoweverManyEvents() {
    TransactionSynchronizationManager.initSynchronization();
    for (int i = 1; i <= 5000; i++) {
      trigger.onValidationEvent(ValidationEvent.forUsage(7, i));
    }
    trigger.onBulkValidationEvent(new BulkValidationEvent(7, List.of(1, 2, 5001))); // 1 and 2 again
    assertThat(tasks).as("nothing runs before the commit").isEmpty();

    complete(TransactionSynchronization.STATUS_COMMITTED);

    assertThat(tasks).hasSize(1);
    tasks.getFirst().run();
    verify(service).revalidateUsages(7,
        IntStream.rangeClosed(1, 5001).boxed().collect(Collectors.toCollection(LinkedHashSet::new)));
    verifyNoMoreInteractions(service);
  }

  @Test
  void aRollbackValidatesNothing() {
    TransactionSynchronizationManager.initSynchronization();
    trigger.onValidationEvent(ValidationEvent.forUsage(7, 1));
    complete(TransactionSynchronization.STATUS_ROLLED_BACK);
    assertThat(tasks).isEmpty();
  }

  @Test
  void aFailureStaysInTheBackground() {
    doThrow(new IllegalStateException("bad rule")).when(service).revalidateUsages(7, Set.of(1));
    trigger.onBulkValidationEvent(new BulkValidationEvent(7, List.of(1)));
    assertThatCode(() -> tasks.getFirst().run()).doesNotThrowAnyException();
  }

  @Test
  void aFullQueueNeverReachesTheWriter() {
    ValidationTrigger full = new ValidationTrigger(service, r -> {
      throw new TaskRejectedException("full");
    });
    assertThatCode(() -> full.onValidationEvent(ValidationEvent.forUsage(7, 1))).doesNotThrowAnyException();
    verify(service, never()).revalidateUsages(anyInt(), any());
  }
}
