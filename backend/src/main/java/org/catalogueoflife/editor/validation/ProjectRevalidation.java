package org.catalogueoflife.editor.validation;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

// Whole projects validated on request, in the background: with a million names that takes longer than a
// browser or proxy waits for an answer. A project has one such run at a time, which further requests
// join.
@Component
public class ProjectRevalidation {

  private final ValidationService validation;
  private final Executor executor;
  private final Map<Integer, CompletableFuture<Void>> running = new ConcurrentHashMap<>();

  public ProjectRevalidation(ValidationService validation,
      @Qualifier(ValidationAsyncConfig.EXECUTOR_BEAN) Executor executor) {
    this.validation = validation;
    this.executor = executor;
  }

  /** Starts a run, or returns the one under way. */
  public CompletableFuture<Void> start(int projectId) {
    CompletableFuture<Void> mine = new CompletableFuture<>();
    CompletableFuture<Void> other = running.putIfAbsent(projectId, mine);
    if (other != null) {
      return other;
    }
    try {
      executor.execute(() -> run(projectId, mine));
    } catch (TaskRejectedException e) {
      running.remove(projectId);
      mine.completeExceptionally(e);
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
          "the validation is busy, please try again in a few minutes", e);
    }
    return mine;
  }

  public boolean isRunning(int projectId) {
    return running.containsKey(projectId);
  }

  private void run(int projectId, CompletableFuture<Void> result) {
    Throwable failure = null;
    try {
      validation.revalidateProject(projectId);
    } catch (Throwable t) {
      failure = t;
    }
    running.remove(projectId); // first: whoever waits for the result then finds it no longer running
    if (failure == null) {
      result.complete(null);
    } else {
      result.completeExceptionally(failure);
    }
  }
}
