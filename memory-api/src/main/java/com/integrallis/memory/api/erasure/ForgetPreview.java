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
 * A forget's dry run (#85): what the selector matched, of which at most {@link ForgetSelector#CAP}
 * ids are listed, and the id an apply must cite. Nothing was deleted to produce it.
 *
 * @param total how many memories matched, which may exceed the listed ids
 */
public record ForgetPreview(
    String previewId, MemoryScope scope, String selector, List<String> ids, int total, Instant at) {

  public ForgetPreview {
    Objects.requireNonNull(previewId, "previewId");
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(selector, "selector");
    ids = List.copyOf(Objects.requireNonNull(ids, "ids"));
    Objects.requireNonNull(at, "at");
  }
}
