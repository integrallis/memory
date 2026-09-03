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

import java.time.Instant;
import java.util.Arrays;
import java.util.List;

/** Conversions between the library's records and the reference shapes the app renders. */
final class Records {

  private Records() {}

  static MemoryRecord toCompat(com.integrallis.memory.api.model.MemoryRecord record) {
    var compat =
        MemoryRecord.builder()
            .id(record.id())
            .text(record.content())
            .memoryType(record.typeId())
            .userId(record.scope().scopeId())
            .topics(csv(record.metadata().get("topics")))
            .entities(csv(record.metadata().get("entities")))
            .createdAt(record.createdAt())
            .build();
    record.metadata().forEach(compat.getMetadata()::put);
    return compat;
  }

  static List<String> csv(String value) {
    if (value == null || value.isBlank()) {
      return List.of();
    }
    return Arrays.stream(value.split(",")).map(String::strip).filter(s -> !s.isEmpty()).toList();
  }

  static Instant now() {
    return Instant.now();
  }
}
