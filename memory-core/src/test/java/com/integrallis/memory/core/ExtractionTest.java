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

import com.integrallis.memory.api.extraction.ExtractedMemory;
import com.integrallis.memory.api.extraction.MemoryExtractor;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.WorkingMemory;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Extraction: what the pipeline guarantees no matter which extractor runs.
 *
 * <p>The extractor decides what is worth remembering; the pipeline decides everything else — that
 * only unconsumed messages are offered, that consumed ones are marked so a second pass cannot mint
 * the same memories twice, that candidates land in the staging area rather than long-term storage,
 * and that ids are deterministic so the same extraction twice is the same memory, not a duplicate.
 */
class ExtractionTest {

  private static final MemoryScope SESSION = MemoryScope.of("acme", "jordan").withSession("s-1");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-03-01T00:10:00Z");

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

  private void conversation(String... contents) {
    var memory = WorkingMemory.create(SESSION, T0);
    for (var content : contents) {
      memory = memory.append(MemoryMessage.user(content, T0));
    }
    sessions.save(memory);
  }

  @Test
  void extractedMemoriesAreStagedNotStoredLongTerm() {
    conversation("I prefer email over phone calls.");
    MemoryExtractor extractor =
        (messages, now) -> List.of(ExtractedMemory.semantic("Jordan prefers email."));

    var staged = sessions.extractAndStage(SESSION, extractor, T1);

    assertThat(staged).hasSize(1);
    assertThat(sessions.get(SESSION, T1).orElseThrow().staged()).hasSize(1);
    // Long-term untouched: promotion is a separate, deliberate act.
    assertThat(
            longTerm.recall(
                SESSION,
                new float[] {1, 0, 0},
                10,
                com.integrallis.memory.api.query.MemoryFilter.any(),
                T1))
        .isEmpty();
  }

  @Test
  void onlyUnconsumedMessagesAreOfferedAndTheyAreMarkedConsumed() {
    conversation("I prefer email.", "Also I moved to Lisbon.");
    var offered = new ArrayList<List<String>>();
    MemoryExtractor recording =
        (messages, now) -> {
          offered.add(messages.stream().map(MemoryMessage::content).toList());
          return List.of();
        };

    sessions.extractAndStage(SESSION, recording, T1);
    sessions.extractAndStage(SESSION, recording, T1);

    // First pass sees both turns. The second never invokes the extractor at all — with nothing
    // left to consume there is no reason to spend model tokens deciding about nothing.
    assertThat(offered).hasSize(1);
    assertThat(offered.getFirst()).containsExactly("I prefer email.", "Also I moved to Lisbon.");
    assertThat(sessions.get(SESSION, T1).orElseThrow().unpersistedMessages()).isEmpty();
  }

  @Test
  void theSameExtractionTwiceYieldsTheSameMemoryNotADuplicate() {
    conversation("I prefer email.");
    MemoryExtractor extractor =
        (messages, now) ->
            messages.isEmpty()
                ? List.of()
                : List.of(ExtractedMemory.semantic("Jordan prefers email."));

    var first = sessions.extractAndStage(SESSION, extractor, T1);

    // A fresh identical conversation in another session extracts the same fact.
    var other = MemoryScope.of("acme", "jordan").withSession("s-2");
    sessions.save(
        WorkingMemory.create(other, T0).append(MemoryMessage.user("I prefer email.", T0)));
    var second = sessions.extractAndStage(other, extractor, T1);

    // Deterministic ids: the same grounded text under the same type in the same segment is the
    // same memory, and admission will treat the second as the duplicate it is.
    assertThat(first.getFirst().id()).isEqualTo(second.getFirst().id());
  }

  @Test
  void extractionCarriesTypeTopicsEntitiesAndEventDateIntoTheRecord() {
    conversation("I attended the launch on Feb 1st.");
    var eventDate = Instant.parse("2026-02-01T00:00:00Z");
    MemoryExtractor extractor =
        (messages, now) ->
            List.of(
                new ExtractedMemory(
                    "episodic",
                    "Jordan attended the launch.",
                    List.of("events"),
                    List.of("Jordan"),
                    java.util.Optional.of(eventDate)));

    var staged = sessions.extractAndStage(SESSION, extractor, T1);

    var record = staged.getFirst();
    assertThat(record.typeId()).isEqualTo("episodic");
    assertThat(record.metadata())
        .containsEntry("topics", "events")
        .containsEntry("entities", "Jordan")
        .containsEntry("eventDate", eventDate.toString());
  }

  @Test
  void aConversationWithNothingWorthKeepingStagesNothing() {
    conversation("hi", "hello!");
    MemoryExtractor extractor = (messages, now) -> List.of();

    assertThat(sessions.extractAndStage(SESSION, extractor, T1)).isEmpty();
    // The greeting is still marked consumed: the decision that it holds nothing was itself work.
    assertThat(sessions.get(SESSION, T1).orElseThrow().unpersistedMessages()).isEmpty();
  }

  @Test
  void aMissingSessionExtractsNothing() {
    MemoryExtractor extractor =
        (messages, now) -> List.of(ExtractedMemory.semantic("should never appear"));
    assertThat(sessions.extractAndStage(SESSION, extractor, T1)).isEmpty();
  }
}
