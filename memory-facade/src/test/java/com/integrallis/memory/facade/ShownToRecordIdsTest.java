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
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.IsolationPolicy;
import com.integrallis.memory.api.security.Principal;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Review of #677 (#493's rule): {@code SecuredMemoryStore.shownTo} drops from a record's links
 * every id the caller may not read. A link key names whole ids, comma-separated, and an id may
 * contain '=' (an OKF import yields {@code n/a=b--<hex>}), so an id is never split. Recall's paired
 * marks (#520) are two keys whose entries correspond by position; a pair is kept only when both of
 * its ids are readable, and dropped together otherwise, so the two keys stay aligned.
 */
class ShownToRecordIdsTest {

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[4];
          vector[Math.floorMod(text.hashCode(), 4)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 4;
        }
      };

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal CODER = Principal.agent("coder", "acme", "jordan");
  private static final Instant T = Instant.parse("2026-01-01T00:00:00Z");
  private static final String PRIVATE_EQ = "n/a=b--0123456789ab";
  private static final String SHARED_EQ = "s/x=y--0123456789ab";

  private Memory memory;

  private static MemoryRecord record(
      String id, MemoryScope scope, String text, Map<String, String> metadata) {
    var all = new HashMap<String, String>(metadata);
    all.put("authority", "HUMAN");
    return MemoryRecord.create(id, scope, "semantic", text, all, T);
  }

  @BeforeEach
  void setUp() {
    memory = Memory.builder().embedder(EMBEDDER).build();
    memory.secured().isolation(new IsolationPolicy(false, false, true, List.of()));
    var planner = JORDAN.withAgent("planner");
    memory
        .engine()
        .remember(record(PRIVATE_EQ, planner, "private eq", Map.of()), EMBEDDER.embed("a"));
    memory
        .engine()
        .remember(record("plainpriv", planner, "private plain", Map.of()), EMBEDDER.embed("b"));
    memory
        .engine()
        .remember(record("shared1", JORDAN, "shared one", Map.of()), EMBEDDER.embed("c"));
    memory
        .engine()
        .remember(record("shared2", JORDAN, "shared two", Map.of()), EMBEDDER.embed("d"));
    memory.engine().remember(record(SHARED_EQ, JORDAN, "shared eq", Map.of()), EMBEDDER.embed("e"));
  }

  @AfterEach
  void tearDown() {
    memory.close();
  }

  private Map<String, String> shown(Map<String, String> metadata) {
    return memory.secured().shownTo(CODER, record("case", JORDAN, "case", metadata)).metadata();
  }

  @Test
  void anUnreadableIdContainingEqualsIsDroppedWhole() {
    assertThat(shown(Map.of("derivedFrom", PRIVATE_EQ))).doesNotContainKey("derivedFrom");
    assertThat(shown(Map.of("derivedFrom", "shared1," + PRIVATE_EQ)))
        .containsEntry("derivedFrom", "shared1");
    assertThat(shown(Map.of("supersededBy", PRIVATE_EQ))).doesNotContainKey("supersededBy");
  }

  @Test
  void aReadableIdContainingEqualsIsKeptWhole() {
    assertThat(shown(Map.of("derivedFrom", SHARED_EQ))).containsEntry("derivedFrom", SHARED_EQ);
  }

  @Test
  void aPlainUnreadableIdIsDroppedAsBefore() {
    assertThat(shown(Map.of("derivedFrom", "plainpriv"))).doesNotContainKey("derivedFrom");
  }

  @Test
  void aPairWhoseLeftIdIsUnreadableIsDroppedFromBothKeys() {
    for (var keys : pairKeys()) {
      var out = shown(Map.of(keys.get(0), "plainpriv", keys.get(1), "shared1"));
      assertThat(out).as(keys.toString()).doesNotContainKeys(keys.get(0), keys.get(1));
    }
  }

  @Test
  void aPairWhoseRightIdIsUnreadableIsDroppedFromBothKeys() {
    for (var keys : pairKeys()) {
      var out = shown(Map.of(keys.get(0), "shared1", keys.get(1), "plainpriv"));
      assertThat(out).as(keys.toString()).doesNotContainKeys(keys.get(0), keys.get(1));
    }
  }

  @Test
  void onlyTheUnreadablePairIsDroppedAndTheKeysStayAligned() {
    for (var keys : pairKeys()) {
      var out =
          shown(
              Map.of(
                  keys.get(0), "shared1," + PRIVATE_EQ + ",shared2",
                  keys.get(1), SHARED_EQ + ",shared2,plainpriv"));
      assertThat(out).as(keys.toString()).containsEntry(keys.get(0), "shared1");
      assertThat(out).as(keys.toString()).containsEntry(keys.get(1), SHARED_EQ);
    }
  }

  @Test
  void aReadablePairOfIdsContainingEqualsIsKeptWhole() {
    for (var keys : pairKeys()) {
      var out = shown(Map.of(keys.get(0), SHARED_EQ, keys.get(1), "shared1"));
      assertThat(out).as(keys.toString()).containsEntry(keys.get(0), SHARED_EQ);
      assertThat(out).as(keys.toString()).containsEntry(keys.get(1), "shared1");
    }
  }

  @Test
  void pairKeysOfUnequalLengthAreDroppedTogether() {
    for (var keys : pairKeys()) {
      var out = shown(Map.of(keys.get(0), "shared1,shared2", keys.get(1), "shared1"));
      assertThat(out).as(keys.toString()).doesNotContainKeys(keys.get(0), keys.get(1));
      var alone = shown(Map.of(keys.get(0), "shared1"));
      assertThat(alone).as(keys + " without its partner").doesNotContainKey(keys.get(0));
    }
  }

  /** Recall's paired marks (#520): the retired sources and their current versions, both sides. */
  private static List<List<String>> pairKeys() {
    return List.of(
        List.of("staleSourceRetired", "staleSourceCurrent"),
        List.of("currentVersionOfSource", "currentVersionOfSourceFor"));
  }
}
