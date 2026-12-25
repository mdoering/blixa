package org.catalogueoflife.editor.validation;

import java.util.concurrent.Executor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

// Backs ValidationTrigger's @Async: a small, bounded, dedicated pool so a burst of writes can't
// starve (or be starved by) the app's other async work, and so auto-revalidation never runs
// unbounded. The bean is named (EXECUTOR_BEAN) rather than left as the Spring default -- both so
// @Async(EXECUTOR_BEAN) on the listener is unambiguous about which pool it uses, and so tests can
// reason about/await on this specific pool rather than "whatever Spring picked".
@Configuration
@EnableAsync
public class ValidationAsyncConfig {

  public static final String EXECUTOR_BEAN = "validationTaskExecutor";

  @Bean(EXECUTOR_BEAN)
  public Executor validationTaskExecutor() {
    ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
    // core == max: a pool only grows past its core size once the queue is full, which this queue is
    // not meant to be. A task is one transaction's worth of usage ids and a rejected one leaves
    // stale issues behind, so the queue has room for edits arriving behind a few long bulk tasks.
    executor.setCorePoolSize(4);
    executor.setMaxPoolSize(4);
    executor.setQueueCapacity(10_000);
    executor.setThreadNamePrefix("validation-");
    executor.initialize();
    return executor;
  }
}
