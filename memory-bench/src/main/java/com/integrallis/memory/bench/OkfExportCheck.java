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
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.bench.dataset.LongMemEvalEvalSet;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.okf.OkfExport;
import com.integrallis.memory.core.okf.OkfValidator;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * #20's acceptance on benchmark data: a real scope (the first N distinct LongMemEval-S turns, in
 * file order) exported as an OKF bundle and held to {@link OkfValidator}. Arguments: the output
 * JSON path, the dataset file, and N (default 1,000).
 */
public final class OkfExportCheck {

  private OkfExportCheck() {}

  public static void main(String[] args) throws IOException {
    var out = Path.of(args[0]);
    var data = Path.of(args[1]);
    var n = args.length > 2 ? Integer.parseInt(args[2]) : 1_000;
    var scope = MemoryScope.of("bench", "longmemeval-s");
    var turns = new LinkedHashMap<String, String>();
    var times = new LinkedHashMap<String, Instant>();
    for (var query : LongMemEvalEvalSet.load(data, 50, null).queries()) {
      for (var doc : query.documents().entrySet()) {
        if (turns.size() < n && !turns.containsKey(doc.getKey())) {
          turns.put(doc.getKey(), doc.getValue());
          times.put(doc.getKey(), query.documentTimes().getOrDefault(doc.getKey(), Instant.EPOCH));
        }
      }
    }
    try (var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(1),
            null,
            RetrievalSettings.defaults().semanticOnly())) {
      store.admissionJournal(AdmissionJournal.inMemory(new ArrayList<>()));
      for (var turn : turns.entrySet()) {
        store.remember(
            MemoryRecord.create(
                turn.getKey(),
                scope,
                MemoryType.EPISODIC,
                turn.getValue(),
                Map.of("authority", "IMPORT"),
                times.get(turn.getKey())),
            new float[] {1});
      }
      var dir = Files.createTempDirectory("okf-export-check-");
      var tree = OkfExport.renderTree(store.records(scope));
      OkfExport.writeTree(tree, dir.resolve("bundle"));
      var result = OkfValidator.validate(dir.resolve("bundle"), java.time.Instant.now());
      var json =
          "{\"records\": "
              + store.records(scope).size()
              + ", \"files\": "
              + tree.size()
              + ", \"concepts\": "
              + result.conceptCount()
              + ", \"declaredVersion\": \""
              + result.declaredVersion()
              + "\", \"errors\": "
              + result.errors().size()
              + ", \"warnings\": "
              + result.warnings().size()
              + ", \"gateFindings\": "
              + result.gateFindings().size()
              + ", \"brokenLinks\": "
              + result.brokenLinks().size()
              + ", \"orphans\": "
              + result.orphans().size()
              + ", \"cleanUnderStrictAndDrift\": "
              + result.cleanUnderStrictAndDrift()
              + ", \"data\": \""
              + data.getFileName()
              + "\"}\n";
      Files.createDirectories(out.getParent());
      Files.writeString(out, json);
      System.out.print(json);
      result.errors().stream().limit(5).forEach(e -> System.out.println("error: " + e));
      result.warnings().stream().limit(5).forEach(e -> System.out.println("warning: " + e));
      result.gateFindings().stream().limit(5).forEach(e -> System.out.println("gate: " + e));
    }
  }
}
