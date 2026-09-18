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
import com.integrallis.memory.api.temporal.StructuredMemory;
import com.integrallis.memory.api.temporal.TemporalQuery;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Synchronous opt-in structured evidence with immutable admission and review-resolution histories.
 * Application-authenticated sources and metadata are required; no source string authenticates
 * itself. Every operation uses caller-supplied time, and no method invokes a model or executes an
 * agent action.
 */
public final class StructuredTemporalMemory implements StructuredMemory {
  private final Map<String, Object> policies;
  private final GuardValidation guard;
  private Map<String, EvidenceAdmission> evidence = new LinkedHashMap<>();
  private Map<String, EvidenceAdmission> resolutions = new LinkedHashMap<>();
  private final List<Operation> operations = new ArrayList<>();

  public StructuredTemporalMemory(Map<String, Object> policies) {
    this(policies, null);
  }

  StructuredTemporalMemory(Map<String, Object> policies, GuardValidation guard) {
    this.policies = StructuredData.copyMap(policies);
    EvidenceRules.policies(this.policies);
    this.guard = guard;
  }

  @Override
  public synchronized List<Map<String, Object>> ingestEvents(List<Map<String, Object>> events) {
    return append(events, true);
  }

  @Override
  public synchronized List<Map<String, Object>> resolvePending(
      List<Map<String, Object>> decisions) {
    return append(decisions, false);
  }

  private List<Map<String, Object>> append(List<Map<String, Object>> supplied, boolean isEvidence) {
    var previous = isEvidence ? evidence : resolutions;
    var other = isEvidence ? resolutions : evidence;
    var staged = new LinkedHashMap<>(previous);
    var receipts = new ArrayList<Map<String, Object>>();
    for (var source : supplied) {
      var event = StructuredData.copyMap(source);
      TemporalFields.envelope(event, isEvidence);
      String id = (String) event.get("id");
      if (other.containsKey(id)) {
        throw new IllegalArgumentException("Identity already belongs to another operation: " + id);
      }
      var prior = staged.get(id);
      if (prior != null) {
        if (!prior.event().equals(event)) {
          throw new IllegalArgumentException("Immutable identity cannot be overwritten: " + id);
        }
        receipts.add(StructuredData.copyMap(prior.receipt(true)));
        continue;
      }
      var admission =
          isEvidence
              ? EvidenceRules.admit(event, policies, staged)
              : ResolutionRules.admit(event, policies, evidence);
      if (guard != null) {
        admission = guard.apply(admission, isEvidence);
      }
      staged.put(id, admission);
      receipts.add(StructuredData.copyMap(admission.receipt(false)));
    }
    for (String id : staged.keySet()) {
      if (!previous.containsKey(id)) {
        operations.add(new Operation(isEvidence ? "evidence" : "resolution", id));
      }
    }
    if (isEvidence) {
      evidence = staged;
    } else {
      resolutions = staged;
    }
    return List.copyOf(receipts);
  }

  @Override
  public synchronized Map<String, Object> snapshot() {
    var ordered = new ArrayList<Map<String, Object>>();
    for (var operation : operations) {
      var admission =
          (operation.kind().equals("evidence") ? evidence : resolutions).get(operation.id());
      ordered.add(
          fields(
              "type",
              operation.kind(),
              "event",
              admission.event(),
              "receipt",
              admission.receipt(false)));
    }
    var result =
        fields(
            "format",
            "cantor-lifecycle-memory-v1",
            "policies",
            policies,
            "operations",
            ordered,
            "admissions",
            evidence.values().stream().map(a -> a.audit(true)).toList(),
            "resolutions",
            resolutions.values().stream().map(a -> a.audit(false)).toList());
    if (guard != null) {
      result.put("format", "cantor-guarded-lifecycle-v1");
      result.put("guard_contract", guard.contract().asData());
      result.put("guard_contract_sha256", guard.digest());
    }
    return StructuredData.copyMap(result);
  }

  /** The persisted-form receipt of one evidence admission, or null when the id is unknown. */
  public synchronized Map<String, Object> evidenceReceipt(String id) {
    var admission = evidence.get(id);
    return admission == null ? null : StructuredData.copyMap(admission.receipt(false));
  }

  @Override
  public synchronized List<Map<String, Object>> acceptedEvents() {
    return evidence.values().stream()
        .filter(a -> a.status().equals("accepted"))
        .map(EvidenceAdmission::event)
        .toList();
  }

  @Override
  public synchronized Map<String, Object> retrieve(
      TemporalQuery query, Map<String, double[]> vectors) {
    return new TemporalRetrieval(policies, evidence, resolutions, query).retrieve(vectors);
  }

  synchronized Map<String, Object> retrieveScoped(
      TemporalQuery query, Set<String> keys, Map<String, double[]> vectors) {
    var scopedPolicies = new LinkedHashMap<String, Object>();
    keys.forEach(key -> scopedPolicies.put(key, policies.get(key)));
    return new TemporalRetrieval(
            scopedPolicies, scoped(evidence, keys), scoped(resolutions, keys), query, keys)
        .retrieve(vectors);
  }

  private static Map<String, EvidenceAdmission> scoped(
      Map<String, EvidenceAdmission> source, Set<String> keys) {
    var result = new LinkedHashMap<String, EvidenceAdmission>();
    source.forEach(
        (id, admission) -> {
          if (keys.contains(admission.event().get("key"))
              || (admission.reviewKey() != null && keys.contains(admission.reviewKey()))) {
            result.put(id, admission);
          }
        });
    return result;
  }

  private record Operation(String kind, String id) {}
}
