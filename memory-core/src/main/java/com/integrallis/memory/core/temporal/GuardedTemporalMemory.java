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

import com.integrallis.memory.api.temporal.GuardedStructuredMemory;
import com.integrallis.memory.api.temporal.ScopedTemporalQuery;
import com.integrallis.memory.api.temporal.StructuredData;
import com.integrallis.memory.api.temporal.StructuredGuardContract;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * Opt-in in-memory guard contract. Callers authenticate principals and resource bindings before
 * using this API. Date parsing verifies a supplied span, not its natural-language interpretation.
 * This entry point does not expose legacy raw-history retrieval or provide durable storage.
 */
public final class GuardedTemporalMemory implements GuardedStructuredMemory {
  private final GuardValidation guard;
  private final StructuredTemporalMemory memory;

  public GuardedTemporalMemory(Map<String, Object> policies, StructuredGuardContract contract) {
    guard = new GuardValidation(contract, policies);
    memory = new StructuredTemporalMemory(policies, guard);
  }

  @Override
  public List<Map<String, Object>> ingestEvents(List<Map<String, Object>> events) {
    return memory.ingestEvents(events);
  }

  @Override
  public List<Map<String, Object>> resolvePending(List<Map<String, Object>> decisions) {
    return memory.resolvePending(decisions);
  }

  @Override
  public Map<String, Object> retrieveScoped(
      ScopedTemporalQuery request, Map<String, double[]> vectors) {
    if (!guard.contract().catalogVersion().equals(request.catalogVersion())) {
      throw new IllegalArgumentException("Query catalog version does not match the bound contract");
    }
    var keys = new LinkedHashSet<String>();
    guard
        .contract()
        .descriptors()
        .forEach(
            (key, descriptor) -> {
              if (descriptor.equals(request.resource())) {
                keys.add(key);
              }
            });
    var result = readerPacket(memory.retrieveScoped(request.query(), keys, vectors));
    result.put(
        "binding",
        fields(
            "status",
            keys.isEmpty() ? "unrecognized" : "matched",
            "catalog_version",
            request.catalogVersion(),
            "resource",
            request.resource().asData(),
            "keys",
            List.copyOf(keys),
            "contract_sha256",
            guard.digest()));
    return StructuredData.copyMap(result);
  }

  private static Map<String, Object> readerPacket(Map<String, Object> audit) {
    var packet = new LinkedHashMap<String, Object>();
    for (String field :
        List.of(
            "mode",
            "status",
            "hits",
            "current_support",
            "review",
            "support_semantics",
            "support_complete_for_selected_keys",
            "incomplete_keys",
            "scores")) {
      packet.put(field, audit.get(field));
    }
    var counters = new LinkedHashMap<String, Object>();
    if (audit.get("diagnostics") instanceof Map<?, ?> diagnostics) {
      diagnostics.forEach(
          (key, value) -> {
            if (key instanceof String name && value instanceof Number) counters.put(name, value);
          });
    }
    packet.put("diagnostics", counters);
    return packet;
  }

  @Override
  public Map<String, Object> snapshot() {
    return memory.snapshot();
  }

  @Override
  public List<Map<String, Object>> acceptedEvents() {
    return memory.acceptedEvents();
  }
}
