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
package com.integrallis.memory.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.admission.TypedDecisionGate;
import com.integrallis.memory.api.inference.PredicateResolver;
import com.integrallis.memory.api.inference.PredicateVocabulary;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/** Adversarial review of PR #475. */
@Timeout(60)
class Review475Test {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

  @TempDir Path dir;

  private static MemoryStore newStore() {
    return new MemoryStore(
        new InMemoryDocumentStore(),
        new BruteForceVectorIndex(16),
        new Bm25TextIndex(),
        RetrievalSettings.defaults());
  }

  private static MemoryRecord claim(
      MemoryScope scope,
      String id,
      String predicate,
      String text,
      Instant at,
      Map<String, String> extra) {
    var metadata = new HashMap<String, String>(extra);
    metadata.put("subject", "project-alpha");
    metadata.put("predicate", predicate);
    return MemoryRecord.create(id, scope, MemoryType.SEMANTIC, text, metadata, at);
  }

  private static float[] axis(int i) {
    var v = new float[16];
    v[i % 16] = 1;
    return v;
  }

  // ---------------------------------------------------------------------------------------------
  // R2. The quota writer is the agentId the request names, and nothing authenticates it: a writer
  //     that sends a fresh agentId per write is a fresh writer each time, so the quota bounds
  //     nothing. All three records land in the same segment (segmentKey ignores the agent).
  // ---------------------------------------------------------------------------------------------
  @Test
  void rotatingTheAgentIdDoesNotGetRoundTheQuota() {
    try (var store = newStore()) {
      store.admissionQuota(new InMemoryAdmissionQuota(1));
      var refused = 0;
      for (var i = 0; i < 3; i++) {
        var scope = JORDAN.withAgent("a" + i);
        var d =
            store.admit(
                MemoryRecord.create(
                    "n" + i, scope, MemoryType.SEMANTIC, "Flood note " + i, Map.of(), T0),
                axis(i),
                AdmissionSettings.defaults(),
                MemoryGovernor.none(),
                T0,
                com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                    "test: writes the engine directly"));
        if (d instanceof AdmissionDecision.Refused) {
          refused++;
        }
      }
      assertThat(
              store.recall(
                  JORDAN,
                  "flood",
                  axis(0),
                  10,
                  com.integrallis.memory.api.query.MemoryFilter.any(),
                  T0))
          // Edited from the review's version, which asserted that all three landed (the bypass it
          // demonstrated): with the quota keyed on the segment's user, only the first does.
          .as("one segment, one admission")
          .hasSize(1);
      assertThat(refused)
          .as("a quota of 1 refuses the other two, whatever the agentId")
          .isEqualTo(2);
    }
  }

  // ---------------------------------------------------------------------------------------------
  // R4. Perfect-oracle equivalence, harder than the PR's property test: several agents in one
  //     segment, equal timestamps, identical embeddings (semantic dedup live), a declared
  //     multi-valued relation beside a single-valued one, supersede (PUT) and retraction mixed in,
  //     and an oracle that knows cardinality (NEW for two values of a many-valued relation).
  //     Compares decision classes per step and the open set at the end.
  // ---------------------------------------------------------------------------------------------
  @Test
  void aCardinalityAwarePerfectOracleMatchesTheRuleOverMixedRoutes() {
    var vocabulary =
        PredicateVocabulary.of(
            Map.of(
                "owner",
                new PredicateVocabulary.Term("owner", Optional.of(true), Optional.empty()),
                "speaks",
                new PredicateVocabulary.Term("speaks", Optional.of(false), Optional.empty())));
    TypedDecisionGate oracle =
        (c, i) -> {
          var many = "speaks".equals(c.metadata().get("predicate"));
          var decision =
              c.content().equals(i.content())
                  ? TypedDecisionGate.Decision.DUPLICATE
                  : many ? TypedDecisionGate.Decision.NEW : TypedDecisionGate.Decision.CONTRADICTS;
          return new TypedDecisionGate.Result(decision, 0.99);
        };
    var scopes = List.of(JORDAN, JORDAN.withAgent("a1"), JORDAN.withAgent("a2"));
    var trusts = List.of("AUTHORITATIVE", "REPORTED", "UNTRUSTED");
    var values = List.of("Alice", "Bob", "Carol");
    var mismatches = new ArrayList<String>();
    for (var seed = 0; seed < 300 && mismatches.size() < 5; seed++) {
      var random = new java.util.Random(seed);
      var gated = newStore();
      var plain = newStore();
      for (var s : List.of(gated, plain)) {
        s.predicateSchema(PredicateResolver.using(vocabulary));
      }
      gated.typedDecisionGate(oracle, 0.7, 0.8);
      var ids = new ArrayList<String>();
      try {
        for (var step = 0; step < 25; step++) {
          var at = T0.plusSeconds(random.nextInt(3)); // equal timestamps are common
          var predicate = random.nextBoolean() ? "owner" : "speaks";
          var text = values.get(random.nextInt(values.size())) + " " + predicate + " alpha.";
          var extra = Map.of(Trust.TRUST_KEY, trusts.get(random.nextInt(trusts.size())));
          var scope = scopes.get(random.nextInt(scopes.size()));
          var id = "r" + step;
          var roll = random.nextInt(6);
          String a;
          String b;
          if (roll == 0 && !ids.isEmpty()) {
            var target = ids.get(random.nextInt(ids.size()));
            var claim = InvalidationClaim.of(at, InvalidationReason.RETRACTED, "u", at);
            a = String.valueOf(safe(() -> gated.invalidate(JORDAN, target, claim)));
            b = String.valueOf(safe(() -> plain.invalidate(JORDAN, target, claim)));
          } else if (roll == 1 && !ids.isEmpty()) {
            var target = ids.get(random.nextInt(ids.size()));
            var replacement = claim(scope, id, predicate, text, at, extra);
            a =
                safe(
                    () ->
                        gated.supersede(
                            JORDAN,
                            target,
                            null,
                            replacement,
                            axis(0),
                            AdmissionSettings.defaults(),
                            MemoryGovernor.none(),
                            at,
                            "w",
                            com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                                "test: writes the engine directly")));
            b =
                safe(
                    () ->
                        plain.supersede(
                            JORDAN,
                            target,
                            null,
                            replacement,
                            axis(0),
                            AdmissionSettings.defaults(),
                            MemoryGovernor.none(),
                            at,
                            "w",
                            com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                                "test: writes the engine directly")));
            ids.add(id);
          } else {
            var record = claim(scope, id, predicate, text, at, extra);
            a =
                safe(
                    () ->
                        gated.admit(
                            record,
                            axis(0),
                            AdmissionSettings.defaults(),
                            MemoryGovernor.none(),
                            at,
                            com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                                "test: writes the engine directly")));
            b =
                safe(
                    () ->
                        plain.admit(
                            record,
                            axis(0),
                            AdmissionSettings.defaults(),
                            MemoryGovernor.none(),
                            at,
                            com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                                "test: writes the engine directly")));
            ids.add(id);
          }
          if (!a.equals(b)) {
            mismatches.add("seed " + seed + " step " + step + ": gated " + a + " plain " + b);
            break;
          }
        }
        if (!openIds(gated).equals(openIds(plain))) {
          mismatches.add(
              "seed " + seed + " open: gated " + openIds(gated) + " plain " + openIds(plain));
        }
      } finally {
        gated.close();
        plain.close();
      }
    }
    assertThat(mismatches).isEmpty();
  }

  private static String safe(java.util.function.Supplier<Object> work) {
    try {
      var r = work.get();
      return r instanceof AdmissionDecision d ? d.getClass().getSimpleName() : String.valueOf(r);
    } catch (RuntimeException e) {
      return e.getClass().getSimpleName();
    }
  }

  private static List<String> openIds(MemoryStore s) {
    var out = new ArrayList<String>();
    for (var p : List.of("owner", "speaks")) {
      s.history(JORDAN, "project-alpha", p).stream()
          .filter(r -> r.validity().isOpenValidity() && r.validity().isCurrentRecord())
          .forEach(r -> out.add(r.id()));
    }
    out.sort(null);
    return out;
  }

  // ---------------------------------------------------------------------------------------------
  // R5. supersede() settles the quota before its "nothing changed" check, so an over-quota
  //     writer's no-op PUT (identical content) is a 429 instead of the ExactDuplicate it is,
  // against
  //     the PR's rule that exact duplicates are neither refused nor counted.
  // ---------------------------------------------------------------------------------------------
  @Test
  void aNoOpUpdatePastTheQuotaIsAnExactDuplicateNotARefusal() {
    try (var store = newStore()) {
      store.admissionQuota(new InMemoryAdmissionQuota(1));
      store.admit(
          claim(JORDAN, "m1", "owner", "Alice owns project alpha.", T0, Map.of()),
          axis(0),
          AdmissionSettings.defaults(),
          MemoryGovernor.none(),
          T0,
          com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
              "test: writes the engine directly"));
      var d =
          store.supersede(
              JORDAN,
              "m1",
              null,
              claim(JORDAN, "m2", "owner", "Alice owns project alpha.", T0, Map.of()),
              axis(0),
              AdmissionSettings.defaults(),
              MemoryGovernor.none(),
              T0.plusSeconds(1),
              "w",
              com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                  "test: writes the engine directly"));
      assertThat(d).isInstanceOf(AdmissionDecision.ExactDuplicate.class);
    }
  }
}
