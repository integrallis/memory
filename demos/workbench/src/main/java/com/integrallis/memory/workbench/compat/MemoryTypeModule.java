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
import java.util.Objects;
import reactor.core.publisher.Mono;

/** One memory type as the reference modelled it: a store/delete surface plus identity. */
public class MemoryTypeModule {

  private final MemoryRig rig;
  private final String id;
  private final String name;
  private final String description;

  MemoryTypeModule(MemoryRig rig, String id, String name, String description) {
    this.rig = rig;
    this.id = id;
    this.name = name;
    this.description = description;
  }

  public String getId() {
    return id;
  }

  public String getName() {
    return name;
  }

  public String getDescription() {
    return description;
  }

  public Mono<MemoryRecord> store(MemoryRecord record) {
    return Mono.fromCallable(
        () ->
            Records.toCompat(
                rig.store(
                    record.getId(),
                    record.getUserId(),
                    id,
                    Objects.requireNonNull(record.getText(), "text"),
                    record.getTopics(),
                    record.getEntities(),
                    claimField(record, "subject"),
                    claimField(record, "predicate"))));
  }

  /** A claim's subject or predicate (#26), carried in the reference's free-form metadata. */
  private static String claimField(MemoryRecord record, String key) {
    var metadata = record.getMetadata();
    var value = metadata == null ? null : metadata.get(key);
    return value == null ? null : value.toString();
  }

  public Mono<Boolean> delete(String memoryId) {
    return Mono.fromCallable(() -> rig.delete(memoryId));
  }
}
