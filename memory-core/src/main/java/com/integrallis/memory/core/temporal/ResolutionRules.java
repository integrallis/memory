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

import static com.integrallis.memory.core.temporal.TemporalFields.object;
import static com.integrallis.memory.core.temporal.TemporalFields.stringList;
import static com.integrallis.memory.core.temporal.TemporalFields.strings;
import static com.integrallis.memory.core.temporal.TemporalFields.time;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;

final class ResolutionRules {
  private ResolutionRules() {}

  static EvidenceAdmission admit(
      Map<String, Object> event,
      Map<String, Object> policies,
      Map<String, EvidenceAdmission> evidence) {
    var reasons = new TreeSet<String>();
    Object key = event.get("key");
    var policy =
        key instanceof String && policies.containsKey(key) ? object(policies.get(key)) : null;
    if (policy == null) {
      reasons.add("unknown_key");
    } else if (!strings(policy.getOrDefault("resolvers", List.of()))
        .contains(event.get("source"))) {
      reasons.add("unauthorized_resolver");
    }
    boolean interval = TemporalFields.validInterval(event);
    if (!interval) {
      reasons.add("invalid_resolution_interval");
    }
    if (!stringList(event.get("pending_ids"), true, true)) {
      reasons.add("malformed_pending_ids");
    } else {
      for (String id : strings(event.get("pending_ids"))) {
        var previous = evidence.get(id);
        if (previous == null || !"pending".equals(previous.status())) {
          reasons.add("target_not_pending");
        } else {
          if (!Objects.equals(previous.reviewKey(), key)) {
            reasons.add("pending_key_mismatch");
          }
          if (time(previous.event(), "recorded_at") > time(event, "recorded_at")) {
            reasons.add("future_pending_target");
          }
        }
      }
    }
    Object decision = event.get("decision");
    if (!("dismiss".equals(decision) || "replace".equals(decision))) {
      reasons.add("invalid_resolution_decision");
    }
    if (!stringList(event.get("replacement_ids"), false, true)) {
      reasons.add("malformed_replacement_ids");
    } else {
      var replacements = strings(event.get("replacement_ids"));
      if ("dismiss".equals(decision) && !replacements.isEmpty()
          || "replace".equals(decision) && replacements.isEmpty()) {
        reasons.add("replacement_decision_mismatch");
      } else {
        for (String id : replacements) {
          var previous = evidence.get(id);
          if (previous == null || !"accepted".equals(previous.status())) {
            reasons.add("replacement_not_accepted");
            continue;
          }
          var target = previous.event();
          if (!Objects.equals(target.get("key"), key)) {
            reasons.add("replacement_key_mismatch");
          }
          if (time(target, "recorded_at") > time(event, "recorded_at")) {
            reasons.add("future_replacement");
          }
          if (interval
              && (time(target, "valid_from") > time(event, "valid_from")
                  || target.get("valid_to") != null
                      && (event.get("valid_to") == null
                          || time(target, "valid_to") < time(event, "valid_to")))) {
            reasons.add("replacement_interval_mismatch");
          }
        }
      }
    }
    return new EvidenceAdmission(
        event, reasons.isEmpty() ? "accepted" : "rejected", List.copyOf(reasons), null, List.of());
  }
}
