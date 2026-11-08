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
package com.integrallis.memory.api.erasure;

import com.integrallis.memory.api.model.MemoryScope;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * A forget's dry run (#85): what the selector matched among the segment's current memories, of
 * which at most {@link ForgetSelector#CAP} ids are listed, and the id an apply must cite. Nothing
 * was retired to produce it.
 *
 * <p>The preview is bound to the segment's state: {@code state} is the segment's generation state
 * hash when the matches were read, under the store's write lock. An apply compares it, under the
 * same lock, with the segment's state then, and a segment that moved in between refuses the apply
 * ({@link StaleForgetException}) with nothing changed, as an accepted dreaming proposal does.
 *
 * @param total how many memories matched, which may exceed the listed ids
 * @param state the segment's state hash the preview was taken at
 * @param derived the current derived memories (summaries, trunks) the apply would flag or retire
 *     because they cite a listed memory, under the store's derived-source policy (#267), so the
 *     preview is the whole effect; empty under {@code off}
 */
public record ForgetPreview(
    String previewId,
    MemoryScope scope,
    String selector,
    List<String> ids,
    int total,
    String state,
    Instant at,
    List<String> derived) {

  public ForgetPreview {
    Objects.requireNonNull(previewId, "previewId");
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(selector, "selector");
    ids = List.copyOf(Objects.requireNonNull(ids, "ids"));
    Objects.requireNonNull(state, "state");
    Objects.requireNonNull(at, "at");
    derived = List.copyOf(Objects.requireNonNull(derived, "derived"));
  }

  /** A preview that touches no derived memory. */
  public ForgetPreview(
      String previewId,
      MemoryScope scope,
      String selector,
      List<String> ids,
      int total,
      String state,
      Instant at) {
    this(previewId, scope, selector, ids, total, state, at, List.of());
  }
}
