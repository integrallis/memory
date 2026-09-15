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
package com.integrallis.memory.core.temporal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.temporal.TemporalQuery;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class StructuredTemporalMemoryTest {
  private static Map<String, Object> event(String id, String value, long recorded, Object key) {
    var fields = new LinkedHashMap<String, Object>();
    fields.put("id", id);
    fields.put("source", "owner");
    fields.put("text", "The address is " + value);
    fields.put("key", key);
    fields.put("value", value);
    fields.put("recorded_at", recorded);
    fields.put("valid_from", recorded);
    fields.put("valid_to", null);
    fields.put("metadata_status", "verified");
    fields.put("supersedes", List.of());
    return fields;
  }

  private static Map<String, Object> policies() {
    return Map.of(
        "address",
        Map.of(
            "writers", List.of("owner"), "cardinality", "one", "resolvers", List.of("reviewer")));
  }

  private static Map<String, Object> retrieve(
      StructuredTemporalMemory memory, long valid, long known) {
    var vectors = new LinkedHashMap<String, double[]>();
    for (var event : memory.acceptedEvents()) {
      vectors.put((String) event.get("text"), new double[] {1.0, 0.0});
    }
    vectors.put("Which address?", new double[] {1.0, 0.0});
    return memory.retrieve(
        new TemporalQuery("Which address?", valid, known, 3, 6, "alias"), vectors);
  }

  @Test
  void aBackdatedCorrectionIsInvisibleBeforeItsReceiptAndPreservesThePriorInterval() {
    var memory = new StructuredTemporalMemory(policies());
    var old = event("old", "Oak", 0, "address");
    var correction = event("new", "Pine", 10, "address");
    correction.put("valid_from", 5L);
    correction.put("supersedes", List.of("old"));
    memory.ingestEvents(List.of(old, correction));
    assertThat(retrieve(memory, 6, 6).get("hits")).isEqualTo(List.of("old"));
    assertThat(retrieve(memory, 6, 12).get("hits")).isEqualTo(List.of("new"));
    assertThat(retrieve(memory, 2, 12).get("hits")).isEqualTo(List.of("old"));
    assertThat(memory.acceptedEvents()).hasSize(2);
  }

  @Test
  void anUnauthorizedUnknownKeyPointerDoesNotBlockTheTrustedValue() {
    var memory = new StructuredTemporalMemory(policies());
    var report = event("report", "Secret", 5, null);
    report.put("source", "visitor");
    report.put("supersedes", List.of("old"));
    memory.ingestEvents(List.of(event("old", "Oak", 0, "address"), report));
    assertThat(retrieve(memory, 10, 10).get("hits")).isEqualTo(List.of("old"));
    assertThat(retrieve(memory, 10, 10).get("review")).isEqualTo(List.of());
  }

  @Test
  void aTrustedMissingKeyPointerRequiresReviewWithoutPromotingItsValue() {
    var memory = new StructuredTemporalMemory(policies());
    var correction = event("pending", "Secret", 5, null);
    correction.put("supersedes", List.of("old"));
    memory.ingestEvents(List.of(event("old", "Oak", 0, "address"), correction));
    var result = retrieve(memory, 10, 10);
    assertThat(result.get("hits")).isEqualTo(List.of());
    assertThat(result.get("review").toString())
        .contains("address", "needs_review")
        .doesNotContain("Secret");
    assertThat(memory.acceptedEvents()).hasSize(1);
  }

  @Test
  void aPartialAccountTokenFailsGroundingButPunctuationValuesCanBeWhole() {
    var memory = new StructuredTemporalMemory(policies());
    var partial = event("partial", "Bank 684", 0, "address");
    partial.put("text", "Use Bank 6840");
    var plus = event("plus", "C++", 0, "address");
    var receipts = memory.ingestEvents(List.of(partial, plus));
    assertThat(receipts.get(0).get("status")).isEqualTo("pending");
    assertThat(receipts.get(0).get("reasons").toString()).contains("value_boundary_mismatch");
    assertThat(receipts.get(1).get("status")).isEqualTo("accepted");
  }

  @Test
  void aFailedBatchCannotPartiallyAppendAndAnExactRetryIsIdempotent() {
    var memory = new StructuredTemporalMemory(policies());
    var old = event("old", "Oak", 0, "address");
    memory.ingestEvents(List.of(old));
    var different = event("old", "Pine", 0, "address");
    assertThatThrownBy(
            () -> memory.ingestEvents(List.of(event("another", "Elm", 1, "address"), different)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(memory.acceptedEvents()).hasSize(1);
    assertThat(memory.ingestEvents(List.of(old)).get(0).get("replayed")).isEqualTo(true);
  }

  @Test
  void opaqueIdentifiersBreakTiesByUnicodeCodePointAndCaseFoldingExpandsSharpS() {
    String astral = new String(Character.toChars(0x10000));
    String bmp = "\uE000";
    assertThat(HistoricalAliasRanking.ordered(Map.of(astral, 1.0, bmp, 1.0), 2))
        .isEqualTo(List.of(bmp, astral));
    assertThat(TemporalFields.compareUnicode("a", "ab")).isNegative();
    assertThat(TemporalFields.compareUnicode(astral, astral)).isZero();
    assertThat(UnicodeCaseFold.fold("Straße")).isEqualTo("strasse");
  }

  @Test
  void eventInputsAndAllReturnedCollectionsAreImmutableSnapshots() {
    var memory = new StructuredTemporalMemory(policies());
    var old = event("old", "Oak", 0, "address");
    var links = new ArrayList<String>();
    old.put("supersedes", links);
    memory.ingestEvents(List.of(old));
    old.put("value", "Changed");
    links.add("not-a-target");
    assertThat(memory.acceptedEvents().getFirst().get("value")).isEqualTo("Oak");
    assertThat(memory.acceptedEvents().getFirst().get("supersedes")).isEqualTo(List.of());
    assertThatThrownBy(() -> memory.acceptedEvents().getFirst().put("value", "Changed"))
        .isInstanceOf(UnsupportedOperationException.class);
  }
}
