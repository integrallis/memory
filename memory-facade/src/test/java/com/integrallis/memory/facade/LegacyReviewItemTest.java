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

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.DerivedSourcePolicy;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.SourceLayer;
import com.integrallis.memory.api.review.ReviewItem;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * #685, re-review of #693: a review item raised before {@code namedIds} existed does not say which
 * records its evidence names, so its evidence is shown as written only to a reader of every record
 * in the segment; any other reader is told the item predates {@code namedIds}. The item here is
 * made legacy by removing {@code namedIds} from its stored form, as an item written before #685 is
 * stored.
 */
class LegacyReviewItemTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "dana");
  private static final Principal USER = Principal.user("dana", "acme");

  /** Cleared below the PII of one record, so it may not read the whole segment. */
  private static final Principal SERVICE = Principal.service("svc", "acme", "dana");

  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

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

  private static MemoryRecord record(String id, String content, Map<String, String> metadata) {
    var all = new java.util.HashMap<String, String>(metadata);
    all.put("authority", "HUMAN");
    return MemoryRecord.create(id, SCOPE, "semantic", content, Map.copyOf(all), T0);
  }

  private static ReviewItem staleItem(Memory memory, Principal who) {
    return memory.reviewItems(who, SCOPE, ReviewItem.Status.OPEN).stream()
        .filter(item -> item.candidateId().equals("fact-1"))
        .findFirst()
        .orElseThrow();
  }

  @Test
  void aLegacyItemsEvidenceIsShownOnlyToAReaderOfTheWholeSegment() {
    var documents = new InMemoryDocumentStore();
    try (var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .documentStore(documents)
            .clock(Clock.fixed(T0, ZoneOffset.UTC))
            .build()) {
      memory.engine().derivedSourcePolicy(DerivedSourcePolicy.FLAG);
      var journal =
          new java.util.ArrayList<com.integrallis.memory.api.admission.AdmissionJournal.Entry>();
      memory
          .engine()
          .admissionJournal(
              com.integrallis.memory.api.admission.AdmissionJournal.inMemory(journal));
      memory.remember(USER, record("pii-1", "Page the night desk at 415-555-0171.", Map.of()));
      memory.remember(USER, record("src-1", "The desk moved upstairs.", Map.of()));
      memory.remember(
          USER,
          record("fact-1", "The desk is upstairs.", Map.of(SourceLayer.SOURCE_ID_KEY, "src-1")));
      memory.invalidate(USER, SCOPE, "src-1", InvalidationReason.RETRACTED);
      assertThat(memory.get(SERVICE, SCOPE, "pii-1")).as("above its clearance").isEmpty();

      var written = staleItem(memory, USER).evidence();
      assertThat(staleItem(memory, SERVICE).evidence())
          .as("an item that names its ids, all readable, is shown as written")
          .isEqualTo(written);

      var keys =
          documents.keysWithPrefix("").stream()
              .filter(key -> key.endsWith(staleItem(memory, USER).id()))
              .toList();
      assertThat(keys).hasSize(1);
      var stored = documents.get(keys.getFirst()).orElseThrow();
      assertThat(stored).contains("namedIds=");
      documents.put(keys.getFirst(), stored.replaceAll("(?m)^namedIds=.*\\R", ""));
      assertThat(staleItem(memory, USER).namedIds()).as("now a legacy item").isEmpty();

      assertThat(staleItem(memory, SERVICE).evidence())
          .as("a reader who may not read the whole segment")
          .isEqualTo(Memory.WITHHELD_LEGACY_EVIDENCE);
      assertThat(staleItem(memory, USER).evidence())
          .as("a reader of every record in the segment")
          .isEqualTo(written);

      var itemId = staleItem(memory, USER).id();
      memory.resolve(
          USER,
          SCOPE,
          itemId,
          com.integrallis.memory.api.review.ReviewResolution.Action.KEEP_BOTH,
          com.integrallis.memory.api.provenance.WriteAuthority.HUMAN,
          com.integrallis.memory.api.provenance.Trust.REPORTED,
          "pii-1 explains the correction");
      assertThat(memory.reviewItems(SERVICE, SCOPE, ReviewItem.Status.RESOLVED))
          .filteredOn(item -> item.id().equals(itemId))
          .singleElement()
          .satisfies(
              item ->
                  assertThat(item.resolution().orElseThrow().reason())
                      .isEqualTo(Memory.WITHHELD_REASON));
      assertThat(memory.journal(USER, SCOPE).orElseThrow())
          .anyMatch(line -> line.detail().contains("pii-1 explains the correction"));
      assertThat(memory.journal(SERVICE, SCOPE).orElseThrow())
          .noneMatch(line -> line.detail().contains("pii-1"));
    }
  }
}
