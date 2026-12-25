package org.catalogueoflife.editor.validation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.Test;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.web.server.ResponseStatusException;

class ProjectRevalidationTest {

  private final ValidationService service = mock(ValidationService.class);
  private final List<Runnable> tasks = new ArrayList<>();
  private final ProjectRevalidation runs = new ProjectRevalidation(service, tasks::add);

  @Test
  void aSecondRequestJoinsTheRunUnderWay() {
    CompletableFuture<Void> first = runs.start(7);
    assertThat(runs.start(7)).isSameAs(first);
    assertThat(runs.start(8)).isNotSameAs(first);
    assertThat(tasks).hasSize(2);
    assertThat(runs.isRunning(7)).isTrue();

    tasks.getFirst().run();
    assertThat(first).isCompleted();
    assertThat(runs.isRunning(7)).isFalse();
    assertThat(runs.isRunning(8)).isTrue();
    runs.start(7);
    tasks.getLast().run();
    verify(service, times(2)).revalidateProject(7);
  }

  @Test
  void aFailureEndsTheRunAndIsReported() {
    doThrow(new OutOfMemoryError("test")).when(service).revalidateProject(7);
    CompletableFuture<Void> run = runs.start(7);
    tasks.getFirst().run();
    assertThat(runs.isRunning(7)).isFalse();
    assertThatThrownBy(run::get).isInstanceOf(ExecutionException.class)
        .hasCauseInstanceOf(OutOfMemoryError.class);
  }

  @Test
  void aFullQueueIsReported() {
    ProjectRevalidation full = new ProjectRevalidation(service, r -> {
      throw new TaskRejectedException("full");
    });
    assertThatThrownBy(() -> full.start(7)).isInstanceOf(ResponseStatusException.class);
    assertThat(full.isRunning(7)).isFalse();
  }
}
