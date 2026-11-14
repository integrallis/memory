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

/**
 * The kind of query a user has asked, as classified by an {@link IntentClassifier}. Each intent
 * selects a retrieval channel weight and optionally skips stages that do not help that intent.
 *
 * <p>Issue #391.
 */
public enum Intent {
  /** A temporal or event query — "when did", "what happened on", "last time". */
  TEMPORAL,

  /** An entity or relationship lookup — "who founded", "where is". */
  ENTITY,

  /** A preference or style query — "how does Jordan like", "what is the preferred". */
  PREFERENCE,

  /** A session or context recall — "what did we say", "earlier in this conversation". */
  SESSION,

  /** A contradiction-seeking query — "did X change", "is that still true". */
  CONTRADICTION,

  /** Everything else — no special routing. */
  GENERAL;

  /** Whether this intent benefits from bi-temporal channel weighting. */
  public boolean isTemporal() {
    return this == TEMPORAL;
  }

  /** Whether this intent benefits from claim-graph boost. */
  public boolean isEntity() {
    return this == ENTITY;
  }

  /** Whether this intent is confident enough to skip reranking. */
  public boolean skipsRerank() {
    return this == TEMPORAL || this == CONTRADICTION;
  }
}
