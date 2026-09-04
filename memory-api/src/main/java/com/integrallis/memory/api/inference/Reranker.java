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
package com.integrallis.memory.api.inference;

import java.util.List;

/**
 * Orders candidate texts by relevance to a query — the precision stage that runs after retrieval
 * has done recall's job.
 *
 * <p>Model-agnostic on purpose: a cross-encoder, a hosted model scoring listwise, or a rule all fit
 * behind this method, and whether any of them earns a place in the default pipeline is a
 * benchmark's decision (register row: the reranking A/B runs against the recorded no-reranker
 * baseline).
 */
public interface Reranker {

  /**
   * @param query what relevance means right now
   * @param documents the candidate texts, in retrieval order
   * @return indices into {@code documents}, best first; implementations may return fewer than all
   *     indices but must never invent, repeat, or exceed them
   */
  List<Integer> rerank(String query, List<String> documents);
}
