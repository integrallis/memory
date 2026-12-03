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

/**
 * How a hit's relevance score is put on a {@code [0, 1]} scale before the recency and importance
 * blends weigh it against values that already live there (#226).
 *
 * <p>The blends were written for a cosine similarity. Hybrid recall hands them a reciprocal-rank
 * fusion score and lexical recall a raw BM25 score, so without a common scale one weight makes a
 * different trade on each route. Each mode is computed over the candidates that survive the
 * validity filters of one recall:
 *
 * <ul>
 *   <li>{@code RAW} — the retriever's score unchanged: the behaviour before #377.
 *   <li>{@code MAX} — the score divided by the highest candidate score, when that is positive: the
 *       behaviour since #377, and the default.
 *   <li>{@code RANK} — the candidate's position in descending score order mapped linearly onto
 *       {@code [0, 1]}: the best is 1, the worst 0, a single candidate 1, and equal scores share
 *       the better position. Only the order of the scores matters, never their spacing.
 * </ul>
 *
 * <p>Which one is the default is decided by measurement (benchmark-results
 * 2026-12-03-226-blend-normalisation), not by this type.
 */
public enum BlendNormalisation {
  RAW,
  MAX,
  RANK
}
