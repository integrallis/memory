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
package com.integrallis.memory.core.retrieval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The entity index (#71): admitted entities, matched in a query, boosted by spread. */
class EntityIndexTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "dana");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  private static MemoryRecord record(String id, String entities) {
    Map<String, String> metadata = entities == null ? Map.of() : Map.of("entities", entities);
    return MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, "text of " + id, metadata, T0);
  }

  @Test
  void aQueryNamesTheIndexedEntitiesItContainsOnWholeWordsLongestFirst() {
    var index =
        EntityIndex.of(
            List.of(
                record("a", "Igor of Kiev,Olga"),
                record("b", "Igor"),
                record("c", "Kievan Rus"),
                record("d", null)));
    assertThat(index.namedIn("Who did Igor of Kiev marry?"))
        .containsExactly("igor of kiev", "igor");
    // "Olga's" folds to "olga s": a whole-word match on "olga".
    assertThat(index.namedIn("Where was Olga's palace?")).containsExactly("olga");
    // "Kiev" alone is not an indexed entity, and "Kievan" is not "Kiev".
    assertThat(index.namedIn("Tell me about Kiev")).isEmpty();
  }

  @Test
  void eachNamedEntityAddsItsBoostAndAWidelySharedEntityBoostsLess() {
    var records = new ArrayList<MemoryRecord>();
    records.add(record("solo", "Marco"));
    records.add(record("both", "Marco,Acme"));
    for (var i = 0; i < 30; i++) {
      records.add(record("acme-" + i, "Acme"));
    }
    var boosted = EntityIndex.of(records).boost("Did Marco visit Acme?", 10);
    // Marco on 2 memories: 0.5 / (1 + 0.001 * 1^2); Acme on 31: 0.5 / (1 + 0.001 * 30^2).
    var marco = 0.5 / 1.001;
    var acme = 0.5 / 1.9;
    assertThat(boosted.getFirst().id()).isEqualTo("both");
    assertThat(boosted.getFirst().score()).isCloseTo((float) (marco + acme), within(1e-6f));
    assertThat(boosted.get(1).id()).isEqualTo("solo");
    assertThat(boosted.get(1).score()).isCloseTo((float) marco, within(1e-6f));
    // The Acme-only memories tie, and ties break on id.
    assertThat(boosted.get(2).id()).isEqualTo("acme-0");
    assertThat(boosted.get(2).score()).isCloseTo((float) acme, within(1e-6f));
    assertThat(boosted).hasSize(10);
  }

  @Test
  void aQueryNamingNothingIndexedBoostsNothing() {
    var index = EntityIndex.of(List.of(record("a", "Marco")));
    assertThat(index.boost("What did I cook?", 5)).isEmpty();
  }
}
