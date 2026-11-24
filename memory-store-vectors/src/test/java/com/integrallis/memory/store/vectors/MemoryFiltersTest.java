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
package com.integrallis.memory.store.vectors;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.vectors.core.filter.Filter;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The pushdown must agree with {@link MemoryFilter#matches} exactly: a clause the engine does not
 * see is a filter that silently stops applying once a store is backed by vectors.
 */
class MemoryFiltersTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  @Test
  void anExcludedTypeBecomesANegatedMembershipClause() {
    var pushed = MemoryFilters.toFilter(MemoryFilter.any().withoutTypeIds("source"));

    assertThat(pushed)
        .isEqualTo(new Filter.Not(new Filter.In(MemoryFilters.TYPE_ID, List.of("source"))));
  }

  @Test
  void inclusionAndExclusionAreBothPushedAndAgreeWithMatches() {
    var filter = MemoryFilter.any().withTypeIds("semantic", "source").withoutTypeIds("source");
    var pushed = MemoryFilters.toFilter(filter);

    assertThat(pushed)
        .isEqualTo(
            new Filter.And(
                List.of(
                    new Filter.In(MemoryFilters.TYPE_ID, List.of("semantic")),
                    new Filter.Not(new Filter.In(MemoryFilters.TYPE_ID, List.of("source"))))));
    var semantic = MemoryRecord.create("m1", SCOPE, MemoryType.SEMANTIC, "x", Map.of(), T0);
    var source = MemoryRecord.create("s1", SCOPE, "source", "raw", Map.of(), T0);
    assertThat(filter.matches(semantic)).isTrue();
    assertThat(filter.matches(source)).isFalse();
    assertThat(MemoryFilters.metadataOf(source).get(MemoryFilters.TYPE_ID).toString())
        .contains("source");
  }

  @Test
  void anUnconstrainedFilterStillPushesAll() {
    assertThat(MemoryFilters.toFilter(MemoryFilter.any())).isEqualTo(new Filter.All());
  }
}
