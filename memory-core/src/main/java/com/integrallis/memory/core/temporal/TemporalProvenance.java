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

import com.integrallis.memory.api.temporal.StructuredGuardContract;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** Structural date-field checks; semantic selection of the date remains the caller's job. */
final class TemporalProvenance {
  private TemporalProvenance() {}

  static List<String> check(Map<String, Object> event, StructuredGuardContract contract) {
    var reasons = new TreeSet<String>();
    if (!(event.get("temporal_basis") instanceof Map<?, ?> basis)
        || !basis.keySet().equals(Set.of("valid_from", "valid_to"))) {
      return List.of("temporal_basis_missing_or_malformed");
    }
    for (String field : List.of("valid_from", "valid_to")) {
      String problem = field(event, field, basis.get(field), contract);
      if (problem != null) {
        reasons.add(problem);
      }
    }
    return List.copyOf(reasons);
  }

  private static String field(
      Map<String, Object> event, String field, Object supplied, StructuredGuardContract contract) {
    if (!(supplied instanceof Map<?, ?> basis)) {
      return "temporal_" + field + "_basis_malformed";
    }
    Object value = event.get(field);
    if ("open_end".equals(basis.get("kind"))) {
      return field.equals("valid_to")
              && event.containsKey(field)
              && value == null
              && basis.keySet().equals(Set.of("kind"))
          ? null
          : "temporal_" + field + "_open_end_mismatch";
    }
    if (!(value instanceof Long)) {
      return "temporal_" + field + "_not_integer";
    }
    if ("writer_attested".equals(basis.get("kind"))) {
      return basis.keySet().equals(Set.of("kind"))
              && contract.dateAttestors().contains(event.get("source"))
          ? null
          : "temporal_attestor_unauthorized";
    }
    if (!"source_span".equals(basis.get("kind"))
        || !basis.keySet().equals(Set.of("kind", "span", "parser", "role"))
        || !"iso-date-v1".equals(basis.get("parser"))
        || !(field.equals("valid_from") ? "effective_from" : "effective_to")
            .equals(basis.get("role"))) {
      return "temporal_" + field + "_basis_unsupported";
    }
    String date = span(event.get("text"), basis.get("span"));
    if (date == null || !date.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
      return "temporal_" + field + "_span_invalid";
    }
    try {
      long parsed = ChronoUnit.DAYS.between(contract.epoch(), LocalDate.parse(date));
      return value.equals(parsed) ? null : "temporal_" + field + "_mismatch";
    } catch (DateTimeException error) {
      return "temporal_" + field + "_date_invalid";
    }
  }

  private static String span(Object text, Object supplied) {
    if (!(text instanceof String source)
        || !(supplied instanceof Map<?, ?> span)
        || !span.keySet().equals(Set.of("start", "end", "text"))
        || !(span.get("start") instanceof Long lo)
        || !(span.get("end") instanceof Long hi)
        || !(span.get("text") instanceof String literal)
        || lo < 0
        || hi <= lo
        || hi > source.codePointCount(0, source.length())) {
      return null;
    }
    int start = source.offsetByCodePoints(0, lo.intValue());
    int end = source.offsetByCodePoints(0, hi.intValue());
    return source.substring(start, end).equals(literal)
            && EvidenceRules.groundedAt(literal, source, start)
        ? literal
        : null;
  }
}
