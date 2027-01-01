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

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.extraction.ExtractedMemory;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.model.WorkingMemory;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The session store for working memory, and the promotion boundary into long-term memory.
 *
 * <p>Promotion is deliberately routed through admission rather than written directly: the base
 * system promoted by blind store, so a staged duplicate landed twice and a staged contradiction
 * silently coexisted with what it contradicted. Here a promoted memory meets the same dedup and
 * contradiction discipline as any other write, and the result reports what actually happened.
 */
class WorkingMemorySessionsTest {

  private static final MemoryScope SESSION = MemoryScope.of("acme", "jordan").withSession("s-1");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-03-01T00:30:00Z");

  /** Deterministic toy embedder: direction from the first letter, no model needed. */
  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[3];
          vector[Math.floorMod(text.isEmpty() ? 0 : text.charAt(0), 3)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 3;
        }
      };

  private MemoryStore longTerm;
  private WorkingMemorySessions sessions;

  @BeforeEach
  void setUp() {
    longTerm =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            null,
            RetrievalSettings.defaults().semanticOnly());
    sessions = new WorkingMemorySessions(new InMemoryDocumentStore(), longTerm);
  }

  @AfterEach
  void tearDown() {
    longTerm.close();
  }

  private MemoryRecord staged(String id, String content, Map<String, String> metadata) {
    return MemoryRecord.create(id, SESSION, MemoryType.SEMANTIC, content, Map.copyOf(metadata), T0);
  }

  @Test
  void savedWorkingMemorySurvivesARoundTripWithEverythingItHolds() {
    var memory =
        WorkingMemory.create(SESSION, T0)
            .append(MemoryMessage.user("hello", T0))
            .append(MemoryMessage.assistant("hi there", T0))
            .withSummary("gregreetings exchanged")
            .withData("mood", "friendly")
            .stage(staged("m1", "Jordan says hello a lot.", Map.of()));
    sessions.save(memory);

    var loaded = sessions.get(SESSION, T1).orElseThrow();
    assertThat(loaded.messages()).hasSize(2);
    assertThat(loaded.messages().getFirst().content()).isEqualTo("hello");
    assertThat(loaded.summary()).contains("gregreetings exchanged");
    assertThat(loaded.data()).containsEntry("mood", "friendly");
    assertThat(loaded.staged()).hasSize(1);
    assertThat(loaded.staged().getFirst().content()).isEqualTo("Jordan says hello a lot.");
  }

  @Test
  void aMissingSessionIsEmptyAndAnExpiredOneReadsAsAbsent() {
    assertThat(sessions.get(SESSION, T0)).isEmpty();

    sessions.save(WorkingMemory.create(SESSION, T0));
    assertThat(sessions.get(SESSION, T0.plus(Duration.ofHours(2)))).isEmpty();
  }

  @Test
  void sessionsAreListedWithinTheirSegment() {
    sessions.save(WorkingMemory.create(SESSION, T0));
    sessions.save(WorkingMemory.create(MemoryScope.of("acme", "jordan").withSession("s-2"), T0));
    sessions.save(WorkingMemory.create(MemoryScope.of("globex", "kim").withSession("s-9"), T0));

    assertThat(sessions.listSessions(MemoryScope.of("acme", "jordan")))
        .containsExactlyInAnyOrder("s-1", "s-2");
  }

  @Test
  void deleteRemovesTheSession() {
    sessions.save(WorkingMemory.create(SESSION, T0));
    sessions.delete(SESSION, T0);
    assertThat(sessions.get(SESSION, T0)).isEmpty();
  }

  // --- promotion ------------------------------------------------------------

  @Test
  void promotionCategorizesStagedMemoriesAndAdmitsThemToLongTerm() {
    var memory =
        WorkingMemory.create(SESSION, T0)
            .stage(staged("fact", "Jordan prefers email.", Map.of()))
            // Staged as an entity mention carrying an event date: explicit semantic/episodic
            // types are kept as-is, so the eventDate rule is exercised by a record that is
            // neither — exactly the base system's categorization contract.
            .stage(
                MemoryRecord.create(
                    "event",
                    SESSION,
                    MemoryType.ENTITY,
                    "Jordan attended the launch.",
                    Map.of("eventDate", "2026-02-01"),
                    T0));
    sessions.save(memory);

    // Semantic dedup off: this test is about categorization, and the toy embedder cannot
    // produce vectors distinct enough to keep two novel memories from looking alike.
    var result =
        sessions.promote(
            SESSION,
            EMBEDDER,
            AdmissionSettings.defaults().withoutSemanticDedup(),
            MemoryGovernor.none(),
            T1,
            true,
            com.integrallis.memory.api.provenance.WriteAuthority.AGENT,
            com.integrallis.memory.api.provenance.Trust.REPORTED,
            com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                "test: writes the engine directly"),
            java.util.Map.of());

    assertThat(result.admitted()).isEqualTo(2);
    assertThat(result.byTypeId())
        .containsEntry(MemoryType.SEMANTIC.id(), 1)
        .containsEntry(MemoryType.EPISODIC.id(), 1);
    assertThat(longTerm.get(SESSION, "fact").orElseThrow().typeId())
        .isEqualTo(MemoryType.SEMANTIC.id());
    assertThat(longTerm.get(SESSION, "event").orElseThrow().typeId())
        .isEqualTo(MemoryType.EPISODIC.id());
    // clearAfterPromotion: the staging area is empty, the transcript untouched.
    assertThat(sessions.get(SESSION, T1).orElseThrow().staged()).isEmpty();
  }

  @Test
  void promotionReportsDuplicatesInsteadOfStoringThemTwice() {
    longTerm.remember(staged("existing", "Jordan prefers email.", Map.of()), EMBEDDER.embed("J"));
    sessions.save(
        WorkingMemory.create(SESSION, T0).stage(staged("copy", "Jordan prefers email.", Map.of())));

    var result =
        sessions.promote(
            SESSION,
            EMBEDDER,
            AdmissionSettings.defaults(),
            MemoryGovernor.none(),
            T1,
            true,
            com.integrallis.memory.api.provenance.WriteAuthority.AGENT,
            com.integrallis.memory.api.provenance.Trust.REPORTED,
            com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                "test: writes the engine directly"),
            java.util.Map.of());

    assertThat(result.admitted()).isZero();
    assertThat(result.duplicates()).isEqualTo(1);
    assertThat(longTerm.get(SESSION, "copy")).isEmpty();
  }

  @Test
  void promotionSurfacesContradictionsThroughTheSamePipelineAsAnyWrite() {
    var key = Map.of("subject", "jordan", "predicate", "contact-preference");
    longTerm.remember(staged("old", "Jordan prefers email.", key), EMBEDDER.embed("J"));
    sessions.save(
        WorkingMemory.create(SESSION, T0).stage(staged("new", "Jordan prefers phone.", key)));

    var result =
        sessions.promote(
            SESSION,
            EMBEDDER,
            AdmissionSettings.defaults(),
            MemoryGovernor.none(),
            T1,
            true,
            com.integrallis.memory.api.provenance.WriteAuthority.AGENT,
            com.integrallis.memory.api.provenance.Trust.REPORTED,
            com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                "test: writes the engine directly"),
            java.util.Map.of());

    assertThat(result.contradictions()).isEqualTo(1);
    assertThat(longTerm.get(SESSION, "old").orElseThrow().validity().isValidAt(T1)).isFalse();
    assertThat(longTerm.get(SESSION, "new")).isPresent();
  }

  @Test
  void promotingWithoutClearingKeepsTheStagingArea() {
    sessions.save(
        WorkingMemory.create(SESSION, T0).stage(staged("fact", "Jordan prefers email.", Map.of())));

    sessions.promote(
        SESSION,
        EMBEDDER,
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T1,
        false,
        com.integrallis.memory.api.provenance.WriteAuthority.AGENT,
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"),
        java.util.Map.of());

    assertThat(sessions.get(SESSION, T1).orElseThrow().staged()).hasSize(1);
  }

  record Outer(Inner inner) {}

  record Inner(String name) {}

  /**
   * #349 review r9 (P5): an adapter's {@code create} runs outside any map lock, so it may itself
   * ask for another extension (the old {@code computeIfAbsent} threw "Recursive update"), and the
   * instance answered is the one kept.
   */
  @Test
  void anExtensionMayCreateAnotherExtension() {
    var outer =
        sessions.extension(
            Outer.class, () -> new Outer(sessions.extension(Inner.class, () -> new Inner("i"))));

    assertThat(outer.inner().name()).isEqualTo("i");
    assertThat(sessions.extension(Outer.class, () -> new Outer(null))).isSameAs(outer);
    assertThat(sessions.extension(Inner.class, () -> new Inner("other"))).isSameAs(outer.inner());
  }

  /**
   * #349 review r10: one gate whose {@code beforePass} throws (an Error included) cannot abort the
   * extraction pass; its {@code eligible} and every other gate still decide per turn.
   */
  @Test
  void aGateWhoseBeforePassThrowsDoesNotAbortThePass() {
    sessions.append(
        SESSION,
        MemoryMessage.user("Jordan prefers email.", T0),
        T0,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    sessions.addExtractionGate(
        new WorkingMemorySessions.ExtractionGate() {
          @Override
          public void beforePass(MemoryScope session) {
            throw new NoClassDefFoundError("simulated: third-party gate broken");
          }

          @Override
          public boolean eligible(MemoryScope session, MemoryMessage turn) {
            return true;
          }
        });
    var offered = new java.util.ArrayList<String>();

    sessions.extractAndStage(
        SESSION,
        (messages, now) -> {
          messages.forEach(m -> offered.add(m.content()));
          return java.util.List.of();
        },
        T1);

    assertThat(offered).containsExactly("Jordan prefers email.");
  }

  /**
   * #507 review B1: a saved window's message with the words of a failed (or hidden) turn is a new
   * turn. The failed turn is never in a framework's window, so it cannot be the message the window
   * carries; matching it lost the answered retry of a failed question.
   */
  @Test
  void aWindowMessageWithAFailedTurnsWordsIsANewTurn() {
    var question = MemoryMessage.user("Where is the spare key?", T0);
    sessions.replaceMessages(
        SESSION,
        java.util.List.of(question),
        T0,
        turns -> {},
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        m -> java.util.Map.of());
    var stored = sessions.get(SESSION, T0).orElseThrow().messages().getFirst();
    sessions.markTurnFailed(SESSION, stored, T0);

    var retried = MemoryMessage.user("Where is the spare key?", T1);
    var handed = new java.util.ArrayList<MemoryMessage>();
    sessions.replaceMessages(
        SESSION,
        java.util.List.of(retried),
        T1,
        handed::addAll,
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        m -> java.util.Map.of());

    var transcript = sessions.get(SESSION, T1).orElseThrow().messages();
    assertThat(transcript)
        .extracting(m -> m.content() + (m.isFailed() ? " [failed]" : ""))
        .containsExactly("Where is the spare key? [failed]", "Where is the spare key?");
    assertThat(handed).extracting(MemoryMessage::isFailed).containsExactly(false);
  }

  /**
   * #510: a failed turn keeps its place in the transcript when a saved window carries turns with
   * the same {@code createdAt} after it (a fixed clock, or two saves in one instant). It was put
   * after them, because it was placed by a strict time comparison rather than by position.
   */
  @Test
  void aFailedTurnKeepsItsPlaceAmongTurnsWithTheSameCreatedAt() {
    var question = MemoryMessage.user("Where do I keep the spare key?", T0);
    sessions.replaceMessages(
        SESSION,
        java.util.List.of(question),
        T0,
        turns -> {},
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        m -> java.util.Map.of());
    var stored = sessions.get(SESSION, T0).orElseThrow().messages().getFirst();
    sessions.markTurnFailed(SESSION, stored, T0);

    sessions.replaceMessages(
        SESSION,
        java.util.List.of(
            MemoryMessage.user("When is the partner call?", T0),
            MemoryMessage.assistant("Thursday at ten.", T0)),
        T0,
        turns -> {},
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        m -> java.util.Map.of());
    // A later save of the same window must not move it either.
    sessions.replaceMessages(
        SESSION,
        java.util.List.of(
            MemoryMessage.user("When is the partner call?", T0),
            MemoryMessage.assistant("Thursday at ten.", T0),
            MemoryMessage.user("And the venue?", T0)),
        T0,
        turns -> {},
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        m -> java.util.Map.of());

    assertThat(sessions.get(SESSION, T0).orElseThrow().messages())
        .extracting(m -> m.role() + " " + m.content() + (m.isFailed() ? " [failed]" : ""))
        .containsExactly(
            "USER Where do I keep the spare key? [failed]",
            "USER When is the partner call?",
            "ASSISTANT Thursday at ten.",
            "USER And the venue?");
  }

  /**
   * #510: a failed turn between two stored turns stays between them when a window with equal {@code
   * createdAt} values is saved again, and stays after its predecessor once the turn before that
   * predecessor leaves the window.
   */
  @Test
  void aFailedTurnStaysAfterTheTurnItFollowed() {
    sessions.replaceMessages(
        SESSION,
        java.util.List.of(
            MemoryMessage.user("First question?", T0), MemoryMessage.assistant("First.", T0)),
        T0,
        turns -> {},
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        m -> java.util.Map.of());
    sessions.replaceMessages(
        SESSION,
        java.util.List.of(
            MemoryMessage.user("First question?", T0),
            MemoryMessage.assistant("First.", T0),
            MemoryMessage.user("Second question?", T0)),
        T0,
        turns -> {},
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        m -> java.util.Map.of());
    var second = sessions.get(SESSION, T0).orElseThrow().messages().get(2);
    sessions.markTurnFailed(SESSION, second, T0);

    // The window slides: the first question leaves, a third question and answer arrive.
    sessions.replaceMessages(
        SESSION,
        java.util.List.of(
            MemoryMessage.assistant("First.", T0),
            MemoryMessage.user("Third question?", T0),
            MemoryMessage.assistant("Third.", T0)),
        T0,
        turns -> {},
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        m -> java.util.Map.of());

    assertThat(sessions.get(SESSION, T0).orElseThrow().messages())
        .extracting(m -> m.content() + (m.isFailed() ? " [failed]" : ""))
        .containsExactly("First.", "Second question? [failed]", "Third question?", "Third.");
  }

  /**
   * #524: a window that continues the stored conversation (its turns, failed ones and system
   * messages aside, are position by position the window's first turns, and the window has more)
   * appends only the rest; a window equal to the stored conversation, or sharing some of its words
   * elsewhere, is appended whole (#539 review). Nothing is evicted, and a failed turn is never
   * taken for a window message.
   */
  @Test
  void anExtendedWindowAppendsOnlyWhatContinuesTheStoredConversation() {
    sessions.replaceMessages(
        SESSION,
        java.util.List.of(
            MemoryMessage.of(MemoryMessage.Role.SYSTEM, "be brief", T0),
            MemoryMessage.user("q0", T0),
            MemoryMessage.user("q1", T0),
            MemoryMessage.assistant("a1", T0)),
        T0,
        turns -> {},
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        m -> java.util.Map.of());
    var q0 = sessions.get(SESSION, T0).orElseThrow().messages().get(1);
    sessions.markTurnFailed(SESSION, q0, T0);
    var before = sessions.get(SESSION, T0).orElseThrow().messages();

    var handed = new java.util.ArrayList<MemoryMessage>();
    sessions.extendWindow(
        SESSION,
        java.util.List.of(
            MemoryMessage.of(MemoryMessage.Role.SYSTEM, "be brief", T1),
            MemoryMessage.user("q1", T1),
            MemoryMessage.assistant("a1", T1),
            MemoryMessage.user("q2", T1)),
        T1,
        handed::addAll,
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        m -> java.util.Map.of());
    var extended = sessions.get(SESSION, T1).orElseThrow().messages();
    assertThat(extended)
        .extracting(m -> m.content() + (m.isFailed() ? " [failed]" : ""))
        .containsExactly("be brief", "q0 [failed]", "q1", "a1", "q2");
    assertThat(extended.subList(0, 4)).isEqualTo(before);
    assertThat(handed).extracting(MemoryMessage::content).containsExactly("q2");

    // The same words again: not a continuation of [q1, a1, q2], so a second exchange.
    sessions.extendWindow(
        SESSION,
        java.util.List.of(
            MemoryMessage.user("q1", T1),
            MemoryMessage.assistant("a1", T1),
            MemoryMessage.user("q2", T1)),
        T1,
        fresh -> {},
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        m -> java.util.Map.of());
    assertThat(sessions.get(SESSION, T1).orElseThrow().messages())
        .extracting(MemoryMessage::content)
        .containsExactly("be brief", "q0", "q1", "a1", "q2", "q1", "a1", "q2");

    // Words shared out of position are not matched either.
    sessions.extendWindow(
        SESSION,
        java.util.List.of(MemoryMessage.assistant("a1", T1), MemoryMessage.user("q3", T1)),
        T1,
        fresh -> {},
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        m -> java.util.Map.of());
    assertThat(sessions.get(SESSION, T1).orElseThrow().messages())
        .extracting(MemoryMessage::content)
        .endsWith("q2", "a1", "q3");
  }

  /**
   * #539 re-review: system messages in a window saved after an empty read follow LangChain4j's own
   * rule ({@code MessageWindowChatMemory} adds a system message only when it differs from the one
   * stored, and then in its place). A system message equal to a stored one is that one, never
   * stored twice; a window that continues the stored conversation with another system message
   * replaces the stored one; and a window that does not continue it leaves the stored one where it
   * is.
   */
  @Test
  void anExtendedWindowsSystemMessageFollowsTheFrameworksRule() {
    var sys1 = MemoryMessage.of(MemoryMessage.Role.SYSTEM, "sys1", T0);
    sessions.extendWindow(
        SESSION,
        java.util.List.of(sys1),
        T0,
        fresh -> {},
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        m -> java.util.Map.of());
    sessions.extendWindow(
        SESSION,
        java.util.List.of(MemoryMessage.of(MemoryMessage.Role.SYSTEM, "sys1", T1)),
        T1,
        fresh -> {},
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        m -> java.util.Map.of());
    assertThat(sessions.get(SESSION, T1).orElseThrow().messages())
        .extracting(MemoryMessage::content)
        .containsExactly("sys1");

    sessions.extendWindow(
        SESSION,
        java.util.List.of(
            MemoryMessage.of(MemoryMessage.Role.SYSTEM, "sys1", T1),
            MemoryMessage.user("q1", T1),
            MemoryMessage.assistant("a1", T1)),
        T1,
        fresh -> {},
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        m -> java.util.Map.of());
    var handed = new java.util.ArrayList<MemoryMessage>();
    sessions.extendWindow(
        SESSION,
        java.util.List.of(
            MemoryMessage.of(MemoryMessage.Role.SYSTEM, "sys2", T1),
            MemoryMessage.user("q1", T1),
            MemoryMessage.assistant("a1", T1),
            MemoryMessage.user("q2", T1)),
        T1,
        handed::addAll,
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        m -> java.util.Map.of());
    assertThat(sessions.get(SESSION, T1).orElseThrow().messages())
        .extracting(MemoryMessage::content)
        .containsExactly("sys2", "q1", "a1", "q2");
    assertThat(handed).extracting(MemoryMessage::content).containsExactly("sys2", "q2");

    sessions.extendWindow(
        SESSION,
        java.util.List.of(
            MemoryMessage.of(MemoryMessage.Role.SYSTEM, "sys3", T1),
            MemoryMessage.user("other", T1)),
        T1,
        fresh -> {},
        com.integrallis.memory.api.provenance.Trust.REPORTED,
        m -> java.util.Map.of());
    assertThat(sessions.get(SESSION, T1).orElseThrow().messages())
        .extracting(MemoryMessage::content)
        .containsExactly("sys3", "sys2", "q1", "a1", "q2", "other");
  }

  /** #278: a promoted record carries the turn ids it was extracted from, so provenance survives. */
  @Test
  void promotionPreservesSourceTurnIdsAsDerivedFrom() {
    sessions.append(
        SESSION,
        MemoryMessage.user("Jordan prefers email.", T0),
        T0,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    sessions.extractAndStage(
        SESSION,
        (messages, now) -> java.util.List.of(ExtractedMemory.semantic("Jordan prefers email.")),
        T1);

    var result =
        sessions.promote(
            SESSION,
            EMBEDDER,
            AdmissionSettings.defaults(),
            MemoryGovernor.none(),
            T1,
            true,
            com.integrallis.memory.api.provenance.WriteAuthority.AGENT,
            com.integrallis.memory.api.provenance.Trust.REPORTED,
            com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                "test: writes the engine directly"),
            java.util.Map.of());

    assertThat(result.admitted()).isEqualTo(1);
    var stored =
        longTerm.recall(
            SESSION,
            EMBEDDER.embed("Jordan prefers email."),
            1,
            com.integrallis.memory.api.query.MemoryFilter.any(),
            T1);
    assertThat(stored).hasSize(1);
    var promoted = stored.getFirst();
    var turnId = sessions.get(SESSION, T1).orElseThrow().messages().getFirst().turnId();
    assertThat(promoted.metadata())
        .containsEntry(com.integrallis.memory.api.model.Derivation.DERIVED_FROM_KEY, turnId);
  }

  /**
   * #278: forgetting the source turn reaches the fact promoted from it. Under {@code
   * retire-exclusive} the fact, with no other turn behind it, is retired with {@code
   * SOURCE_RETIRED} naming the turn, and stops being recalled.
   */
  @Test
  void forgettingATurnCascadesToTheFactDerivedFromIt() {
    longTerm.derivedSourcePolicy(
        com.integrallis.memory.api.model.DerivedSourcePolicy.RETIRE_EXCLUSIVE);
    sessions.append(
        SESSION,
        MemoryMessage.user("Jordan prefers email.", T0),
        T0,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    sessions.extractAndStage(
        SESSION,
        (messages, now) -> java.util.List.of(ExtractedMemory.semantic("Jordan prefers email.")),
        T1);
    var promoted =
        sessions.promote(
            SESSION,
            EMBEDDER,
            AdmissionSettings.defaults(),
            MemoryGovernor.none(),
            T1,
            true,
            com.integrallis.memory.api.provenance.WriteAuthority.AGENT,
            com.integrallis.memory.api.provenance.Trust.REPORTED,
            com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                "test: writes the engine directly"),
            java.util.Map.of());
    assertThat(promoted.admitted()).isEqualTo(1);
    var fact =
        longTerm
            .recall(
                SESSION,
                EMBEDDER.embed("Jordan prefers email."),
                1,
                com.integrallis.memory.api.query.MemoryFilter.any(),
                T1)
            .getFirst();
    var turnId = sessions.get(SESSION, T1).orElseThrow().messages().getFirst().turnId();
    assertThat(com.integrallis.memory.api.model.Derivation.sourceIdsOf(fact))
        .containsExactly(turnId);

    var forgotten = sessions.forgetTurn(SESSION, turnId, java.util.Optional.empty(), T1);

    assertThat(forgotten.found()).isTrue();
    assertThat(forgotten.retired()).containsExactly(fact.id());
    var after = longTerm.get(SESSION, fact.id()).orElseThrow();
    assertThat(after.validity().isOpenValidity()).isFalse();
    assertThat(after.validity().invalidations())
        .anySatisfy(
            claim -> {
              assertThat(claim.reason())
                  .isEqualTo(com.integrallis.memory.api.temporal.InvalidationReason.SOURCE_RETIRED);
              assertThat(claim.provenanceRef()).contains(turnId);
            });
    assertThat(
            longTerm.recall(
                SESSION,
                EMBEDDER.embed("Jordan prefers email."),
                5,
                com.integrallis.memory.api.query.MemoryFilter.any(),
                T1))
        .extracting(MemoryRecord::id)
        .doesNotContain(fact.id());
  }

  /** A {@code create} that throws leaves nothing behind: the next call creates it. */
  @Test
  void aFailedExtensionCreateLeavesNothingBehind() {
    try {
      sessions.extension(
          Inner.class,
          () -> {
            throw new IllegalStateException("adapter misconfigured");
          });
    } catch (IllegalStateException expected) {
      // reported to the caller
    }

    assertThat(sessions.extension(Inner.class, () -> new Inner("second")).name())
        .isEqualTo("second");
  }
}
