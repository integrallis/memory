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

import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.WorkingMemory;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Every way a turn or a staged memory enters the sessions tier passes the installed {@link
 * WorkingMemorySessions.TurnRedactor} (#463). The conformance half enumerates the public methods
 * that take a turn, a list of turns, a staged memory or a whole session, and fails on one that is
 * not listed here as applying it, so a new entry point cannot skip redaction silently. The
 * behaviour half drives each write path with a real redactor that replaces the word {@code hunter2}
 * and counts what it replaced.
 */
class SessionTurnRedactionConformanceTest {

  /** Public methods that apply the redactor to what they are given (name/arity). */
  private static final Set<String> APPLY =
      Set.of(
          "append/4",
          "append/5",
          "append/6",
          "append/7",
          "appendTurn/3",
          "appendTurn/4",
          "appendTurn/6",
          "setSystemMessage/4",
          "hideTurns/4",
          "unmarkTurnFailed/3",
          "showTurn/3",
          "markTurnFailed/3",
          "recordExchange/6",
          "save/1",
          "replaceMessages/6",
          "saveWindowChange/7",
          "extendWindow/6",
          "stage/4");

  /** Public methods that take such a value but store no text of the caller's, with why. */
  private static final Map<String, String> EXEMPT =
      Map.of("recordSettled/3", "refuses a session holding any message or staged memory");

  private static boolean takesTurnsOrStaged(java.lang.reflect.Method method) {
    for (var type : method.getGenericParameterTypes()) {
      if (type == MemoryMessage.class
          || type == MemoryRecord.class
          || type == WorkingMemory.class) {
        return true;
      }
      if (type instanceof ParameterizedType generic
          && java.util.Collection.class.isAssignableFrom((Class<?>) generic.getRawType())
          && Arrays.asList(generic.getActualTypeArguments()).contains(MemoryMessage.class)) {
        return true;
      }
    }
    return false;
  }

  @Test
  void everyPublicEntryPointForTurnsOrStagedMemoriesAppliesTheRedactor() {
    var found = new TreeSet<String>();
    for (var method : WorkingMemorySessions.class.getDeclaredMethods()) {
      if (Modifier.isPublic(method.getModifiers())
          && !method.isSynthetic()
          && takesTurnsOrStaged(method)) {
        found.add(method.getName() + "/" + method.getParameterCount());
      }
    }
    var expected = new TreeSet<String>(APPLY);
    expected.addAll(EXEMPT.keySet());
    assertThat(found)
        .as("a public method taking turns or staged memories is neither redacting nor exempt")
        .isEqualTo(expected);
  }

  private static final MemoryScope SESSION = MemoryScope.of("acme", "jordan").withSession("s-1");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  private final AtomicInteger counted = new AtomicInteger();
  private final MemoryStore longTerm =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(3),
          null,
          RetrievalSettings.defaults().semanticOnly());
  private final WorkingMemorySessions sessions = sessions();

  private WorkingMemorySessions sessions() {
    var made = new WorkingMemorySessions(new InMemoryDocumentStore(), longTerm);
    made.turnRedactor(
        new WorkingMemorySessions.TurnRedactor() {
          @Override
          public Redacted redact(String text) {
            var count = text.split("hunter2", -1).length - 1;
            return new Redacted(text.replace("hunter2", "[REDACTED:secret]"), count);
          }

          @Override
          public void counted(int secrets) {
            counted.addAndGet(secrets);
          }
        });
    return made;
  }

  @AfterEach
  void tearDown() {
    longTerm.close();
  }

  private List<String> stored() {
    return sessions.get(SESSION, T0).orElseThrow().messages().stream()
        .map(MemoryMessage::content)
        .toList();
  }

  @Test
  void appendAppendTurnSystemAndExchangeStoreRedactedText() {
    sessions.append(
        SESSION,
        MemoryMessage.user("a hunter2", T0),
        T0,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    var turn = sessions.appendTurn(SESSION, MemoryMessage.user("b hunter2", T0), T0);
    sessions.setSystemMessage(
        SESSION,
        MemoryMessage.of(MemoryMessage.Role.SYSTEM, "c hunter2", T0),
        T0,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    sessions.recordExchange(
        SESSION,
        MemoryMessage.user("d hunter2", T0.plusSeconds(1)),
        MemoryMessage.assistant("e hunter2", T0.plusSeconds(2)),
        T0,
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        java.util.Map.of());

    assertThat(turn.content()).isEqualTo("b [REDACTED:secret]");
    assertThat(String.join("|", stored())).doesNotContain("hunter2");
    assertThat(counted).hasValue(5);
  }

  @Test
  void windowSavesRedactAndCountOnlyTheTurnsTheyAdd() {
    var first = MemoryMessage.user("a hunter2", T0);
    sessions.replaceMessages(
        SESSION,
        List.of(first),
        T0,
        turns -> {},
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        m -> java.util.Map.of());
    sessions.replaceMessages(
        SESSION,
        List.of(first, MemoryMessage.assistant("b hunter2", T0.plusSeconds(1))),
        T0,
        turns -> {},
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        m -> java.util.Map.of());
    sessions.saveWindowChange(
        SESSION,
        List.of(),
        List.of(MemoryMessage.user("c hunter2", T0.plusSeconds(2))),
        T0,
        f -> {},
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        m -> java.util.Map.of());
    sessions.extendWindow(
        SESSION,
        List.of(
            MemoryMessage.user("a hunter2", T0),
            MemoryMessage.assistant("b hunter2", T0.plusSeconds(1)),
            MemoryMessage.user("c hunter2", T0.plusSeconds(2)),
            MemoryMessage.assistant("d hunter2", T0.plusSeconds(3))),
        T0,
        f -> {},
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        m -> java.util.Map.of());

    assertThat(stored())
        .containsExactly(
            "a [REDACTED:secret]",
            "b [REDACTED:secret]",
            "c [REDACTED:secret]",
            "d [REDACTED:secret]");
    assertThat(counted).hasValue(4);
  }

  @Test
  void aTurnNamedByItsUnredactedWordsIsFoundAndNotCounted() {
    var turn = MemoryMessage.user("a hunter2", T0);
    sessions.append(SESSION, turn, T0, com.integrallis.memory.api.provenance.Trust.REPORTED);

    assertThat(sessions.markTurnFailed(SESSION, turn, T0)).isTrue();
    assertThat(sessions.unmarkTurnFailed(SESSION, turn, T0)).isTrue();
    assertThat(sessions.hideTurns(SESSION, List.of(turn), false, T0)).isEqualTo(1);
    assertThat(sessions.showTurn(SESSION, turn, T0)).isTrue();
    assertThat(counted).hasValue(1);
  }

  @Test
  void aSavedSessionAndAStagedMemoryAreRedacted() {
    sessions.save(WorkingMemory.create(SESSION, T0).append(MemoryMessage.user("a hunter2", T0)));
    var staged =
        sessions.stage(
            SESSION,
            MemoryRecord.create("m1", SESSION, "semantic", "b hunter2", Map.of(), T0),
            T0,
            java.util.Map.of());

    assertThat(stored()).containsExactly("a [REDACTED:secret]");
    assertThat(staged.staged())
        .extracting(MemoryRecord::content)
        .containsExactly("b [REDACTED:secret]");
    assertThat(counted).hasValue(2);
  }

  /**
   * Review of #591: save redacted the session's turns only. Its summary, its data and its staged
   * memories (their text and every metadata value) are stored too, so each is redacted.
   */
  @Test
  void aSavedSessionsSummaryDataAndStagedMemoriesAreRedacted() {
    var staged =
        MemoryRecord.create(
            "m1", SESSION, "semantic", "a hunter2", Map.of("topics", "ops,hunter2"), T0);
    sessions.save(
        WorkingMemory.create(SESSION, T0)
            .withSummary("summary hunter2")
            .withData("note", "data hunter2")
            .stage(staged));

    var stored = sessions.get(SESSION, T0).orElseThrow();
    assertThat(stored.summary()).contains("summary [REDACTED:secret]");
    assertThat(stored.data()).containsEntry("note", "data [REDACTED:secret]");
    assertThat(stored.staged())
        .singleElement()
        .satisfies(
            record -> {
              assertThat(record.content()).isEqualTo("a [REDACTED:secret]");
              assertThat(record.metadata()).containsEntry("topics", "ops,[REDACTED:secret]");
            });
    assertThat(counted).hasValue(4);
  }
}
