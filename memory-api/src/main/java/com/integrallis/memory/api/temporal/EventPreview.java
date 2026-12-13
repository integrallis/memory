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

import com.integrallis.memory.api.model.MemoryScope;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * A non-mutating event plan. Each partition carries the state and erasure epoch read with its
 * matching ids. Hosts retain the plan, bind it to a caller, and issue an opaque preview id. An
 * apply rechecks every partition before any claim is closed.
 */
public record EventPreview(InvalidationEvent event, Map<MemoryScope, Partition> partitions) {
  public EventPreview {
    Objects.requireNonNull(event, "event");
    partitions = Map.copyOf(partitions);
    if (partitions.isEmpty()) throw new IllegalArgumentException("an event needs a partition");
    var tenant = partitions.keySet().iterator().next().tenantId();
    if (partitions.keySet().stream()
        .anyMatch(s -> !s.tenantId().equals(tenant) || !s.equals(s.segment()))) {
      throw new IllegalArgumentException("an event plan names distinct partitions in one tenant");
    }
  }

  /** The exact source ids and state seen by the dry run; access is rechecked during apply. */
  public record Partition(List<String> ids, String state, long erasureEpoch) {
    public Partition {
      ids = List.copyOf(ids);
      Objects.requireNonNull(state, "state");
    }
  }
}
