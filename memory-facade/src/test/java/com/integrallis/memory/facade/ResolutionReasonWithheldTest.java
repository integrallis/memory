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
import com.integrallis.memory.api.model.DerivedSourcePolicy;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.SourceLayer;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.review.ReviewItem;
import com.integrallis.memory.api.review.ReviewResolution;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.InvalidationReason;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * #703: a review item's resolution reason is free text its resolver wrote, and it was shown to
 * every reader of the item as written. A user dismissed an item with "src-pii was wrong", and the
 * service reading the item read that reason, although the item's evidence was withheld from it
 * because the evidence names {@code src-pii}. The reason is now withheld whenever the item is
 * redacted for its reader, and the resolution's journal line, which carries the reason in its
 * detail, names what the item's evidence names, so the journal read withholds it from the same
 * readers.
 */
class ResolutionReasonWithheldTest {

  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final MemoryScope SCOPE = MemoryScope.of("acme", "dana");
  private static final Principal USER = Principal.user("dana", "acme");

  /** Cleared below the PII the source holds, so it may read the facts but not the source. */
  private static final Principal SERVICE = Principal.service("svc", "acme", "dana");

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[16];
          v[Math.floorMod(text.hashCode(), 16)] = 1;
          return v;
        }

        @Override
        public int dimension() {
          return 16;
        }
      };

  private static MemoryRecord record(String id, String content, String... meta) {
    var metadata = new java.util.HashMap<String, String>();
    metadata.put(WriteAuthority.KEY, WriteAuthority.HUMAN.name());
    for (var i = 0; i < meta.length; i += 2) {
      metadata.put(meta[i], meta[i + 1]);
    }
    return MemoryRecord.create(id, SCOPE, "semantic", content, Map.copyOf(metadata), T0);
  }

  @Test
  void aReasonIsWithheldFromAReaderTheItemsEvidenceIsWithheldFrom() {
    var lines = new ArrayList<AdmissionJournal.Entry>();
    try (var memory =
        Memory.builder().embedder(EMBEDDER).clock(Clock.fixed(T0, ZoneOffset.UTC)).build()) {
      memory.engine().admissionJournal(AdmissionJournal.inMemory(lines));
      memory.engine().derivedSourcePolicy(DerivedSourcePolicy.FLAG);
      memory.remember(USER, record("src-pii", "Page the night desk at 415-555-0171."));
      memory.remember(
          USER,
          record("fact-1", "The night desk takes pages.", SourceLayer.SOURCE_ID_KEY, "src-pii"));
      memory.remember(USER, record("fact-open", "The kettle is in the kitchen."));
      assertThat(memory.get(SERVICE, SCOPE, "src-pii")).as("above its clearance").isEmpty();
      assertThat(memory.get(SERVICE, SCOPE, "fact-1")).isPresent();

      memory.invalidate(USER, SCOPE, "src-pii", InvalidationReason.RETRACTED);
      var item =
          memory.reviewItems(USER, SCOPE, ReviewItem.Status.OPEN).stream()
              .filter(i -> i.candidateId().equals("fact-1"))
              .findFirst()
              .orElseThrow();
      memory.resolve(
          USER,
          SCOPE,
          item.id(),
          ReviewResolution.Action.KEEP_BOTH,
          WriteAuthority.HUMAN,
          Trust.REPORTED,
          "src-pii was wrong");

      assertThat(memory.reviewItems(USER, SCOPE, ReviewItem.Status.RESOLVED))
          .as("the resolver's own reader, who reads every record, reads the reason as written")
          .anyMatch(
              i ->
                  i.id().equals(item.id())
                      && i.resolution().orElseThrow().reason().equals("src-pii was wrong"));
      var shown =
          memory.reviewItems(SERVICE, SCOPE, ReviewItem.Status.RESOLVED).stream()
              .filter(i -> i.id().equals(item.id()))
              .findFirst();
      assertThat(shown)
          .as("the service reads the item about the fact, its evidence and reason withheld")
          .hasValueSatisfying(
              i -> {
                assertThat(i.evidence()).isEqualTo(Memory.WITHHELD_EVIDENCE);
                assertThat(i.resolution().orElseThrow().reason()).isEqualTo(Memory.WITHHELD_REASON);
              });

      assertThat(memory.journal(USER, SCOPE).orElseThrow())
          .as("the resolution is journalled with its reason")
          .anyMatch(e -> e.detail().contains("src-pii was wrong"));
      for (var e : memory.journal(SERVICE, SCOPE).orElseThrow()) {
        assertThat(e.toJsonLine()).as("a journal line the service reads").doesNotContain("src-pii");
      }
    }
  }
}
