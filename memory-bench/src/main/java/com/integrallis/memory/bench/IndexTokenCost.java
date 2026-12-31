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
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.projection.Projection;
import com.integrallis.memory.inference.LocalChatModel;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Map;

/**
 * #21: what {@code MEMORY.md} costs a reader at 100, 1,000 and 10,000 entries of LongMemEval-S, in
 * the local default model family's own tokens. The rendered index for each size is written beside
 * the counts, so the independent oracle ({@code
 * benchmark-results/2026-12-14-index-token-cost/capture_tokens.py}) counts the same bytes.
 *
 * <p>Arguments: the output directory, the LongMemEval-S file, and the tokenizer's model id ({@code
 * modeljars:<coordinate>}).
 */
public final class IndexTokenCost {

  private static final int[] SIZES = {100, 1_000, 10_000};

  /** One widely used coding agent loads only the first 200 lines of its index. */
  static final int LOADED_LINES = 200;

  private IndexTokenCost() {}

  public static void main(String[] args) throws IOException {
    var out = Path.of(args[0]);
    var data = Path.of(args[1]);
    var tokenizerModel = args[2];
    Files.createDirectories(out);
    var turns = ProjectionRenderSweep.turns(data, SIZES[SIZES.length - 1]);
    var scope = MemoryScope.of("bench", "longmemeval-s");
    try (var tokenizer =
        LocalChatModel.open(tokenizerModel, 1, org.modeljars.ModelLoadOptions.UNBOUNDED_CONTEXT)) {
      for (var size : SIZES) {
        try (var store =
            new MemoryStore(
                new InMemoryDocumentStore(),
                new BruteForceVectorIndex(1),
                null,
                RetrievalSettings.defaults().semanticOnly())) {
          store.admissionJournal(AdmissionJournal.inMemory(new ArrayList<>()));
          for (var turn : turns.subList(0, size)) {
            store.remember(
                MemoryRecord.create(
                    turn.id(),
                    scope,
                    MemoryType.EPISODIC,
                    turn.content(),
                    Map.of("authority", "IMPORT"),
                    turn.at()),
                new float[] {1});
          }
          var index =
              Projection.renderTree(
                      store.records(scope),
                      store.journalEntries(scope),
                      com.integrallis.memory.core.projection.ProjectionPolicy.unlimited(),
                      store.constructionOf(scope))
                  .get("MEMORY.md");
          Files.writeString(out.resolve("MEMORY-" + size + ".md"), index, StandardCharsets.UTF_8);
          var lines = index.split("\n", -1);
          var head =
              String.join(
                  "\n", java.util.Arrays.copyOf(lines, Math.min(LOADED_LINES, lines.length)));
          var result = new java.util.LinkedHashMap<String, Object>();
          result.put("entries", size);
          result.put("lines", index.lines().count());
          result.put("bytes", index.getBytes(StandardCharsets.UTF_8).length);
          result.put("tokenizer", tokenizer.id());
          result.put("tokenizerRoute", tokenizer.route());
          result.put("artifactSha256", tokenizer.provenance().artifactSha256());
          result.put("tokens", tokenizer.tokenCount(index));
          result.put("tokensFirst200Lines", tokenizer.tokenCount(head));
          result.put("maxHeapBytes", Runtime.getRuntime().maxMemory());
          result.put("finishedAt", java.time.Instant.now().toString());
          var json = ProjectionRenderSweep.json(result) + "\n";
          Files.writeString(out.resolve("index-" + size + ".json"), json);
          System.out.print(json);
        }
      }
    }
  }
}
