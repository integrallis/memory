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
package com.integrallis.memory.workbench.compat;

import com.integrallis.memory.workbench.MemoryRig;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

/** The reference retriever surface, over the rig's secured hybrid recall. */
@Service
public class MemoryRetrieverService {

  private final MemoryRig rig;

  public MemoryRetrieverService(MemoryRig rig) {
    this.rig = rig;
  }

  public Flux<MemoryRecord> search(SearchRequest request) {
    return Flux.defer(
        () -> {
          var query =
              request.getSemanticQuery() != null
                  ? request.getSemanticQuery()
                  : String.valueOf(request.getTextQuery());
          return Flux.fromIterable(
              rig
                  .search(request.getUserId(), query, request.getMemoryType(), request.getLimit())
                  .stream()
                  .map(Records::toCompat)
                  .toList());
        });
  }
}
