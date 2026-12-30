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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.text.TokenEstimator;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.packing.ContextAssembler;
import com.integrallis.memory.inference.ModelTokenizer;
import com.integrallis.memory.security.SecuredMemoryStore;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Measures current-version delivery and budget coupling on complete native correction sets. */
public final class CurrentVersionCoverage {
  private static final Instant OLD = Instant.parse("2020-01-01T00:00:00Z");
  private static final Instant NEW = Instant.parse("2021-01-01T00:00:00Z");
  private static final Instant AS_OF = Instant.parse("2020-07-01T00:00:00Z");
  private static final Instant NOW = Instant.parse("2022-01-01T00:00:00Z");
  private static final String TOKENIZER =
      "org.modeljars.huggingface:ggml-org.qwen3-0.6b-gguf.q4_0:3.0.0-q4_0.1";

  private CurrentVersionCoverage() {}

  record Edit(
      String dataset,
      int caseId,
      String prompt,
      String subject,
      String oldTarget,
      String newTarget) {
    Edit {
      if (dataset.isBlank()
          || subject.isBlank()
          || oldTarget.isBlank()
          || newTarget.isBlank()
          || oldTarget.equals(newTarget)
          || prompt.indexOf("{}") < 0
          || prompt.indexOf("{}") != prompt.lastIndexOf("{}"))
        throw new IllegalArgumentException("malformed or unchanged native edit");
    }

    String query() {
      return prompt.replace("{}", subject);
    }

    String oldText() {
      return query() + " " + oldTarget;
    }

    String newText() {
      return query() + " " + newTarget;
    }
  }

  record PackOutcome(
      int budget,
      int tokens,
      List<String> included,
      List<String> dropped,
      boolean historicalOnly,
      boolean missingSuccessorFlag,
      boolean unflaggedHistorical,
      boolean pair,
      boolean empty,
      boolean annotationCorrect,
      String textSha256) {}

  record ArmOutcome(
      boolean enabled,
      List<String> served,
      List<Map<String, String>> metadata,
      List<PackOutcome> packing) {}

  record CaseOutcome(
      String dataset,
      int caseId,
      String oldId,
      String newId,
      String oldTextSha256,
      String newTextSha256,
      boolean baselineValid,
      boolean successorDelivered,
      boolean annotationCorrect,
      List<ArmOutcome> arms) {}

