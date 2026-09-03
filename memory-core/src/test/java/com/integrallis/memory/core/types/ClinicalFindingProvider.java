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
package com.integrallis.memory.core.types;

import com.integrallis.memory.api.types.ForgettingPolicy;
import com.integrallis.memory.api.types.MemoryTypeProvider;
import com.integrallis.memory.api.types.MemoryTypeSpec;
import com.integrallis.memory.api.types.TtlPolicy;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * The worked vertical example from plan §6.8: one class, one services entry, no core changes — a
 * clinical-findings type with a ten-year retention and no forgetting, as a health-records
 * deployment would demand.
 */
public final class ClinicalFindingProvider implements MemoryTypeProvider {

  @Override
  public Collection<MemoryTypeSpec> specs() {
    return List.of(
        MemoryTypeSpec.of(
            "clinical-finding",
            "Clinical finding",
            new TtlPolicy(
                Optional.of(Duration.ofDays(3650)),
                Optional.of(Duration.ofDays(3650)),
                false,
                Duration.ZERO,
                true),
            ForgettingPolicy.never()));
  }
}
