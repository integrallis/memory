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
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.inference.ModelJarsEmbedder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** A released-coordinate functional demo, not a retrieval-quality benchmark. */
public final class MemoryDemo {
  private static final String MODEL =
      "org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2";
  private static final Principal RIDER = Principal.user("alex", "phoenix-demo");
  private static final MemoryScope SCOPE = MemoryScope.of("phoenix-demo", "alex");

  private MemoryDemo() {}

  public static void main(String[] args) throws Exception {
    // Keep the evidence available for inspection; never delete a caller's directory.
    Path directory = Files.createTempDirectory("memory-release-demo-");
    System.out.println("store=" + directory);
    System.out.println("model=" + MODEL);
    long start = System.nanoTime();
    try (var embedder = ModelJarsEmbedder.open(MODEL)) {
      timing("model_open", start);
      start = System.nanoTime();
      embedder.embed("Public transit connects people and cities.");
      timing("embedding_warmup", start);
      start = System.nanoTime();
      try (var memory = Memory.builder().embedder(embedder).persistentIn(directory).build()) {
        timing("store_open", start);
        start = System.nanoTime();
        memory.remember(RIDER, record("preference", "Alex prefers light rail to driving."));
        memory.remember(RIDER, record("destination", "Alex's meetup is at the Tempe library."));
        var other = Principal.user("sam", "phoenix-demo");
        memory.remember(
            other,
            MemoryRecord.create(
                "private",
                MemoryScope.of("phoenix-demo", "sam"),
                MemoryType.SEMANTIC,
                "Sam's private destination is the airport.",
                Map.of("authority", "HUMAN"),
                Instant.now()));
        timing("ingest", start);
        check(
            memory.get(other, MemoryScope.of("phoenix-demo", "sam"), "private").isPresent(),
            "Was Sam's private record actually stored?");
        // Unreadable IDs look absent, so the API does not disclose that another user's ID exists.
        check(
            memory.get(RIDER, MemoryScope.of("phoenix-demo", "sam"), "private").isEmpty(),
            "Is Sam's record hidden when Alex requests its exact scope and ID?");
        start = System.nanoTime();
        memory.recall(RIDER, SCOPE, "How does Alex prefer to travel?", 3);
        timing("recall_warmup", start);
        checkRecall(memory, "How does Alex prefer to travel?", "preference");
        checkRecall(memory, "Where is Alex's meetup?", "destination");
        check(
            memory.get(RIDER, SCOPE, "private").isEmpty(),
            "Does Alex's scope exclude Sam's private record?");
      }
      start = System.nanoTime();
      try (var reopened = Memory.builder().embedder(embedder).persistentIn(directory).build()) {
        timing("store_reopen", start);
        start = System.nanoTime();
        reopened.reindexAll();
        timing("reindex_after_reopen", start);
        check(
            reopened.get(RIDER, SCOPE, "preference").isPresent(),
            "Does the preference survive closing and reopening the store?");
        checkRecall(reopened, "Where is Alex's meetup?", "destination");
      }
    }
    System.out.println("PASS: functional rubric; these timings are observations, not a benchmark.");
  }

  private static MemoryRecord record(String id, String text) {
    return MemoryRecord.create(
        id, SCOPE, MemoryType.SEMANTIC, text, Map.of("authority", "HUMAN"), Instant.now());
  }

  private static void checkRecall(Memory memory, String question, String expectedId) {
    long start = System.nanoTime();
    List<MemoryRecord> recalled = memory.recall(RIDER, SCOPE, question, 3);
    timing("warm_recall", start);
    System.out.println("Question: " + question);
    recalled.forEach(record -> System.out.println("  " + record.id() + ": " + record.content()));
    check(
        recalled.stream().anyMatch(record -> record.id().equals(expectedId)),
        "Is the supporting record retrieved?");
    check(
        recalled.stream().allMatch(record -> record.scope().equals(SCOPE)),
        "Are all returned records in Alex's scope?");
  }

  private static void check(boolean passed, String question) {
    System.out.println((passed ? "PASS: " : "FAIL: ") + question);
    if (!passed) throw new IllegalStateException(question);
  }

  private static void timing(String phase, long start) {
    System.out.printf(
        Locale.ROOT, "timing phase=%s ms=%.3f%n", phase, (System.nanoTime() - start) / 1_000_000.0);
  }
}
