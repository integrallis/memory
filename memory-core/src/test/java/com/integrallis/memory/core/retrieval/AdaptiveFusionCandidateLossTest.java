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

import com.integrallis.memory.api.query.ScoredId;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * PR #451 review: adaptive fusion is now reachable as memory.server.retrieval.fusion=adaptive. A
 * channel whose top two scores tie gets weight 0 and is then skipped entirely in the fuse loop
 * (AdaptiveFusion: `weights[i] == 0.0 -> continue`), so every candidate that only that channel
 * found disappears from the candidate set. RRF and additive both keep them.
 */
class AdaptiveFusionCandidateLossTest {

  // Semantic: a clear winner. Lexical: two exact-identifier hits with equal BM25 (a common tie:
  // same term count, same length), found by nothing else.
  static final List<ScoredId> SEMANTIC = List.of(new ScoredId("a", 0.9f), new ScoredId("b", 0.5f));
  static final List<ScoredId> LEXICAL = List.of(new ScoredId("c", 2.0f), new ScoredId("d", 2.0f));

  @Test
  void rrfAndAdditiveKeepEveryCandidate() {
    assertThat(new ReciprocalRankFusion(1).fuse(List.of(SEMANTIC, LEXICAL), 4)).hasSize(4);
    assertThat(new AdditiveNormalisedFusion().fuse(List.of(SEMANTIC, LEXICAL), 4)).hasSize(4);
  }

  @Test
  void adaptiveKeepsLexicalOnlyCandidatesWhenTheLexicalTopTwoTie() {
    var fused = new AdaptiveFusion().fuse(List.of(SEMANTIC, LEXICAL), 4);
    // Fails: returns [a, b]; c and d (the only exact matches) are gone, and a recall asking for
    // k=4 gets 2 although 4 candidates matched.
    assertThat(fused).extracting(ScoredId::id).contains("c", "d");
  }

  @Test
  void adaptiveKeepsSemanticCandidatesWhenTwoMemoriesAreDuplicates() {
    // Two stored copies of one text embed identically, so the semantic top two tie exactly.
    var semantic =
        List.of(new ScoredId("dup1", 0.95f), new ScoredId("dup2", 0.95f), new ScoredId("e", 0.4f));
    var lexical = List.of(new ScoredId("f", 3.0f), new ScoredId("g", 1.0f));
    var fused = new AdaptiveFusion().fuse(List.of(semantic, lexical), 5);
    // Fails: returns [f, g]; the whole semantic channel, including the best match, is dropped.
    assertThat(fused).extracting(ScoredId::id).contains("dup1", "dup2", "e");
  }
}
