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
package com.integrallis.memory.core.packing;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.text.CharactersPerTokenEstimator;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** #73: GreedyContextPacker — top-k fill measured in tokens rather than items. */
class GreedyContextPackerTest {

  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
  private static final MemoryScope S = MemoryScope.of("acme", "jordan");
  private static final CharactersPerTokenEstimator EST = new CharactersPerTokenEstimator(4);

  private static MemoryRecord rec(String id, String content) {
    return MemoryRecord.create(id, S, MemoryType.SEMANTIC, content, Map.of(), T0);
  }

  @Test
  void emptyList_returnsEmpty() {
    var packer = new GreedyContextPacker();
    var result = packer.pack(List.of(), EST, 100);
    assertThat(result.records()).isEmpty();
    assertThat(result.tokensUsed()).isZero();
    assertThat(result.budgetTokens()).isEqualTo(100);
    assertThat(result.exact()).isFalse();
  }

  @Test
  void allFit_returnsAll() {
    var records = List.of(rec("a", "aaa"), rec("b", "bbb"), rec("c", "ccc"));
    var packer = new GreedyContextPacker();
    var result = packer.pack(records, EST, 100);
    assertThat(result.records().stream().map(MemoryRecord::id)).containsExactly("a", "b", "c");
    assertThat(result.tokensUsed()).isEqualTo(3);
    assertThat(result.exact()).isFalse();
  }

  @Test
  void exceeded_budgetTruncatesFromTheTail() {
    // Each record is 10 chars → 3 tokens (ceil 10/4 = 3). Budget of 6 tokens fits exactly 2.
    var records = List.of(rec("a", "aaaaaaaaaa"), rec("b", "bbbbbbbbbb"), rec("c", "cccccccccc"));
    var packer = new GreedyContextPacker();
    var result = packer.pack(records, EST, 6);
    assertThat(result.records().stream().map(MemoryRecord::id)).containsExactly("a", "b");
    assertThat(result.tokensUsed()).isEqualTo(6);
    assertThat(result.exact()).isTrue();
  }

  @Test
  void singleRecordExceedsBudget_keepsPrefixUntilOverflow() {
    // a is 10 chars → 3 tokens, b is 20 chars → 5 tokens, c is 10 chars → 3 tokens.
    // Budget is 6 tokens. a fits (spent=3). b does not fit (3+5=8>6) → break.
    // c is lower-ranked and never considered — prefix truncation.
    var records =
        List.of(rec("a", "aaaaaaaaaa"), rec("b", "bbbbbbbbbbbbbbbbbbbb"), rec("c", "cccccccccc"));
    var packer = new GreedyContextPacker();
    var result = packer.pack(records, EST, 6);
    assertThat(result.records().stream().map(MemoryRecord::id)).containsExactly("a");
    assertThat(result.tokensUsed()).isEqualTo(3);
    assertThat(result.exact()).isFalse();
  }

  @Test
  void preservesRankingOrder_prefixOfRankedList() {
    // a = 2 chars → 1 token, b = 4 chars → 1 token, c = 3 chars → 1 token.
    // Budget of 2 tokens fits a and b; c is dropped as the third item.
    var records = List.of(rec("a", "aa"), rec("b", "bbbb"), rec("c", "ccc"));
    var packer = new GreedyContextPacker();
    var result = packer.pack(records, EST, 2);
    assertThat(result.records().stream().map(MemoryRecord::id)).containsExactly("a", "b");
    assertThat(result.tokensUsed()).isEqualTo(2);
    assertThat(result.exact()).isTrue();
  }
}
