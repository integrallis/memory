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
package com.integrallis.memory.facade;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.PredicateEquivalence;
import com.integrallis.memory.api.inference.PredicateVocabulary;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.review.ReviewItem;
import com.integrallis.memory.api.review.ReviewResolution;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.security.Sensitivity;
import com.integrallis.memory.core.dreaming.Change;
import com.integrallis.memory.core.dreaming.Citation;
import com.integrallis.memory.core.dreaming.Deliberation;
import com.integrallis.memory.core.dreaming.Dream;
import com.integrallis.memory.core.dreaming.DreamStage;
import com.integrallis.memory.core.dreaming.Generation;
import com.integrallis.memory.core.dreaming.Transcript;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** #724: a segment-wide resolution can discuss a record outside the plan's listed inputs. */
class SegmentReviewReasonTest {
  private static final Instant NOW = Instant.parse("2026-03-01T00:00:00Z");
  private static final MemoryScope SCOPE = MemoryScope.of("acme", "dana");
  private static final Principal USER = Principal.user("dana", "acme");
  private static final Principal READER = Principal.service("reader", "acme", "dana");
  private static final String REASON = "private-note was checked before deciding";
  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[16];
          vector[Math.floorMod(text.hashCode(), 16)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 16;
        }
      };

  private static MemoryRecord record(String id, String text, String... fields) {
    var metadata = new java.util.HashMap<String, String>();
    metadata.put("authority", "HUMAN");
    for (int i = 0; i < fields.length; i += 2) metadata.put(fields[i], fields[i + 1]);
    return MemoryRecord.create(id, SCOPE, "semantic", text, metadata, NOW);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "proposal-accept",
        "proposal-dismiss",
        "proposal-missing",
        "predicate-accept",
        "predicate-dismiss"
      })
  void reasonsDoNotDiscloseUnlistedPrivateRecords(String path) {
    var clock = Clock.fixed(NOW, ZoneOffset.UTC);
    var stage =
        new DreamStage() {
          @Override
          public String name() {
            return "public-fixture";
          }

          @Override
          public List<Change> propose(Generation generation, List<Transcript> transcripts) {
            return List.of(
                Change.add(
                    record("proposed", "The team uses an open calendar."),
                    Deliberation.of(
                        name(),
                        List.of(
                            new Citation.RecordInput(
                                "public", generation.record("public").orElseThrow().contentHash())),
                        "public input")));
          }
        };
    try (var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .clock(clock)
            .dream(Dream.staged(clock, List.of(stage)))
            .build()) {
      memory.engine().admissionJournal(AdmissionJournal.inMemory(new ArrayList<>()));
      memory.remember(USER, record("private-note", "Contact Dana at 415-555-0171."));
      memory.remember(
          USER,
          record(
              "public",
              "Alex works for Acme.",
              "subject",
              "alex",
              "predicate",
              "employer",
              "object",
              "Acme"));
      memory.remember(
          USER,
          record(
              "public-two",
              "Robin works at Acme.",
              "subject",
              "robin",
              "predicate",
              "works-at",
              "object",
              "Acme"));
      assertThat(memory.get(READER, SCOPE, "private-note")).isEmpty();
      ReviewItem item;
      if (path.startsWith("predicate")) {
        var vocabulary =
            PredicateVocabulary.of(
                Map.of(
                    "employer", PredicateVocabulary.Term.of("employer"),
                    "works-at", PredicateVocabulary.Term.of("employer")));
        var plan =
            memory
                .engine()
                .proposePredicateConsolidation(
                    SCOPE, PredicateEquivalence.fromVocabulary(vocabulary), "public-fixture");
        item = memory.queuePredicateConsolidation(USER, SCOPE, plan);
      } else if (path.equals("proposal-missing")) {
        item =
            memory
                .engine()
                .queueProposal(
                    SCOPE,
                    "no-longer-held",
                    List.of("public"),
                    "public input",
                    NOW,
                    memory.engine().erasureEpoch(SCOPE));
      } else {
        var proposal = memory.dream(USER, SCOPE);
        item =
            memory.reviewItems(USER, SCOPE, ReviewItem.Status.OPEN).stream()
                .filter(i -> i.candidateId().equals(proposal.id()))
                .findFirst()
                .orElseThrow();
      }
      assertThat(item.derivedFrom()).doesNotContain("private-note");
      var action =
          path.endsWith("accept")
              ? ReviewResolution.Action.ACCEPT_CANDIDATE
              : ReviewResolution.Action.DISMISS;
      memory.resolve(USER, SCOPE, item.id(), action, WriteAuthority.HUMAN, Trust.REPORTED, REASON);
      var id = item.id();
      assertThat(memory.reviewItems(USER, SCOPE, ReviewItem.Status.RESOLVED))
          .anyMatch(
              i -> i.id().equals(id) && i.resolution().orElseThrow().reason().contains(REASON));
      var fullReader = READER.withClearance(Sensitivity.RESTRICTED);
      assertThat(memory.get(fullReader, SCOPE, "private-note")).isPresent();
      assertThat(memory.reviewItems(fullReader, SCOPE, ReviewItem.Status.RESOLVED))
          .anyMatch(
              i -> i.id().equals(id) && i.resolution().orElseThrow().reason().contains(REASON));
      for (var listed :
          List.of(
              memory.reviewItems(READER, SCOPE, ReviewItem.Status.RESOLVED),
              memory.reviewItems(READER, SCOPE, ReviewItem.Status.RESOLVED, Duration.ZERO))) {
        assertThat(listed)
            .filteredOn(i -> i.id().equals(id))
            .singleElement()
            .satisfies(
                shown -> {
                  assertThat(shown.evidence()).isEqualTo(item.evidence());
                  assertThat(shown.resolution().orElseThrow().reason())
                      .isEqualTo(Memory.WITHHELD_SEGMENT_REASON);
                });
      }
      assertThat(memory.journal(READER, SCOPE).orElseThrow())
          .noneMatch(line -> line.toJsonLine().contains("private-note"));
    }
  }
}
