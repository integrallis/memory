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
package com.integrallis.memory.api.query;

import java.util.List;

/**
 * Combines several ranked result lists into one (#71).
 *
 * <p>Implementations: ReciprocalRankFusion (rank-based, in memory-core) and
 * AdditiveNormalisedFusion (score-based normalisation, in memory-core).
 */
public interface Fusion {

  /**
   * Fuses {@code rankings} into the {@code k} best candidates, highest fused score first.
   *
   * @param rankings one list per retriever, each ordered by that retriever's relevance
   * @param k how many results to return
   * @return the fused ranking, size ≤ k
   */
  List<ScoredId> fuse(List<List<ScoredId>> rankings, int k);
}
