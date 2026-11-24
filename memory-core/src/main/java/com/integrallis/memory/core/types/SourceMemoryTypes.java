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

import com.integrallis.memory.api.model.SourceLayer;
import com.integrallis.memory.api.types.ForgettingPolicy;
import com.integrallis.memory.api.types.MemoryTypeProvider;
import com.integrallis.memory.api.types.MemoryTypeSpec;
import com.integrallis.memory.api.types.TtlPolicy;
import java.util.List;

/**
 * The source layer's memory type (#266): the text facts were extracted from, kept verbatim. It
 * never decays and has no TTL, because a fact that outlives its source cannot be checked against
 * it; it leaves with its segment, like everything else in the segment.
 */
public final class SourceMemoryTypes implements MemoryTypeProvider {

  @Override
  public List<MemoryTypeSpec> specs() {
    return List.of(
        MemoryTypeSpec.of(
            SourceLayer.TYPE_ID, "Source text", TtlPolicy.none(), ForgettingPolicy.never()));
  }
}
