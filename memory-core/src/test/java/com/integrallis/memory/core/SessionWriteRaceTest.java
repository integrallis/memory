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
package com.integrallis.memory.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.model.WorkingMemory;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * #305: every read-modify-write on a working-memory session, run concurrently against the same
 * sessions, loses nothing silently.
 *
 * <p>Each iteration starts fresh stores and runs, from one start signal on platform threads:
 *
 * <ul>
 *   <li>a chat session: three appenders, two stagers, a promoter and the server's budget save;
 *   <li>a framework session: a stager, a promoter, and {@code replaceMessages} writing a sliding
 *       window, as LangChain4j's store does after every message;
 *   <li>a child and a parent task: notes (stage) into both, the child's merge into the parent
 *       ({@code moveStaged}), and the parent's settle (promote, then delete).
 * </ul>
 *
 * <p>Afterwards every staged memory a call accepted must be either still staged or named by a
 * journal line (admitted, duplicate, or retired as a discard), the chat transcript must hold
 * exactly the turns appended, each once, the framework transcript must be exactly the last window
 * written, and the budget must be the last one saved. A failure is a write that one writer made and
 * a concurrent writer erased with no journal line, event or count.
 */
class SessionWriteRaceTest {

  /** Iterations per run; {@code -Drace.iterations=N} for a longer soak. */
  private static final int ITERATIONS = Integer.getInteger("race.iterations", 200);

  private static final MemoryScope SEGMENT = MemoryScope.of("acme", "jordan");
  private static final MemoryScope CHAT = SEGMENT.withSession("chat");
  private static final MemoryScope WINDOW = SEGMENT.withSession("window");
  private static final MemoryScope PARENT = SEGMENT.withSession("task-parent");
  private static final MemoryScope CHILD = SEGMENT.withSession("task-child");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant NOW = T0.plusSeconds(1);

  private static final int APPENDERS = 3;
  private static final int TURNS = 20;
  private static final int STAGERS = 2;
  private static final int NOTES = 20;
  private static final int BUDGETS = 20;
  private static final int WINDOWS = 20;

