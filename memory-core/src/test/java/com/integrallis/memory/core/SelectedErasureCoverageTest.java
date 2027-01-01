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
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.erasure.ErasureCertificate;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.WorkingMemory;
import com.integrallis.memory.api.provenance.Authorship;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.lang.reflect.Modifier;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #460: author erasure must be exhaustive over the session store. Every kind of document the
 * sessions write is classified in {@link WorkingMemorySessions#SELECTED_ERASURE_COVERAGE}, every
 * key a working store actually holds falls under a classified kind, and every kind classified as
 * refused does refuse before mutation.
 */
class SelectedErasureCoverageTest {

  private static final char SEP = (char) 0x1F;
  private static final MemoryScope SHARED = MemoryScope.of("acme", "channel");
  private static final MemoryScope SESSION = SHARED.withSession("standup");
  private static final Instant AT = Instant.parse("2026-12-30T00:00:00Z");

  private final InMemoryDocumentStore sessionDocuments = new InMemoryDocumentStore();
  private final MemoryStore longTerm =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(16),
          null,
          RetrievalSettings.defaults().semanticOnly());
  private final WorkingMemorySessions sessions =
      new WorkingMemorySessions(sessionDocuments, longTerm);

  @AfterEach
  void close() {
    longTerm.close();
  }

  private static Set<String> declaredKinds() throws Exception {
    var kinds = new HashSet<String>();
    for (var field : WorkingMemorySessions.class.getDeclaredFields()) {
      if (Modifier.isStatic(field.getModifiers())
          && field.getType() == String.class
          && (field.getName().endsWith("_KIND") || field.getName().endsWith("_MARKER"))) {
        field.setAccessible(true);
        kinds.add((String) field.get(null));
      }
    }
    return kinds;
  }

  private void say(String author, String text) {
    sessions.append(
        SESSION,
        MemoryMessage.user(text, AT),
        AT,
        Trust.REPORTED,
        author == null ? Map.of() : Map.of(Authorship.AUTHOR, author));
  }

  private static float[] unit() {
    var vector = new float[16];
    vector[0] = 1;
    return vector;
  }

  private static ErasureCertificate.Selection nothingSelected() {
    return new ErasureCertificate.Selection("dana", Optional.empty(), Set.of());
  }

  @Test
  void everyDocumentKindTheSessionsDeclareIsClassified() throws Exception {
    assertThat(declaredKinds()).isNotEmpty();
    assertThat(WorkingMemorySessions.SELECTED_ERASURE_COVERAGE.keySet())
        .as("a new session document kind needs an author-erasure classification")
        .containsExactlyInAnyOrderElementsOf(declaredKinds());
  }

  @Test
  void everyKeyAWorkingSessionStoreHoldsHasAClassifiedKind() {
    say("dana", "Dana mentions her leave dates");
    say("tom", "Tom booked the meeting room");
    sessions.setSystemMessage(
        SESSION, MemoryMessage.of(MemoryMessage.Role.SYSTEM, "Be brief.", AT), AT, Trust.REPORTED);
    var failed = MemoryMessage.user("A turn whose call failed", AT.plusSeconds(1));
    sessions.append(
        SESSION, failed, AT.plusSeconds(1), Trust.REPORTED, Map.of(Authorship.AUTHOR, "dana"));
    sessions.markTurnFailed(SESSION, failed, AT.plusSeconds(1));
    sessions.extractAndStage(SESSION, new TurnExtractor(), AT.plusSeconds(2));
    sessions.compact(
        SESSION, (texts, instruction) -> String.join(" ", texts), 1, AT.plusSeconds(3));
    sessions.putAttachment(SESSION, "attachment body");
    var settled = SHARED.withSession("settled");
    sessions.serialized(
        settled,
        () -> {
          sessions.recordSettled(
              WorkingMemory.create(settled, AT).withData("task", "settled"),
              Duration.ofHours(1),
              java.util.Map.of());
          return null;
        });
    var kinds = WorkingMemorySessions.SELECTED_ERASURE_COVERAGE.keySet();
    var keys = sessionDocuments.keysWithPrefix("");
    assertThat(keys).isNotEmpty();
    for (var key : keys) {
      assertThat(kinds.stream().anyMatch(kind -> key.equals(kind) || key.startsWith(kind + SEP)))
          .as("stored key %s has no author-erasure classification", key.replace(SEP, '|'))
          .isTrue();
    }
  }

  @Test
  void everyRefusedKindRefusesBeforeMutation() {
    say("tom", "Tom booked the meeting room");
    assertThatCode(() -> sessions.requireSelectedErasureSupport(SHARED, nothingSelected()))
        .as("plain stamped sessions are covered")
        .doesNotThrowAnyException();
    var refused = 0;
    for (var entry : WorkingMemorySessions.SELECTED_ERASURE_COVERAGE.entrySet()) {
      if (entry.getValue() != WorkingMemorySessions.SelectedErasureCoverage.REFUSED) continue;
      refused++;
      var key = entry.getKey() + SEP + SHARED.segmentKey() + SEP + "probe";
      sessionDocuments.put(key, "opaque caller content");
      assertThatThrownBy(() -> sessions.requireSelectedErasureSupport(SHARED, nothingSelected()))
          .as("kind %s", entry.getKey())
          .isInstanceOf(UnsupportedOperationException.class);
      assertThat(sessionDocuments.get(key)).contains("opaque caller content");
      sessionDocuments.delete(key);
    }
    assertThat(refused).isPositive();
  }

  @Test
  void aKeyOfAKindNobodyClassifiedRefusesWhereverItIs() {
    say("dana", "Dana mentions her leave dates");
    for (var key :
        java.util.List.of(
            "wm-system-notes" + SEP + SHARED.segmentKey() + SEP + "standup",
            "wm-system-notes" + SEP + MemoryScope.of("acme", "elsewhere").segmentKey() + SEP + "s",
            "unclassified-kind")) {
      sessionDocuments.put(key, "Dana's words Quillmarsh562");
      assertThatThrownBy(() -> sessions.requireSelectedErasureSupport(SHARED, nothingSelected()))
          .as("unclassified key %s", key.replace(SEP, '|'))
          .isInstanceOf(UnsupportedOperationException.class)
          .hasMessageContaining("does not classify");
      assertThat(sessionDocuments.get(key)).contains("Dana's words Quillmarsh562");
      sessionDocuments.delete(key);
    }
    assertThatCode(() -> sessions.requireSelectedErasureSupport(SHARED, nothingSelected()))
        .doesNotThrowAnyException();
  }

  @Test
  void theLongTermStoresOwnKeysInASharedDocumentStoreAreNotSessionState() {
    var shared = new InMemoryDocumentStore();
    try (var engine =
        new MemoryStore(
            shared,
            new BruteForceVectorIndex(16),
            null,
            RetrievalSettings.defaults().semanticOnly())) {
      engine.remember(
          com.integrallis.memory.api.model.MemoryRecord.create(
              "r1", SHARED, "semantic", "Tom's record", Map.of(), AT),
          unit());
      var together = new WorkingMemorySessions(shared, engine);
      together.append(
          SESSION,
          MemoryMessage.user("Tom's turn", AT),
          AT,
          Trust.REPORTED,
          Map.of(Authorship.AUTHOR, "tom"));
      assertThat(shared.keysWithPrefix("memory:")).isNotEmpty();
      assertThatCode(() -> together.requireSelectedErasureSupport(SHARED, nothingSelected()))
          .doesNotThrowAnyException();
    }
  }

  @Test
  void anUnstampedUserTurnRefusesButUnstampedAssistantAndSystemTurnsDoNot() {
    say("dana", "Dana mentions her leave dates");
    sessions.append(SESSION, MemoryMessage.assistant("Noted.", AT), AT, Trust.REPORTED);
    sessions.setSystemMessage(
        SESSION, MemoryMessage.of(MemoryMessage.Role.SYSTEM, "Be brief.", AT), AT, Trust.REPORTED);
    assertThatCode(() -> sessions.requireSelectedErasureSupport(SHARED, nothingSelected()))
        .doesNotThrowAnyException();
    say(null, "Someone's unattributed words");
    assertThatThrownBy(() -> sessions.requireSelectedErasureSupport(SHARED, nothingSelected()))
        .isInstanceOf(UnsupportedOperationException.class)
        .hasMessageContaining("no author stamp");
  }

  @Test
  void authorshipMatchesExactlyNotByPrefixOrCase() {
    for (var author : java.util.List.of("dan", "dana", "DANA", "dana.x", "Dana")) {
      say(author, "words of " + author);
    }
    for (var author : java.util.List.of("dan", "dana", "DANA", "dana.x", "Dana")) {
      var memory = sessions.get(SESSION, AT).orElseThrow();
      var expected =
          memory.messages().stream()
              .filter(turn -> turn.content().equals("words of " + author))
              .map(MemoryMessage::turnId)
              .toList();
      assertThat(sessions.authoredTurns(SHARED, author))
          .as(author)
          .extracting(ErasureCertificate.SourceTurn::turnId)
          .containsExactlyElementsOf(expected);
    }
  }

  /**
   * The engine owns stamps and reply links: a caller's save can neither set nor change one, and a
   * save that drops a turn drops its stamp and link with it, so nothing names words no longer held.
   */
  @Test
  void stampsAndReplyLinksAreEngineOwnedAndLeaveWithTheirTurn() {
    say("dana", "Dana asks about leave");
    say("tom", "Tom asks about the room");
    var held = sessions.get(SESSION, AT).orElseThrow();
    var dana = held.messages().get(0).turnId();
    var tom = held.messages().get(1).turnId();
    sessions.append(
        SESSION, MemoryMessage.assistant("Leave noted", AT), AT, Trust.REPORTED, Map.of(), dana);
    var stored = sessions.get(SESSION, AT).orElseThrow();
    var answer = stored.messages().get(2).turnId();
    var authorKey = WorkingMemorySessions.TURN_AUTHOR_PREFIX + Authorship.AUTHOR + ".";
    assertThat(stored.data())
        .containsEntry(WorkingMemorySessions.REPLY_TO_PREFIX + answer, dana)
        .containsEntry(authorKey + dana, "dana");

    // A save cannot re-attribute Tom's turn, nor relink the answer to it.
    sessions.save(
        stored
            .withData(authorKey + tom, "dana")
            .withData(WorkingMemorySessions.REPLY_TO_PREFIX + answer, tom));
    var after = sessions.get(SESSION, AT).orElseThrow();
    assertThat(after.data())
        .containsEntry(authorKey + tom, "tom")
        .containsEntry(WorkingMemorySessions.REPLY_TO_PREFIX + answer, dana);

    // Dropping Dana's question and its answer drops their stamp and link.
    sessions.save(after.withMessages(java.util.List.of(after.messages().get(1))));
    var dropped = sessions.get(SESSION, AT).orElseThrow().data();
    assertThat(dropped)
        .doesNotContainKey(authorKey + dana)
        .doesNotContainKey(WorkingMemorySessions.REPLY_TO_PREFIX + answer)
        .containsEntry(authorKey + tom, "tom");
    assertThat(sessions.authoredTurns(SHARED, "dana")).isEmpty();
  }

  /**
   * The write every stamping path goes through refuses a stamp for a turn the session does not
   * hold, and a stamp that would re-attribute a stamped turn, whatever path supplied it.
   */
  @Test
  void theStampingWriteRefusesAbsentTurnsAndReattribution() {
    say("tom", "Tom booked the meeting room");
    var tom = sessions.get(SESSION, AT).orElseThrow().messages().get(0).turnId();
    var authorKey = WorkingMemorySessions.TURN_AUTHOR_PREFIX + Authorship.AUTHOR + ".";
    assertThatThrownBy(
            () ->
                sessions.serialized(
                    SESSION,
                    () ->
                        sessions.writeAuthored(
                            sessions.get(SESSION, AT).orElseThrow(),
                            Map.of(authorKey + "absent-turn", "dana"))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("not in the session");
    assertThatThrownBy(
            () ->
                sessions.serialized(
                    SESSION,
                    () ->
                        sessions.writeAuthored(
                            sessions.get(SESSION, AT).orElseThrow(),
                            Map.of(authorKey + tom, "dana"))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("already attributed");
    assertThat(sessions.authoredTurns(SHARED, "tom")).hasSize(1);
    assertThat(sessions.authoredTurns(SHARED, "dana")).isEmpty();
  }

  /** An update can stamp a turn it adds, never re-attribute one the session already held. */
  @Test
  void anUpdateCannotReattributeAStoredTurn() {
    say("tom", "Tom booked the meeting room");
    var held = sessions.get(SESSION, AT).orElseThrow().messages().getFirst().turnId();
    assertThatThrownBy(
            () ->
                sessions.update(
                    SESSION,
                    AT,
                    memory -> memory,
                    changed -> Map.of(held, Map.of(Authorship.AUTHOR, "dana"))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(sessions.authoredTurns(SHARED, "dana")).isEmpty();
    assertThat(sessions.authoredTurns(SHARED, "tom")).hasSize(1);
  }

  /**
   * #843 re-review: an update that renames a held turn (removes it and re-adds its words under a
   * new id) leaves the new turn unstamped rather than attributing those words, and an update cannot
   * stamp a turn the change does not hold, which refuses before anything is written.
   */
  @Test
  void anUpdateCannotRenameAHeldTurnOrStampAnAbsentOne() {
    say("tom", "Tom booked the meeting room");
    var before = sessions.get(SESSION, AT).orElseThrow();
    var renamed =
        new MemoryMessage(
            before.messages().get(0).role(),
            before.messages().get(0).content(),
            before.messages().get(0).createdAt().plusSeconds(1),
            before.messages().get(0).persistedAt(),
            false,
            "renamed-1");
    sessions.update(
        SESSION,
        AT,
        memory -> memory.withMessages(java.util.List.of(renamed)),
        changed -> Map.of(changed.messages().get(0).turnId(), Map.of(Authorship.AUTHOR, "dana")));
    assertThat(sessions.authoredTurns(SHARED, "dana")).isEmpty();
    assertThat(sessions.authoredTurns(SHARED, "tom")).isEmpty();
    var renamedSession = sessions.get(SESSION, AT).orElseThrow();
    assertThatThrownBy(
            () ->
                sessions.update(
                    SESSION,
                    AT,
                    memory -> memory.append(MemoryMessage.user("new words", AT)),
                    changed -> Map.of("nonexistent-turn", Map.of(Authorship.AUTHOR, "dana"))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("not in the session");
    assertThat(sessions.get(SESSION, AT).orElseThrow().messages())
        .isEqualTo(renamedSession.messages());
  }

  /**
   * #843 rr4: a window that does not continue what is stored, re-sending a turn compaction folded
   * (it no longer shows in the transcript), is left unstamped rather than attributed to the speaker
   * now configured; and the turns it re-sends from the transcript are left unstamped too.
   */
  @Test
  void aWindowReSendingFoldedOrStoredTurnsIsNotStampedWithTheCurrentSpeaker() {
    say("dana", "Dana's private words");
    say("dana", "Dana's second words");
    say("tom", "Tom's words");
    // Over budget and consumed, as compaction requires: it folds the older turns into a summary.
    sessions.update(
        SESSION, AT.plusSeconds(1), memory -> memory.withMaxTokens(10).withMessagesPersisted(AT));
    sessions.compact(
        SESSION, (texts, instruction) -> String.join(" ", texts), 1, AT.plusSeconds(2));
    assertThat(sessions.get(SESSION, AT.plusSeconds(2)).orElseThrow().summary()).isPresent();
    var asTom = Map.of(Authorship.AUTHOR, "tom");
    // The window does not continue what is stored (it starts with a turn that is not there), and
    // its tail after the turn it shares re-sends a folded turn: compaction having folded turns,
    // none of the window is stamped.
    sessions.extendWindow(
        SESSION,
        java.util.List.of(
            MemoryMessage.user("Unseen opening turn", AT.plusSeconds(3)),
            MemoryMessage.user("Tom's words", AT.plusSeconds(3)),
            MemoryMessage.user("Dana's private words", AT.plusSeconds(3)),
            MemoryMessage.user("Tom's new words", AT.plusSeconds(3))),
        AT.plusSeconds(3),
        fresh -> {},
        Trust.REPORTED,
        message -> asTom);
    var memory = sessions.get(SESSION, AT.plusSeconds(3)).orElseThrow();
    var stamp = WorkingMemorySessions.TURN_AUTHOR_PREFIX + Authorship.AUTHOR + ".";
    for (var turn : memory.messages()) {
      if (turn.content().equals("Dana's private words")
          || turn.content().equals("Tom's new words")
          || turn.content().equals("Unseen opening turn")) {
        assertThat(memory.data()).as(turn.content()).doesNotContainKey(stamp + turn.turnId());
      }
    }
  }

  /**
   * #460: every kind of session data is classified for author erasure, exhaustively. The engine's
   * own keys and an adapter's registered turn data for a held turn are covered; a caller-written
   * summary, a key nothing classifies, and turn data whose turn is not held each refuse, naming
   * why, before anything is mutated.
   */
  @Test
  void sessionDataIsCoveredOnlyWhenItsTurnIsHeldAndOtherwiseRefusesWithItsReason() {
    sessions.registerTurnData("adapter.part:");
    say("dana", "Dana's words");
    var held = sessions.get(SESSION, AT).orElseThrow();
    var turn = held.messages().get(0).turnId();

    sessions.save(held.withData("adapter.part:" + turn, "{\"image\":\"...\"}"));
    assertThatCode(() -> sessions.requireSelectedErasureSupport(SHARED, nothingSelected()))
        .as("registered turn data of a held turn")
        .doesNotThrowAnyException();

    for (var refused :
        java.util.List
            .<java.util.Map.Entry<java.util.function.UnaryOperator<WorkingMemory>, String>>of(
                Map.entry(
                    memory -> memory.withSummary("A summary the caller wrote"), "caller-written"),
                Map.entry(
                    memory -> memory.withData("app.note", "Dana's private note"),
                    "does not classify"),
                Map.entry(
                    memory -> memory.withData("adapter.part:not-a-held-turn", "{}"),
                    "does not classify"))) {
      var base = sessions.get(SESSION, AT).orElseThrow();
      sessions.save(refused.getKey().apply(base));
      assertThatThrownBy(() -> sessions.requireSelectedErasureSupport(SHARED, nothingSelected()))
          .isInstanceOf(UnsupportedOperationException.class)
          .hasMessageContaining(refused.getValue());
      sessions.save(base);
    }
  }

  @Test
  void authoredTurnsNameExactlyTheAuthorsStampedTurns() {
    say("dana", "Dana mentions her leave dates");
    say("tom", "Tom booked the meeting room");
    say(null, "An unattributed turn");
    say("dana", "Dana's second turn");
    var memory = sessions.get(SESSION, AT).orElseThrow();
    var danas =
        memory.messages().stream()
            .filter(turn -> turn.content().startsWith("Dana"))
            .map(MemoryMessage::turnId)
            .toList();
    assertThat(sessions.authoredTurns(SHARED, "dana"))
        .extracting(ErasureCertificate.SourceTurn::turnId)
        .containsExactlyInAnyOrderElementsOf(danas);
    assertThat(sessions.authoredTurns(SHARED, "dana"))
        .allSatisfy(turn -> assertThat(turn.sessionId()).isEqualTo("standup"));
    assertThat(sessions.authoredTurns(SHARED, "nobody")).isEmpty();
  }
}
