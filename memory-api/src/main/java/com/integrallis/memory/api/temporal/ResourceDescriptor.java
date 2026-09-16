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

import java.util.Map;

/** Application-assigned resource identity within an authenticated tenant/subject partition. */
public record ResourceDescriptor(
    String entityId, String resourceId, String environment, String relationId) {
  public ResourceDescriptor {
    for (String value : new String[] {entityId, resourceId, environment, relationId}) {
      if (value == null || value.isBlank()) {
        throw new IllegalArgumentException(
            "Resource descriptor requires four nonempty identifiers");
      }
    }
  }

  /** Returns the immutable, named tuple used in event validation and audit output. */
  public Map<String, Object> asData() {
    return Map.of(
        "entity_id",
        entityId,
        "resource_id",
        resourceId,
        "environment",
        environment,
        "relation_id",
        relationId);
  }
}
