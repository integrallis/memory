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
package com.integrallis.memory.core.temporal;

import static com.integrallis.memory.core.temporal.TemporalFields.fields;

import com.integrallis.memory.api.temporal.StructuredData;
import java.util.List;
import java.util.Map;

record EvidenceAdmission(
    Map<String, Object> event,
    String status,
    List<String> reasons,
    String reviewKey,
    List<String> routingBasis,
    Map<String, Object> guard) {
  EvidenceAdmission(
      Map<String, Object> event,
      String status,
      List<String> reasons,
      String reviewKey,
      List<String> routingBasis) {
    this(event, status, reasons, reviewKey, routingBasis, Map.of());
  }

  EvidenceAdmission {
    event = StructuredData.copyMap(event);
    reasons = List.copyOf(reasons);
    routingBasis = List.copyOf(routingBasis);
    guard = StructuredData.copyMap(guard);
  }

  Map<String, Object> receipt(boolean replayed) {
    var result =
        fields("id", event.get("id"), "status", status, "reasons", reasons, "replayed", replayed);
    if (!guard.isEmpty()) {
      result.put("guard", guard);
    }
    return result;
  }

  Map<String, Object> audit(boolean includeRoute) {
    var result = fields("event", event, "status", status, "reasons", reasons);
    if (includeRoute) {
      result.put("review_key", reviewKey);
      result.put("routing_basis", routingBasis);
    }
    if (!guard.isEmpty()) {
      result.put("guard", guard);
    }
    return result;
  }
}
