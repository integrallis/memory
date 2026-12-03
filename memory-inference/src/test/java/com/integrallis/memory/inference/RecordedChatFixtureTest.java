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
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * Replays the fixture committed under {@code src/test/resources/chat-replay}, which {@link
 * RealModelRecordTest} recorded from a real local model: SmolLM2 360M Instruct, Q8_0 ({@value
 * #MODEL}). Runs on every build with no weights: the answer below is what that model said, served
 * from the file, and a prompt it was never asked fails.
 */
class RecordedChatFixtureTest {

  /** The smallest qualified chat model the repository already uses (demos/workbench). */
  static final String MODEL =
      "modeljars:org.modeljars.huggingface:huggingfacetb.smollm2-360m-instruct-gguf.q8_0:2.0.0-q8_0.1";

  static final String SYSTEM = "You answer in one short sentence.";
  static final String USER = "What is the capital of France?";
  static final int MAX_TOKENS = 24;

  /** What the model answered when the fixture was recorded (see the fixture file). */
  static final String RECORDED = "Paris";

  static Path committedFixtures() {
    try {
      var url = RecordedChatFixtureTest.class.getResource("/chat-replay");
      assertThat(url).as("chat-replay fixtures on the test classpath").isNotNull();
      return Path.of(url.toURI());
    } catch (URISyntaxException e) {
      throw new IllegalStateException(e);
    }
  }

  private static ChatModel replay() {
    return ChatReplay.open(
        ChatReplay.Mode.REPLAY,
        committedFixtures(),
        MODEL,
        configured -> {
          throw new AssertionError("replay must never open the live model");
        });
  }

  @Test
  void theCommittedFixtureNamesTheRealModelItsArtifactAndTemplate() throws Exception {
    var text = Files.readString(ChatReplay.fixtureFile(committedFixtures(), MODEL));
    assertThat(text)
        .contains("\"coordinate\" : \"" + MODEL.substring(LocalChatModel.PREFIX.length()) + "\"")
        .containsPattern("\"artifactSha256\" : \"[0-9a-f]{64}\"")
        .containsPattern("\"backend\" : \"[^\"]+\"")
        .containsPattern("\"promptTemplate\" : \"[^\"]+\"");
  }

  @Test
  void theRecordedAnswerIsServedIdenticallyEveryTime() {
    var model = replay();
    for (var round = 0; round < 3; round++) {
      assertThat(model.complete(SYSTEM, USER, MAX_TOKENS)).isEqualTo(RECORDED);
    }
    assertThat(model.id()).isEqualTo(MODEL);
  }

  @Test
  void aPromptTheModelWasNeverAskedIsAMissNotAGuess() {
    var model = replay();
    assertThatIllegalStateException()
        .isThrownBy(() -> model.complete(SYSTEM, "What is the capital of Spain?", MAX_TOKENS))
        .withMessageContaining("chat replay miss");
  }
}
