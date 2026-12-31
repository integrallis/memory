/*
 * Copyright 2026 Integrallis Software, LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.integrallis.memory.server;

import com.integrallis.memory.api.inference.Reranker;
import com.integrallis.memory.inference.ChatModel;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.core.Ordered;

/**
 * One bounded executor for server local chat completions, shared by extraction and summarization.
 * This bounds simultaneous completion operations, not the runtime's internal CPU threads. Worker
 * priority is an operating-system hint, not a host latency guarantee.
 */
public final class InferenceBudget implements BeanPostProcessor, Ordered, AutoCloseable {
  private final boolean enabled;
  private final int workers;
  private final int capacity;
  private final ThreadPoolExecutor executor;
  private final AtomicLong rejected = new AtomicLong();
  private final ThreadLocal<Boolean> worker = ThreadLocal.withInitial(() -> false);
  private final Map<ChatModel, BudgetedChat> models = new java.util.IdentityHashMap<>();

  InferenceBudget(boolean enabled, int workers, int capacity) {
    if (workers < 1 || workers > 64 || capacity < 0 || capacity > 10000) {
      throw new IllegalArgumentException(
          "local inference budget requires workers 1..64 and queue capacity 0..10000");
    }
    this.enabled = enabled;
    this.workers = workers;
    this.capacity = capacity;
    var sequence = new AtomicLong();
    executor =
        enabled
            ? new ThreadPoolExecutor(
                workers,
                workers,
                0,
                TimeUnit.MILLISECONDS,
                capacity == 0 ? new SynchronousQueue<>() : new ArrayBlockingQueue<>(capacity),
                task -> {
                  var thread =
                      new Thread(task, "memory-local-generation-" + sequence.incrementAndGet());
                  thread.setDaemon(true);
                  thread.setPriority(Thread.NORM_PRIORITY - 1);
                  return thread;
                },
                new ThreadPoolExecutor.AbortPolicy())
            : null;
  }

  /** Applied after test replay, so recorded completions exercise the same budget boundary. */
  @Override
  public int getOrder() {
    return Ordered.LOWEST_PRECEDENCE;
  }

  @Override
  public Object postProcessAfterInitialization(Object bean, String name) {
    if (!(bean instanceof LocalModels models)) return bean;
    return new LocalModels() {
      @Override
      public ChatModel chat(String configured, int maxContextLength) {
        return wrap(models.chat(configured, maxContextLength));
      }

      @Override
      public Reranker reranker(String configured) {
        return models.reranker(configured);
      }
    };
  }

  ChatModel wrap(ChatModel model) {
    Objects.requireNonNull(model, "model");
    if (!enabled) return model;
    // A custom provider can return one model for several stages. Its close/in-flight guard
    // must be shared too, otherwise one wrapper could close another wrapper's active model.
    synchronized (models) {
      return models.computeIfAbsent(model, BudgetedChat::new);
    }
  }

  private final class BudgetedChat implements ChatModel, AutoCloseable {
    private final ChatModel delegate;
    private final Object lifecycle = new Object();
    private boolean closed;

    private BudgetedChat(ChatModel delegate) {
      this.delegate = delegate;
    }

    @Override
    public String id() {
      return delegate.id();
    }

    @Override
    public String route() {
      return delegate.route();
    }

    @Override
    public int tokenCount(String text) {
      return delegate.tokenCount(text);
    }

    @Override
    public String complete(String system, String user, int maxTokens) {
      return call(() -> delegate.complete(system, user, maxTokens));
    }

    @Override
    public List<String> completeBatch(String system, List<String> users, int maxTokens) {
      var inputs = List.copyOf(users);
      return call(() -> delegate.completeBatch(system, inputs, maxTokens));
    }

    private <T> T call(Callable<T> operation) {
      return execute(
          () -> {
            synchronized (lifecycle) {
              if (closed) throw new Unavailable("local generation model is closed");
              return operation.call();
            }
          });
    }

    @Override
    public void close() throws Exception {
      // A canceled caller may have left a non-interruptible kernel finishing on a worker.
      // Never release its native model resources until that operation has returned.
      synchronized (lifecycle) {
        if (closed) return;
        closed = true;
        if (delegate instanceof AutoCloseable closeable) closeable.close();
      }
    }
  }

  private <T> T execute(Callable<T> operation) {
    if (worker.get()) return invoke(operation);
    var task =
        new FutureTask<T>(
            () -> {
              worker.set(true);
              try {
                return operation.call();
              } finally {
                worker.remove();
              }
            });
    try {
      executor.execute(task);
    } catch (RejectedExecutionException refused) {
      rejected.incrementAndGet();
      throw new Unavailable("local generation capacity is full; retry later");
    }
    try {
      return task.get();
    } catch (InterruptedException interrupted) {
      task.cancel(true);
      executor.remove(task);
      Thread.currentThread().interrupt();
      throw new Unavailable("local generation request was interrupted");
    } catch (CancellationException canceled) {
      throw new Unavailable("local generation request was canceled");
    } catch (ExecutionException failed) {
      var cause = failed.getCause();
      if (cause instanceof RuntimeException runtime) throw runtime;
      if (cause instanceof Error error) throw error;
      throw new IllegalStateException("local generation failed", cause);
    }
  }

  private static <T> T invoke(Callable<T> operation) {
    try {
      return operation.call();
    } catch (RuntimeException runtime) {
      throw runtime;
    } catch (Exception failed) {
      throw new IllegalStateException("local generation failed", failed);
    }
  }

  int active() {
    return enabled ? executor.getActiveCount() : 0;
  }

  int queued() {
    return enabled ? executor.getQueue().size() : 0;
  }

  long rejected() {
    return rejected.get();
  }

  /** Operational counters; completion counts are operations, not tokens or CPU threads. */
  public Map<String, String> describe() {
    var out = new LinkedHashMap<String, String>();
    out.put("localGenerationBudget", Boolean.toString(enabled));
    out.put("localGenerationWorkers", Integer.toString(workers));
    out.put("localGenerationQueueCapacity", Integer.toString(capacity));
    out.put("localGenerationActive", Integer.toString(active()));
    out.put("localGenerationQueued", Integer.toString(queued()));
    out.put("localGenerationRejected", Long.toString(rejected()));
    out.put(
        "localGenerationCompleted", Long.toString(enabled ? executor.getCompletedTaskCount() : 0));
    return Map.copyOf(out);
  }

  @Override
  public void close() {
    if (enabled) {
      for (var task : executor.shutdownNow()) {
        if (task instanceof FutureTask<?> future) future.cancel(false);
      }
    }
  }

  /** A refused or canceled operation, never an empty extraction or a fallback to raw ingestion. */
  public static final class Unavailable extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public Unavailable(String message) {
      super(message);
    }
  }
}
