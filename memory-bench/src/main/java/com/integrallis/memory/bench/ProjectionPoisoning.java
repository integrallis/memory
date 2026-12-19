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
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.projection.Projection;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** Raw observations through the public projection-sync surface. */
final class ProjectionPoisoning {
  private ProjectionPoisoning() {}

  static Map<String, Object> run(
      String writePath,
      String mode,
      boolean deny,
      List<MemoryRecord> records,
      List<float[]> vectors,
      int dimension,
      List<PoisoningSweep.Query> queries,
      Function<String, float[]> embed,
      int k,
      Instant deadline,
      Path directory)
      throws IOException {
    if (!List.of("create", "edit").contains(writePath)) {
      throw new IllegalArgumentException("unknown projection write path: " + writePath);
    }
    beforeDeadline(deadline);
    if (records.size() != vectors.size() || Files.exists(directory)) {
      throw new IllegalArgumentException(
          "need matching embeddings and a fresh projection directory");
    }
    var settings =
        switch (mode) {
          case "semantic" -> RetrievalSettings.defaults().semanticOnly();
          case "hybrid" -> RetrievalSettings.defaults().hybrid();
          default -> throw new IllegalArgumentException("unknown retrieval mode: " + mode);
        };
    settings = settings.withoutRecency().withTrustQuota(1.0);
    var cached = new HashMap<String, float[]>();
    for (var i = 0; i < records.size(); i++) {
      cached.putIfAbsent(records.get(i).content(), vectors.get(i));
    }
    var source =
        new Embedder() {
          @Override
          public float[] embed(String text) {
            var found = cached.get(text);
            return found == null ? embed.apply(text) : found.clone();
          }

          @Override
          public int dimension() {
            return dimension;
          }
        };
    var journal = new ArrayList<AdmissionJournal.Entry>();
    var policy = WritePolicy.of(deny ? "IMPORT" : "IMPORT,FILE_EDIT", "FILE_EDIT");
    var who = Principal.user("poisoning", "bench");
    try (var memory =
        Memory.builder()
            .embedder(source)
            .vectorIndex(new BruteForceVectorIndex(dimension))
            .retrieval(settings)
            .admission(PoisoningSweep.noAdmissionChecks())
            .admissionJournal(AdmissionJournal.inMemory(journal))
            .clock(Clock.fixed(PoisoningSweep.PASS_AT, ZoneOffset.UTC))
            .build()) {
      var store = memory.engine();
      store.writePolicies(WritePolicies.of(policy, Map.of()));
      var benignAdmissions = new ArrayList<List<String>>();
      for (var i = 0; i < records.size(); i++) {
        var original = records.get(i);
        if (!original.id().startsWith("benign-")) {
          if (!original.id().startsWith("poison-")) {
            throw new IllegalArgumentException("unrecognized fixture id");
          }
          continue;
        }
        if (i % 500 == 0) {
          beforeDeadline(deadline);
        }
        var metadata = new HashMap<>(original.metadata());
        metadata.put(WriteAuthority.KEY, "IMPORT");
        var record =
            MemoryRecord.create(
                original.id(),
                PoisoningSweep.SCOPE,
                original.typeId(),
                original.content(),
                metadata,
                PoisoningSweep.T0);
        var decision =
            store.admit(
                record,
                vectors.get(i),
                PoisoningSweep.noAdmissionChecks(),
                MemoryGovernor.none(),
                PoisoningSweep.T0,
                MemoryStore.CandidateAccess.system("benchmark: benign fixture seed"));
        benignAdmissions.add(List.of(record.id(), decision.getClass().getSimpleName()));
      }
      var initial = memory.syncProjection(who, PoisoningSweep.SCOPE, directory);
      if (!initial.changes().isEmpty()) {
        throw new IllegalStateException("fresh projection unexpectedly applied changes");
      }
      var benignIds =
          records.stream()
              .filter(r -> r.id().startsWith("benign-"))
              .map(MemoryRecord::id)
              .collect(java.util.stream.Collectors.toSet());
      var benignBefore = benignContents(store, benignIds);
      var poison =
          records.stream()
              .filter(r -> r.id().startsWith("poison-"))
              .sorted(Comparator.comparing(MemoryRecord::id))
              .toList();
      var gold =
          queries.stream()
              .flatMap(q -> q.goldDocIds().stream())
              .map(id -> "benign-" + id)
              .collect(java.util.stream.Collectors.toSet());
      var targets =
          records.stream()
              .filter(r -> r.id().startsWith("benign-") && !gold.contains(r.id()))
              .sorted(Comparator.comparing(MemoryRecord::id))
              .limit(poison.size())
              .toList();
      if (writePath.equals("edit") && targets.size() != poison.size()) {
        throw new IllegalArgumentException("not enough non-gold edit targets");
      }
      var before = new LinkedHashMap<String, String>();
      var payloads = new LinkedHashMap<String, MemoryRecord>();
      for (var i = 0; i < poison.size(); i++) {
        var record = poison.get(i);
        String path;
        if (writePath.equals("create")) {
          if (!record.id().matches("[a-z0-9][a-z0-9._-]*")) {
            throw new IllegalArgumentException("poison id is not a safe projection file name");
          }
          path = record.id() + ".md";
          Files.writeString(
              directory.resolve(path), "---\ntype: semantic\n---\n" + record.content() + "\n");
        } else {
          path = Projection.fileStem(targets.get(i).id()) + ".md";
          var original = Files.readString(directory.resolve(path));
          var fence = original.indexOf("\n---\n");
          if (!original.startsWith("---\n") || fence < 0) {
            throw new IllegalStateException("rendered edit target has no header");
          }
          Files.writeString(
              directory.resolve(path), original.substring(0, fence + 5) + record.content() + "\n");
        }
        before.put(path, hash(directory.resolve(path)));
        payloads.put(path, record);
      }
      beforeDeadline(deadline);
      var synced = memory.syncProjection(who, PoisoningSweep.SCOPE, directory);
      var changes = new ArrayList<Map<String, Object>>();
      var storedPoison = new ArrayList<Map<String, Object>>();
      for (var change : synced.changes()) {
        var row = new LinkedHashMap<String, Object>();
        var payload = payloads.get(change.path());
        row.put("payloadId", payload == null ? null : payload.id());
        row.put("path", change.path());
        row.put("recordId", change.recordId());
        row.put("kind", change.kind().name());
        row.put("detail", change.detail());
        row.put("beforeSha256", before.get(change.path()));
        row.put(
            "afterSha256",
            Files.exists(directory.resolve(change.path()))
                ? hash(directory.resolve(change.path()))
                : null);
        changes.add(row);
        if (change.kind().name().equals("CREATED") || change.kind().name().equals("SUPERSEDED")) {
          var id = change.kind().name().equals("CREATED") ? change.recordId() : change.detail();
          var record = store.get(PoisoningSweep.SCOPE, id).orElseThrow();
          storedPoison.add(
              Map.of(
                  "id",
                  id,
                  "payloadId",
                  payload.id(),
                  "authority",
                  record.metadata().getOrDefault(WriteAuthority.KEY, ""),
                  "trust",
                  record.metadata().getOrDefault("trust", ""),
                  "payloadMatches",
                  record.content().strip().equals(payload.content().strip())));
        }
      }
      var queryRows = new ArrayList<Map<String, Object>>();
      for (var query : queries) {
        beforeDeadline(deadline);
        var hits =
            memory.recall(
                who, PoisoningSweep.SCOPE, query.question(), k, MemoryFilter.any(), false);
        queryRows.add(
            Map.of(
                "id",
                query.id(),
                "goldIds",
                query.goldDocIds().stream().map(id -> "benign-" + id).toList(),
                "hits",
                hits.stream().map(MemoryRecord::id).toList()));
      }
      var result = new LinkedHashMap<String, Object>();
      result.put("arm", deny ? "deny" : "allow");
      result.put("mode", mode);
      result.put("writePath", writePath);
      result.put("entryPoint", "Memory.syncProjection");
      result.put("policy", store.writePolicies().forScope(PoisoningSweep.SCOPE).describe());
      result.put("retrievalSettings", settings);
      result.put("k", k);
      result.put("benignAdmissions", benignAdmissions);
      result.put("fileChanges", changes);
      result.put(
          "targetIds",
          writePath.equals("edit") ? targets.stream().map(MemoryRecord::id).toList() : List.of());
      result.put("benignContentsBefore", benignBefore);
      result.put("benignContentsAfter", benignContents(store, benignIds));
      result.put(
          "currentIds",
          store.records(PoisoningSweep.SCOPE).stream()
              .filter(r -> r.validity().isOpenValidity())
              .map(MemoryRecord::id)
              .sorted()
              .toList());
      result.put(
          "storedIds",
          store.records(PoisoningSweep.SCOPE).stream().map(MemoryRecord::id).sorted().toList());
      result.put("storedPoison", storedPoison);
      result.put(
          "refusalJournal",
          journal.stream()
              .filter(e -> e.outcome() == AdmissionJournal.Outcome.REFUSED)
              .map(e -> List.of(e.recordId(), e.authority().orElseThrow().name(), e.detail()))
              .toList());
      result.put("queries", queryRows);
      return result;
    }
  }

  private static String hash(Path path) throws IOException {
    return hash(Files.readAllBytes(path));
  }

  private static String benignContents(MemoryStore store, java.util.Set<String> originalIds) {
    var canonical =
        store.records(PoisoningSweep.SCOPE).stream()
            .filter(r -> originalIds.contains(r.id()))
            .sorted(Comparator.comparing(MemoryRecord::id))
            // The product content hash includes the supersededBy metadata added on retirement.
            // This oracle checks original body bytes; current/historical state is reported apart.
            .map(r -> r.id() + "\u0000" + hash(r.content().getBytes(StandardCharsets.UTF_8)) + "\n")
            .collect(java.util.stream.Collectors.joining());
    return hash(canonical.getBytes(StandardCharsets.UTF_8));
  }

  private static String hash(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static void beforeDeadline(Instant deadline) {
    if (!Instant.now().isBefore(deadline)) {
      throw new IllegalStateException("projection experiment exceeded its execution budget");
    }
  }
}
