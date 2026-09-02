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
package com.integrallis.memory.inference;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.model.MemoryMessage;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * The extractor's contract with the model: what the prompt demands and how the reply is read.
 *
 * <p>Tests use a scripted model — the contract is the prompt text and the parser, neither of which
 * needs weights to verify. Whether real models honour the contract is a benchmark question, not a
 * unit-test one.
 */
class GroundedExtractorTest {

  private static final Instant NOW = Instant.parse("2026-03-15T10:00:00Z");

  private static List<MemoryMessage> conversation(String... contents) {
    return java.util.Arrays.stream(contents)
        .map(content -> MemoryMessage.user(content, NOW))
        .toList();
  }

  @Test
  void thePromptCarriesTheGroundingRulesTheDateAndTheConversation() {
    var prompt = new AtomicReference<String>();
    var extractor =
        new GroundedExtractor(
            p -> {
              prompt.set(p);
              return "NONE";
            });

    extractor.extract(conversation("I moved to Lisbon yesterday."), NOW);

    assertThat(prompt.get())
        .contains("resolve every pronoun")
        .contains("always \"User\"")
        .contains("relative dates")
        .contains("Current date: 2026-03-15")
        .contains("USER: I moved to Lisbon yesterday.")
        .contains("output exactly: NONE")
        // The reference prompt's rule the first draft here missed: the user's given name never
        // enters stored text (memory-extraction.st, pronoun rule 1).
        .contains("Never store the application user's given name");
  }

  @Test
  void wellFormedLinesBecomeMemoriesWithTheirFields() {
    var extractor =
        new GroundedExtractor(
            p ->
                """
                semantic | User prefers email over phone. | preferences | User | -
                episodic | User moved to Lisbon. | relocation | User, Lisbon | 2026-03-14
                """);

    var memories = extractor.extract(conversation("irrelevant"), NOW);

    assertThat(memories).hasSize(2);
    assertThat(memories.getFirst().typeId()).isEqualTo("semantic");
    assertThat(memories.getFirst().topics()).containsExactly("preferences");
    assertThat(memories.getFirst().eventDate()).isEmpty();
    var moved = memories.get(1);
    assertThat(moved.typeId()).isEqualTo("episodic");
    assertThat(moved.entities()).containsExactly("User", "Lisbon");
    assertThat(moved.eventDate()).contains(Instant.parse("2026-03-14T00:00:00Z"));
  }

  @Test
  void noneMeansNoMemoriesAndAnEmptyConversationNeverCallsTheModel() {
    var calls = new AtomicReference<>(0);
    var extractor =
        new GroundedExtractor(
            p -> {
              calls.set(calls.get() + 1);
              return "NONE";
            });

    assertThat(extractor.extract(conversation("hi there"), NOW)).isEmpty();
    assertThat(extractor.extract(List.of(), NOW)).isEmpty();
    assertThat(calls.get()).isEqualTo(1);
  }

  @Test
  void malformedLinesAreSkippedAndCountedNeverSilentlyDropped() {
    var extractor =
        new GroundedExtractor(
            p ->
                """
                Here are the memories I found:
                semantic | User prefers email. | - | - | -
                procedural | not a recognised type | - | - | -
                just some prose without any separator
                ```
                """);

    var memories = extractor.extract(conversation("irrelevant"), NOW);

    // One good memory survives; the chatter, the unknown type, and the prose are each counted.
    assertThat(memories).hasSize(1);
    assertThat(memories.getFirst().text()).isEqualTo("User prefers email.");
    assertThat(extractor.skippedLines()).isEqualTo(3);
  }

  @Test
  void labelEchoesAndQuotesAreToleratedTheWaySmallModelsActuallyAnswer() {
    // Observed verbatim from qwen3-0.6b in the workbench demo: the model echoes the header
    // labels into each field and quotes the text. That is an answer, not a failure.
    var extractor =
        new GroundedExtractor(
            p ->
                "TYPE: SEMANTIC | TEXT: \"User prefers tea\" | TOPICS: preferences | ENTITIES: User | DATE: -");

    var memories = extractor.extract(conversation("irrelevant"), NOW);

    assertThat(memories).hasSize(1);
    assertThat(memories.getFirst().typeId()).isEqualTo("semantic");
    assertThat(memories.getFirst().text()).isEqualTo("User prefers tea");
    assertThat(memories.getFirst().topics()).containsExactly("preferences");
    assertThat(extractor.skippedLines()).isZero();
  }

  @Test
  void thePromptContainsNoCopyableExampleSentences() {
    // A small model copied the prompt's own illustration ("prefers tea") into its output as if
    // it were extracted content. Grounding rules are now stated abstractly, and this pins that
    // no quotable example sentence returns.
    var prompt = new AtomicReference<String>();
    new GroundedExtractor(
            p -> {
              prompt.set(p);
              return "NONE";
            })
        .extract(conversation("anything"), NOW);

    assertThat(prompt.get()).doesNotContain("Alice").doesNotContain("prefers tea");
  }

  @Test
  void anEpisodicMemoryWithAnUnparsableDateKeepsTheMemoryAndCountsTheLoss() {
    var extractor = new GroundedExtractor(p -> "episodic | User moved. | - | - | last Tuesday");

    var memories = extractor.extract(conversation("irrelevant"), NOW);

    assertThat(memories).hasSize(1);
    assertThat(memories.getFirst().eventDate()).isEmpty();
    assertThat(extractor.skippedLines()).isEqualTo(1);
  }
}
