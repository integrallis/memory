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
import reactor.core.publisher.Mono;

/** The reference save surface, admission-backed. */
@Service
public class LongTermMemoryService {

  private final MemoryRig rig;

  public LongTermMemoryService(MemoryRig rig) {
    this.rig = rig;
  }

  /** Every memory in the namespace — the enrichment sweep's input. */
  public reactor.core.publisher.Flux<MemoryRecord> findByNamespace(String namespace) {
    // Listing is not searching: an empty-query hybrid search has no lexical hits by definition.
    // The rig enumerates the segment's currently-valid records instead.
    return reactor.core.publisher.Flux.defer(
        () ->
            reactor.core.publisher.Flux.fromIterable(
                rig.listAll().stream().map(Records::toCompat).toList()));
  }

  public Mono<MemoryRecord> save(MemoryRecord record) {
    return Mono.fromCallable(
        () ->
            Records.toCompat(
                rig.store(
                    record.getId(),
                    record.getUserId(),
                    record.getMemoryType(),
                    record.getText(),
                    record.getTopics(),
                    record.getEntities())));
  }
}
