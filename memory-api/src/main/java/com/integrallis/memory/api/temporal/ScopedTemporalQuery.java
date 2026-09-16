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
package com.integrallis.memory.api.temporal;

import java.util.Objects;

/**
 * An application-bound tuple; freeform text is only a ranking hint inside this exact scope. A
 * model-generated tuple does not become authenticated or semantically verified by this type.
 */
public record ScopedTemporalQuery(
    TemporalQuery query, String catalogVersion, ResourceDescriptor resource) {
  public ScopedTemporalQuery {
    Objects.requireNonNull(query, "query");
    Objects.requireNonNull(resource, "resource");
    if (catalogVersion == null
        || catalogVersion.isBlank()
        || query.mode().equals("admitted_hybrid")) {
      throw new IllegalArgumentException("Scoped queries require a catalog and projected support");
    }
  }
}
