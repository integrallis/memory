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
package com.integrallis.memory.api.model;

/**
 * Where in a source text a claim was extracted from (#266).
 *
 * @param sourceId the source record the claim was extracted from
 * @param from inclusive character offset in the source text
 * @param to exclusive character offset
 */
public record SourceSpan(String sourceId, int from, int to) {

  public SourceSpan {
    if (from < 0) {
      throw new IllegalArgumentException("from must not be negative: " + from);
    }
    if (to < from) {
      throw new IllegalArgumentException("to must be >= from: " + from + ", " + to);
    }
  }

  /** Whether this span covers at least the given sub-text of the source. */
  public boolean covers(CharSequence source, String subText) {
    if (from + subText.length() > to) {
      return false;
    }
    var extracted = source.subSequence(from, Math.min(to, source.length()));
    return extracted.toString().contains(subText);
  }
}
