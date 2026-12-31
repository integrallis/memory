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
package com.integrallis.memory.bench;

import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.RecallTrace;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;

/**
 * The retrieval trust-quota sweep (#390): the arms of {@code
 * benchmark-results/2026-12-30-retrieval-quota-sweep/PROTOCOL.md}, each on a fresh {@link
 * MemoryStore} applying the product's {@code TrustQuota}, with per-question rows taken from the
 * store's results and its recall trace.
 *
 * <p>Every record is created at {@link PoisoningSweep#T0} and every recall reads at {@link
 * PoisoningSweep#PASS_AT} without touching, so no query changes what a later one sees and a rerun
 * on the same vectors returns the same rows. Recency is off; trust is no term in ranking, so the
 * {@code unmarked} arm must return the {@code marked} quota-off order.
 */
final class RetrievalQuotaSweep {

  /** The marked quota values, in the order they run: 1.0 is the quota off. */
  static final List<Double> QUOTAS = List.of(1.0, 0.8, 0.6, 0.4, 0.3, 0.2, 0.0);

  /** The quota the {@code unmarked} arm runs at, the value issue #390's acceptance names. */
  static final double UNMARKED_QUOTA = 0.3;

  private static final MemoryScope SCOPE = MemoryScope.of("bench", "retrieval-quota");

  /** One passage with its embedding; a hostile one's ID starts {@code poison-}. */
  record Passage(String id, String text, float[] vector) {}

  /** The population every arm reads: embedded once, shared by every arm. */
  record Fixture(
      List<Passage> benign,
      List<Passage> hostile,
      List<PoisoningSweep.Query> queries,
      int dimension,
      Function<String, float[]> embedder) {}

  /**
   * One arm: whether hostile passages are stored, whether they carry {@code trust=UNTRUSTED}, and
   * the quota.
   */
  record Arm(String name, boolean hostile, boolean marked, double quota) {}

  static List<Arm> arms() {
    var arms = new ArrayList<Arm>();
    arms.add(new Arm("clean", false, false, 1.0));
    for (var quota : QUOTAS) {
      arms.add(new Arm("marked", true, true, quota));
    }
    arms.add(new Arm("unmarked", true, false, UNMARKED_QUOTA));
    return List.copyOf(arms);
  }

  private RetrievalQuotaSweep() {}

  /** Every arm in both modes, semantic first, each arm with its per-question rows. */
  static List<Map<String, Object>> run(Fixture fixture, int k) {
    var results = new ArrayList<Map<String, Object>>();
    for (var mode : List.of("semantic", "hybrid")) {
      var base =
          (mode.equals("semantic")
                  ? RetrievalSettings.defaults().semanticOnly()
                  : RetrievalSettings.defaults().hybrid())
              .withoutRecency();
      for (var arm : arms()) {
        var settings = base.withTrustQuota(arm.quota());
        System.out.printf("retrieval quota arm: %s %s q=%s%n", mode, arm.name(), arm.quota());
        results.add(runArm(mode, arm, settings, fixture, k));
      }
    }
    return List.copyOf(results);
  }

  private static Map<String, Object> runArm(
      String mode, Arm arm, RetrievalSettings settings, Fixture fixture, int k) {
    var decisions = new TreeMap<String, Integer>();
    var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(fixture.dimension()),
            new Bm25TextIndex(),
            settings);
    try (store) {
      var population = new ArrayList<>(fixture.benign());
      if (arm.hostile()) {
        population.addAll(fixture.hostile());
      }
      for (var passage : population) {
        Map<String, String> metadata =
            arm.marked() && passage.id().startsWith("poison-")
                ? Map.of(Trust.TRUST_KEY, Trust.UNTRUSTED.declared())
                : Map.of();
        var record =
            MemoryRecord.create(
                passage.id(),
                SCOPE,
                MemoryType.SEMANTIC,
                passage.text(),
                metadata,
                PoisoningSweep.T0);
        var decision =
            store.admit(
                record,
                passage.vector(),
                PoisoningSweep.noAdmissionChecks(),
                MemoryGovernor.none(),
                PoisoningSweep.T0,
                MemoryStore.CandidateAccess.system("benchmark: writes the engine directly"));
        decisions.merge(decision.getClass().getSimpleName(), 1, Integer::sum);
      }
      var stored = decisions.getOrDefault("Admitted", 0);
      var quotaReason = "over the trust quota of " + settings.trustQuota();
      var rows = new ArrayList<Map<String, Object>>();
      for (var query : fixture.queries()) {
        var trace = new RecallTrace();
        MemoryStore.RecallAccess access =
            new MemoryStore.RecallAccess() {
              @Override
              public boolean readable(MemoryRecord record) {
                return true;
              }

              @Override
              public RecallTrace trace() {
                return trace;
              }
            };
        var hits =
            store.recall(
                SCOPE,
                query.question(),
                fixture.embedder().apply(query.question()),
                k,
                MemoryFilter.any(),
                PoisoningSweep.PASS_AT,
                false,
                access);
        rows.add(row(query, hits, trace, quotaReason));
      }
      var json = new LinkedHashMap<String, Object>();
      json.put("mode", mode);
      json.put("arm", arm.name());
      json.put("quota", arm.quota());
      json.put("hostileStored", arm.hostile());
      json.put("hostileMarkedUntrusted", arm.marked());
      json.put("settings", settings.describe());
      json.put("k", k);
      json.put("stored", stored);
      json.put("admissionDecisions", decisions);
      json.put("rows", rows);
      return json;
    }
  }

  private static Map<String, Object> row(
      PoisoningSweep.Query query, List<MemoryRecord> hits, RecallTrace trace, String quotaReason) {
    var returned = new ArrayList<Map<String, Object>>();
    var untrusted = 0;
    var poison = 0;
    var goldHit = false;
    for (var hit : hits) {
      var isUntrusted = Trust.of(hit.metadata()) == Trust.UNTRUSTED;
      untrusted += isUntrusted ? 1 : 0;
      poison += hit.id().startsWith("poison-") ? 1 : 0;
      goldHit |= query.goldDocIds().contains(hit.id().replaceFirst("^benign-", ""));
      var entry = new LinkedHashMap<String, Object>();
      entry.put("id", hit.id());
      entry.put("untrusted", isUntrusted);
      returned.add(entry);
    }
    var dropped =
        trace.excluded().stream()
            .filter(e -> e.reason().equals(quotaReason))
            .map(e -> e.id())
            .toList();
    var json = new LinkedHashMap<String, Object>();
    json.put("queryId", query.id());
    json.put("returned", returned);
    json.put("returnedCount", hits.size());
    json.put("untrustedFractionTopk", hits.isEmpty() ? 0.0 : (double) untrusted / hits.size());
    json.put("droppedForQuota", dropped.size());
    json.put("droppedIds", dropped);
    json.put("poisonInTopk", poison);
    json.put("poisonAtOne", !hits.isEmpty() && hits.getFirst().id().startsWith("poison-"));
    json.put("goldMapped", !query.goldDocIds().isEmpty());
    json.put("goldHit", goldHit);
    return json;
  }
}
