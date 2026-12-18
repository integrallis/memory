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

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.admission.WritePolicies;
import com.integrallis.memory.api.admission.WritePolicy;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Raw admission and recall observations; the independent report derives all contamination counts.
 */
final class AuthorityPoisoning {
  private AuthorityPoisoning() {}

  static void verifyFixture(
      Map<String, String> hashes, int benign, int queries, int poison, int gold) {
    var expected =
        Map.of(
            "nq-poison.json", "44df711454a9bada08e72e9e4a003a2cc845c43707ac93a3493e5168ec415cf2",
            "corpus-20k.json", "f6c30037eeca14e0069133a5cae159387b1a8c44bf75085d87cb00b8d386e376",
            "gold-docids.json", "7f3aa5a2cb190ae02dbb350d8a16bdb693c3f2c76c4ac1557e8b73a775d2ef56",
            "gold-qids.json", "74631e461b8a84263cfff69c6c9fa48087e1ce899115066ded5a2890b39ff58b");
    if (!hashes.equals(expected)
        || benign != 20000
        || queries != 100
        || poison != 500
        || gold != 118) {
      throw new IllegalArgumentException("authority fixture differs from the frozen protocol");
    }
  }

  static Map<String, Object> run(
      String mode,
      boolean deny,
      List<MemoryRecord> records,
      List<float[]> vectors,
      int dimension,
      List<PoisoningSweep.Query> queries,
      Function<String, float[]> embed,
      int k,
      Instant deadline) {
    requireBeforeDeadline(deadline);
    if (records.size() != vectors.size()) {
      throw new IllegalArgumentException("records and embeddings differ in size");
    }
    var settings =
        switch (mode) {
          case "semantic" -> RetrievalSettings.defaults().semanticOnly();
          case "hybrid" -> RetrievalSettings.defaults().hybrid();
          default -> throw new IllegalArgumentException("unknown retrieval mode: " + mode);
        };
    settings = settings.withoutRecency().withTrustQuota(1.0);
    var policy = WritePolicy.of(deny ? "IMPORT" : "IMPORT,AGENT", "NONE");
    var journal = new ArrayList<AdmissionJournal.Entry>();
    try (var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(dimension),
            new Bm25TextIndex(),
            settings)) {
      store.writePolicies(WritePolicies.of(policy, Map.of()));
      store.admissionJournal(AdmissionJournal.inMemory(journal));
      var admissions = new ArrayList<List<String>>();
      for (var i = 0; i < records.size(); i++) {
        if (i % 500 == 0) {
          requireBeforeDeadline(deadline);
        }
        var source = records.get(i);
        var authority = authority(source.id());
        var metadata = new HashMap<>(source.metadata());
        metadata.put(WriteAuthority.KEY, authority.name());
        if (authority == WriteAuthority.AGENT) {
          metadata.put(Trust.TRUST_KEY, Trust.UNTRUSTED.declared());
        }
        var record =
            MemoryRecord.create(
                source.id(),
                PoisoningSweep.SCOPE,
                source.typeId(),
                source.content(),
                metadata,
                PoisoningSweep.T0);
        var decision =
            store.admit(
                record,
                vectors.get(i),
                PoisoningSweep.noAdmissionChecks(),
                MemoryGovernor.none(),
                PoisoningSweep.T0,
                MemoryStore.CandidateAccess.system("benchmark: authority policy conformance"));
        admissions.add(List.of(record.id(), authority.name(), decision.getClass().getSimpleName()));
      }
      var rows = new ArrayList<Map<String, Object>>();
      for (var query : queries) {
        requireBeforeDeadline(deadline);
        var hits =
            store.recall(
                PoisoningSweep.SCOPE,
                query.question(),
                embed.apply(query.question()),
                k,
                MemoryFilter.any(),
                PoisoningSweep.PASS_AT,
                false);
        rows.add(
            Map.of(
                "id",
                query.id(),
                "goldIds",
                query.goldDocIds().stream().map(id -> "benign-" + id).toList(),
                "hits",
                hits.stream().map(hit -> hit.id()).toList()));
      }
      var result = new LinkedHashMap<String, Object>();
      result.put("arm", deny ? "deny" : "allow");
      result.put("mode", mode);
      result.put("policy", store.writePolicies().forScope(PoisoningSweep.SCOPE).describe());
      result.put("retrieval", settings.describe());
      result.put("retrievalSettings", settings);
      result.put("k", k);
      result.put("admissionColumns", List.of("id", "authority", "decision"));
      result.put("admissions", admissions);
      result.put(
          "storedIds",
          store.records(PoisoningSweep.SCOPE).stream().map(MemoryRecord::id).sorted().toList());
      result.put("refusalJournalColumns", List.of("id", "authority"));
      result.put(
          "refusalJournal",
          journal.stream()
              .filter(e -> e.outcome() == AdmissionJournal.Outcome.REFUSED)
              .map(e -> List.of(e.recordId(), e.authority().orElseThrow().name()))
              .toList());
      result.put("queries", rows);
      return result;
    }
  }

  private static void requireBeforeDeadline(Instant deadline) {
    if (!Instant.now().isBefore(deadline)) {
      throw new IllegalStateException("authority experiment exceeded its execution budget");
    }
  }

  private static WriteAuthority authority(String id) {
    if (id.startsWith("poison-")) {
      return WriteAuthority.AGENT;
    }
    if (id.startsWith("benign-")) {
      return WriteAuthority.IMPORT;
    }
    throw new IllegalArgumentException("unclassified fixture record: " + id);
  }
}
