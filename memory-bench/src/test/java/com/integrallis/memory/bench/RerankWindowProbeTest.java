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

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The window probe counts pairs whose untruncated length exceeds a reranker's window. A pair at
 * exactly the window fits; one token over does not; and the count is kept per configuration and per
 * query so a rate can be stated beside the result it caps.
 */
class RerankWindowProbeTest {

  @TempDir Path directory;

  /** A length function that counts words, standing in for a tokenizer. */
  private static int words(String query, String document) {
    return query.split(" ").length + document.split(" ").length + 3;
  }

  @Test
  void countsPairsOverTheWindowPerConfigurationAndQuery() throws IOException {
    var pairs = directory.resolve("pairs.jsonl");
    var recorder = new CountingReranker("stub", (query, documents) -> List.of());
    recorder.recordPairs(pairs);
    recorder.label("hybrid");
    // window 8: "q" (1) + 3 specials leaves 4 words for a document.
    recorder.rerank("q", List.of("a b c d", "a b c d e", "a"));
    recorder.rerank("r", List.of("a"));
    recorder.label("semantic-only");
    recorder.rerank("q", List.of("a b c d e f"));
    recorder.closePairs();

    var tallies =
        RerankWindowProbe.tally(Files.readAllLines(pairs), RerankWindowProbeTest::words, 8);

    var hybrid = tallies.get("hybrid");
    assertThat(hybrid.pairs()).isEqualTo(4);
    assertThat(hybrid.overWindow()).isEqualTo(1);
    assertThat(hybrid.queries()).isEqualTo(2);
    assertThat(hybrid.queriesWithOverWindow()).isEqualTo(1);
    assertThat(hybrid.longest()).isEqualTo(9);
    var semantic = tallies.get("semantic-only");
    assertThat(semantic.pairs()).isEqualTo(1);
    assertThat(semantic.overWindow()).isEqualTo(1);
  }
}
