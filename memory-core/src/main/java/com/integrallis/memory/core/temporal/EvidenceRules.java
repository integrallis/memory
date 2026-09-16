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
import static com.integrallis.memory.core.temporal.TemporalFields.text;
import static com.integrallis.memory.core.temporal.TemporalFields.time;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

final class EvidenceRules {
  private EvidenceRules() {}

  static void policies(Map<String, Object> policies) {
    for (var entry : policies.entrySet()) {
      var policy = object(entry.getValue());
      if (!text(entry.getKey())
          || !policy.keySet().containsAll(Set.of("writers", "cardinality"))
          || !Set.of("writers", "cardinality", "resolvers").containsAll(policy.keySet())
          || !("one".equals(policy.get("cardinality")) || "many".equals(policy.get("cardinality")))
          || !stringList(policy.get("writers"), true, true)
          || !stringList(policy.getOrDefault("resolvers", List.of()), false, true)) {
        throw new IllegalArgumentException("Invalid declared relation policy");
      }
    }
  }

  static EvidenceAdmission admit(
      Map<String, Object> event,
      Map<String, Object> policies,
      Map<String, EvidenceAdmission> earlier) {
    var reasons = new TreeSet<String>();
    Object key = event.get("key");
    Map<String, Object> policy =
        key instanceof String && policies.containsKey(key) ? object(policies.get(key)) : null;
    if (policy == null) {
      reasons.add("unknown_key");
    } else if (!strings(policy.get("writers")).contains(event.get("source"))) {
      reasons.add("unauthorized_source");
    }
    if (!"verified".equals(event.get("metadata_status"))) {
      reasons.add("uncertain_metadata");
    }
    if (!TemporalFields.validInterval(event)) {
      reasons.add("uncertain_interval");
    }
    var source = (String) event.get("text");
    Object quote = event.get("quote");
    Object value = event.get("value");
    if (event.containsKey("quote")) {
      if (!text(quote) || !source.contains((String) quote)) {
        reasons.add("ungrounded_quote");
      } else if (!groundedSpan((String) quote, source)) {
        reasons.add("quote_boundary_mismatch");
      }
    }
    String basis = quote instanceof String literal ? literal : source;
    if (!text(value) || !basis.contains((String) value)) {
      reasons.add("ungrounded_value");
    } else if (!groundedSpan((String) value, basis)) {
      reasons.add("value_boundary_mismatch");
    }
    Object links = event.get("supersedes");
    if (!stringList(links, false, false)) {
      reasons.add("malformed_links");
    } else {
      var ids = strings(links);
      if (ids.stream().distinct().count() != ids.size()) {
        reasons.add("duplicate_links");
      }
      for (String id : ids) {
        EvidenceAdmission previous = earlier.get(id);
        if (previous == null || !"accepted".equals(previous.status())) {
          reasons.add("unadmitted_target");
          continue;
        }
        if (key != null && !Objects.equals(previous.event().get("key"), key)) {
          reasons.add("cross_key_target");
        }
        if (time(previous.event(), "recorded_at") > time(event, "recorded_at")) {
          reasons.add("future_target");
        }
      }
    }
    String routed = null;
    List<String> basisIds = List.of();
    if (policy != null && strings(policy.get("writers")).contains(event.get("source"))) {
      routed = (String) key;
    } else if (key == null && stringList(links, true, true)) {
      var ids = strings(links);
      var targets = ids.stream().map(earlier::get).toList();
      boolean accepted =
          targets.stream()
              .allMatch(
                  a ->
                      a != null
                          && "accepted".equals(a.status())
                          && time(a.event(), "recorded_at") <= time(event, "recorded_at"));
      if (accepted && targets.stream().map(a -> a.event().get("key")).distinct().count() == 1) {
        String candidate = (String) targets.getFirst().event().get("key");
        if (strings(object(policies.get(candidate)).get("writers")).contains(event.get("source"))) {
          routed = candidate;
          basisIds = ids;
        }
      }
    }
    return new EvidenceAdmission(
        event, reasons.isEmpty() ? "accepted" : "pending", List.copyOf(reasons), routed, basisIds);
  }

  static boolean groundedSpan(String value, String source) {
    if (!text(value) || source == null) {
      return false;
    }
    for (int position = source.indexOf(value);
        position >= 0;
        position = source.indexOf(value, position + 1)) {
      if (groundedAt(value, source, position)) {
        return true;
      }
    }
    return false;
  }

  static boolean groundedAt(String value, String source, int position) {
    if (!text(value) || source == null || position < 0 || !source.startsWith(value, position)) {
      return false;
    }
    int end = position + value.length();
    boolean left =
        position == 0 || !(word(source.codePointBefore(position)) && word(value.codePointAt(0)));
    boolean right =
        end == source.length()
            || !(word(value.codePointBefore(value.length())) && word(source.codePointAt(end)));
    return left && right;
  }

  private static boolean word(int codepoint) {
    int type = Character.getType(codepoint);
    return Character.isLetter(codepoint)
        || Character.isDigit(codepoint)
        || type == Character.LETTER_NUMBER
        || type == Character.OTHER_NUMBER
        || type == Character.NON_SPACING_MARK
        || type == Character.COMBINING_SPACING_MARK
        || type == Character.ENCLOSING_MARK
        || type == Character.CONNECTOR_PUNCTUATION;
  }
}