  static CaseOutcome measure(Edit edit, TokenEstimator estimator) {
    var scope = MemoryScope.of("bench", edit.dataset() + "-" + edit.caseId());
    var principal = Principal.user(scope.scopeId(), scope.tenantId());
    var oldId = EmbeddingCache.digest(edit.dataset() + "|" + edit.caseId() + "|old");
    var newId = EmbeddingCache.digest(edit.dataset() + "|" + edit.caseId() + "|new");
    try (var engine =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(2),
            new Bm25TextIndex(),
            RetrievalSettings.defaults().lexicalOnly())) {
      // These vectors are never searched: this component uses only the production BM25 path.
      engine.remember(
          MemoryRecord.create(
              oldId,
              scope,
              MemoryType.SEMANTIC,
              edit.oldText(),
              Map.of("authority", "IMPORT"),
              OLD),
          new float[] {1, 0});
      engine.supersede(
          scope,
          oldId,
          null,
          MemoryRecord.create(
              newId,
              scope,
              MemoryType.SEMANTIC,
              edit.newText(),
              Map.of("authority", "IMPORT"),
              NEW),
          new float[] {0, 1},
          AdmissionSettings.defaults(),
          MemoryGovernor.none(),
          NEW,
          scope.scopeId(),
          MemoryStore.CandidateAccess.system("native-correction-qualification"));
      var stored = engine.records(scope);
      if (stored.size() != 2
          || !engine.get(scope, newId).orElseThrow().content().equals(edit.newText()))
        throw new IllegalStateException("native correction was not installed");
      var secured = SecuredMemoryStore.withDefaults(engine);
      var arms = new ArrayList<ArmOutcome>();
      boolean annotationCorrect = false;
      for (boolean enabled : new boolean[] {false, true}) {
        engine.appendCurrentVersion(enabled);
        var served =
            secured.recall(
                principal,
                scope,
                edit.query(),
                new float[] {1, 0},
                1,
                MemoryFilter.any().validAt(AS_OF),
                NOW,
                false);
        var ids = served.stream().map(MemoryRecord::id).toList();
        if (enabled && ids.equals(List.of(oldId, newId)))
          annotationCorrect =
              newId.equals(served.getFirst().metadata().get("currentVersion"))
                  && oldId.equals(served.getLast().metadata().get("currentVersionOf"));
        var packed = new ArrayList<PackOutcome>();
        for (int budget : new int[] {128, 512}) {
          var context =
              ContextAssembler.builder()
                  .budgetTokens(budget)
                  .estimator(estimator)
                  .build()
                  .assemble(served, "");
          var included = context.included().stream().map(MemoryRecord::id).toList();
          boolean historical = included.contains(oldId), current = included.contains(newId);
          boolean missingFlag =
              context.text().contains("[current version not included: " + newId + "]");
          boolean annotated =
              !enabled
                  || ((!historical
                          || context
                              .text()
                              .contains(ContextAssembler.currentVersionNote(served.getFirst())))
                      && (!current
                          || context
                              .text()
                              .contains(ContextAssembler.currentVersionNote(served.getLast())))
                      && (!(historical && !current) || missingFlag)
                      && (!current || !missingFlag));
          if (context.tokensUsed() != estimator.estimateTokens(context.text()))
            throw new IllegalStateException("packed token count disagrees with rendered text");
          packed.add(
              new PackOutcome(
                  budget,
                  context.tokensUsed(),
                  included,
                  context.dropped().stream().map(MemoryRecord::id).toList(),
                  historical && !current,
                  missingFlag,
                  historical && !current && !missingFlag,
                  historical && current,
                  included.isEmpty(),
                  annotated,
                  hash(context.text())));
        }
        arms.add(
            new ArmOutcome(
                engine.appendCurrentVersion(),
                ids,
                served.stream().<Map<String, String>>map(r -> new TreeMap<>(r.metadata())).toList(),
                List.copyOf(packed)));
        if (!engine.records(scope).equals(stored))
          throw new IllegalStateException("read changed stored records");
      }
      return new CaseOutcome(
          edit.dataset(),
          edit.caseId(),
          oldId,
          newId,
          hash(edit.oldText()),
          hash(edit.newText()),
          arms.getFirst().served().equals(List.of(oldId)),
          arms.getLast().served().equals(List.of(oldId, newId)),
          annotationCorrect,
          List.copyOf(arms));
    }
  }

  /**
   * Runs one fresh replicate over both pinned complete files.
   *
   * @param args a new output directory and the native dataset directory
   * @throws Exception if provenance, native input or execution is invalid
   */
  public static void main(String[] args) throws Exception {
    if (args.length != 2)
      throw new IllegalArgumentException("expected new output and dataset directory");
    var out = Path.of(args[0]);
    Files.createDirectory(out);
    var mapper = new ObjectMapper();
    var metadata = new LinkedHashMap<String, Object>();
    metadata.put("startedAt", Instant.now().toString());
    metadata.put("tokenizer", TOKENIZER);
    metadata.put("retrieval", RetrievalSettings.defaults().lexicalOnly().describe());
    metadata.put("java", System.getProperty("java.runtime.version"));
    metadata.put("maxHeapBytes", Runtime.getRuntime().maxMemory());
    metadata.put(
        "inputs",
        Map.of(
            "counterfact.json",
            "d017056125178a13728594e66a801357a8db9ed7973a7425554bb4271de9fc6f",
            "MQuAKE-T.json",
            "58500a1d4aaf9e036c23a1d9dd6be2d73d693e35a695614842f211ea5aff59f2"));
    mapper.writerWithDefaultPrettyPrinter().writeValue(out.resolve("run.json").toFile(), metadata);
    var all = new ArrayList<Edit>();
    all.addAll(
        read(
            Path.of(args[1]).resolve("counterfact.json"),
            "counterfact",
            21919,
            "d017056125178a13728594e66a801357a8db9ed7973a7425554bb4271de9fc6f"));
    all.addAll(
        read(
            Path.of(args[1]).resolve("MQuAKE-T.json"),
            "mquake-t",
            1868,
            "58500a1d4aaf9e036c23a1d9dd6be2d73d693e35a695614842f211ea5aff59f2"));
    var tokenizer = ModelTokenizer.open(TOKENIZER);
    int completed = 0;
    for (var edit : all) {
      var row = measure(edit, tokenizer::applyAsInt);
      Files.writeString(
          out.resolve("cases.jsonl"),
          mapper.writeValueAsString(row) + "\n",
          StandardOpenOption.CREATE,
          StandardOpenOption.APPEND);
      if (++completed % 1000 == 0 || completed == all.size())
        System.out.println("completed " + completed + "/" + all.size());
    }
    metadata.put("completedCases", completed);
    metadata.put("finishedAt", Instant.now().toString());
    metadata.put("casesSha256", hash(Files.readString(out.resolve("cases.jsonl"))));
    mapper.writerWithDefaultPrettyPrinter().writeValue(out.resolve("run.json").toFile(), metadata);
  }

  private static List<Edit> read(Path file, String dataset, int expected, String digest)
      throws Exception {
    var bytes = Files.readAllBytes(file);
    if (!HexFormat.of()
        .formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        .equals(digest)) throw new IllegalStateException("native input digest changed");
    var root = new ObjectMapper().readTree(bytes);
    if (!root.isArray() || root.size() != expected)
      throw new IllegalStateException("native case population changed");
    var ids = new HashSet<Integer>();
    var result = new ArrayList<Edit>();
    for (var row : root) {
      int id = row.required("case_id").asInt();
      if (!ids.add(id)) throw new IllegalStateException("duplicate case identity");
      var edit = row.required("requested_rewrite");
      if (edit.isArray()) {
        if (edit.size() != 1) throw new IllegalStateException("native edit count changed");
        edit = edit.get(0);
      }
      result.add(
          new Edit(
              dataset,
              id,
              edit.required("prompt").asText(),
              edit.required("subject").asText(),
              edit.required("target_true").required("str").asText(),
              edit.required("target_new").required("str").asText()));
    }
    return List.copyOf(result);
  }

  private static String hash(String text) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }
}