  /** Distinct texts get near-orthogonal vectors, so admission writes each rather than merging. */
  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var random = new SplittableRandom(text.hashCode());
          var vector = new float[32];
          for (var i = 0; i < vector.length; i++) {
            vector[i] = (float) random.nextGaussian();
          }
          return vector;
        }

        @Override
        public int dimension() {
          return 32;
        }
      };

  private static ExecutorService pool;

  @BeforeAll
  static void startPool() {
    pool = Executors.newFixedThreadPool(16);
  }

  @AfterAll
  static void stopPool() {
    pool.shutdownNow();
  }

  @Test
  void concurrentReadModifyWritesOnOneSessionLoseNothingSilently() throws Exception {
    var failed = new ArrayList<String>();
    for (var i = 0; i < ITERATIONS; i++) {
      var problems = runOnce();
      if (!problems.isEmpty()) {
        failed.add("iteration " + i + ": " + problems);
      }
    }
    System.out.println(
        "SessionWriteRaceTest: "
            + failed.size()
            + " of "
            + ITERATIONS
            + " iterations lost a write silently");
    assertThat(failed)
        .as("%d of %d iterations lost a write silently", failed.size(), ITERATIONS)
        .isEmpty();
  }

  /** What one iteration lost, as readable problems; empty when nothing was lost. */
  private static List<String> runOnce() throws Exception {
    var lines = Collections.synchronizedList(new ArrayList<AdmissionJournal.Entry>());
    var longTerm =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(32),
            null,
            RetrievalSettings.defaults().semanticOnly());
    longTerm.admissionJournal(AdmissionJournal.inMemory(lines));
    var sessions = new WorkingMemorySessions(new InMemoryDocumentStore(), longTerm);
    try {
      for (var scope : List.of(CHAT, WINDOW, PARENT, CHILD)) {
        sessions.save(WorkingMemory.create(scope, T0));
      }
      var accepted = ConcurrentHashMap.<String>newKeySet();
      var lastWindow = new AtomicReference<List<String>>(List.of());
      var lastBudget = new AtomicReference<Integer>(WorkingMemory.DEFAULT_MAX_TOKENS);
      var start = new CountDownLatch(1);
      var work = new ArrayList<Runnable>();

      // The chat session: turns, staged candidates, promotion and the server's budget save.
      for (var t = 0; t < APPENDERS; t++) {
        var appender = t;
        work.add(
            () -> {
              for (var k = 0; k < TURNS; k++) {
                sessions.append(
                    CHAT,
                    MemoryMessage.user("turn " + appender + "-" + k, NOW),
                    NOW,
                    com.integrallis.memory.api.provenance.Trust.REPORTED);
              }
            });
      }
      for (var t = 0; t < STAGERS; t++) {
        var stager = t;
        work.add(() -> stageAll(sessions, CHAT, "chat-" + stager, accepted));
      }
      work.add(() -> promoteRepeatedly(sessions, CHAT));
      work.add(
          () -> {
            for (var k = 1; k <= BUDGETS; k++) {
              var budget = 1000 + k;
              budgetSave(sessions, CHAT, budget);
              lastBudget.set(budget);
            }
          });

      // The framework session: a sliding window replaced whole, beside staging and promotion.
      work.add(
          () -> {
            var window = new ArrayList<String>();
            for (var k = 0; k < WINDOWS; k++) {
              window.add("window " + k);
              if (window.size() > 4) {
                window.remove(0);
              }
              var messages = window.stream().map(text -> MemoryMessage.user(text, NOW)).toList();
              sessions.replaceMessages(
                  WINDOW,
                  messages,
                  NOW,
                  turns -> {},
                  com.integrallis.memory.api.provenance.Trust.REPORTED,
                  m -> java.util.Map.of());
              lastWindow.set(List.copyOf(window));
            }
          });
      work.add(() -> stageAll(sessions, WINDOW, "window", accepted));
      work.add(() -> promoteRepeatedly(sessions, WINDOW));

      // A child task merging into its parent, and the parent settling, while notes arrive.
      work.add(() -> stageAll(sessions, CHILD, "child", accepted));
      work.add(() -> stageAll(sessions, PARENT, "parent", accepted));
      work.add(
          () -> {
            Thread.yield();
            sessions.moveStaged(CHILD, PARENT, NOW);
            Thread.yield();
            sessions.promote(
                PARENT,
                EMBEDDER,
                AdmissionSettings.defaults(),
                MemoryGovernor.none(),
                NOW,
                true,
                WriteAuthority.VERIFIER,
                com.integrallis.memory.api.provenance.Trust.REPORTED,
                com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                    "test: writes the engine directly"),
                java.util.Map.of());
            sessions.delete(PARENT, NOW);
          });

      var running = new ArrayList<Future<?>>();
      for (var task : work) {
        running.add(
            pool.submit(
                () -> {
                  start.await();
                  task.run();
                  return null;
                }));
      }
      start.countDown();
      for (var future : running) {
        future.get(60, TimeUnit.SECONDS);
      }

      return problems(sessions, lines, accepted, lastWindow.get(), lastBudget.get());
    } finally {
      longTerm.close();
    }
  }

  /**
   * Stages {@link #NOTES} candidates, remembering each one a call accepted. A session that is no
   * longer live refuses with {@link IllegalStateException}: refused, not lost.
   */
  private static void stageAll(
      WorkingMemorySessions sessions, MemoryScope scope, String prefix, Set<String> accepted) {
    for (var k = 0; k < NOTES; k++) {
      var id = prefix + "-" + k;
      try {
        sessions.stage(
            scope,
            MemoryRecord.create(id, scope, MemoryType.SEMANTIC, "note " + id, Map.of(), NOW),
            NOW,
            java.util.Map.of());
        accepted.add(id);
      } catch (IllegalStateException refused) {
        // The task settled or merged first; the caller was told.
      }
    }
  }

  private static void promoteRepeatedly(WorkingMemorySessions sessions, MemoryScope scope) {
    for (var k = 0; k < 5; k++) {
      Thread.yield();
      sessions.promote(
          scope,
          EMBEDDER,
          AdmissionSettings.defaults(),
          MemoryGovernor.none(),
          NOW,
          true,
          com.integrallis.memory.api.provenance.WriteAuthority.AGENT,
          com.integrallis.memory.api.provenance.Trust.REPORTED,
          com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
              "test: writes the engine directly"),
          java.util.Map.of());
    }
  }

  /** The server's budget save ({@code SessionController.append}): the session with a new budget. */
  private static void budgetSave(WorkingMemorySessions sessions, MemoryScope scope, int budget) {
    sessions.update(scope, NOW, session -> session.withMaxTokens(budget));
  }

  private static List<String> problems(
      WorkingMemorySessions sessions,
      List<AdmissionJournal.Entry> lines,
      Set<String> accepted,
      List<String> lastWindow,
      int lastBudget) {
    var problems = new ArrayList<String>();
    var journalled = new HashSet<String>();
    synchronized (lines) {
      lines.forEach(line -> journalled.add(line.recordId()));
    }
    var stillStaged = new HashSet<String>();
    for (var scope : List.of(CHAT, WINDOW, PARENT, CHILD)) {
      sessions.get(scope, NOW).ifPresent(s -> s.staged().forEach(r -> stillStaged.add(r.id())));
    }
    var lost =
        accepted.stream()
            .filter(id -> !stillStaged.contains(id) && !journalled.contains(id))
            .sorted()
            .toList();
    if (!lost.isEmpty()) {
      problems.add(lost.size() + " staged memories neither staged nor journalled " + lost);
    }

    var chat = sessions.get(CHAT, NOW).orElseThrow();
    var turns = chat.messages().stream().map(MemoryMessage::content).toList();
    var expected = new HashSet<String>();
    for (var t = 0; t < APPENDERS; t++) {
      for (var k = 0; k < TURNS; k++) {
        expected.add("turn " + t + "-" + k);
      }
    }
    if (turns.size() != expected.size() || !new HashSet<>(turns).equals(expected)) {
      problems.add("chat holds " + turns.size() + " turns, not " + expected.size());
    }
    if (chat.maxTokens() != lastBudget) {
      problems.add("chat budget " + chat.maxTokens() + ", not the last saved " + lastBudget);
    }

    var window =
        sessions.get(WINDOW, NOW).orElseThrow().messages().stream()
            .map(MemoryMessage::content)
            .toList();
    if (!window.equals(lastWindow)) {
      problems.add("window " + window + ", not the last written " + lastWindow);
    }
    return problems;
  }
}
