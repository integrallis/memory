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
import static org.junit.jupiter.api.Assumptions.abort;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * Records {@link RecordedChatFixtureTest}'s fixture from the real model, then replays what it just
 * wrote. Opt-in: it opens SmolLM2 360M (about 386 MB of weights) and runs generation, so it runs
 * only when {@code -PchatReplay.record=true} passes the fixture directory as {@value #DIRECTORY};
 * {@code ./gradlew :memory-inference:test -PchatReplay.record=true --tests '*RealModelRecordTest'}
 * re-records the committed file. It skips rather than fails when the weights cannot be loaded.
 */
class RealModelRecordTest {

  static final String DIRECTORY = "memory.chatReplay.recordDir";

  @Test
  void recordingTheRealModelThenReplayingItGivesTheSameAnswer() {
    var target = System.getProperty(DIRECTORY, "");
    assumeTrue(!target.isBlank(), "re-recording is opt-in: -PchatReplay.record=true");
    var dir = Path.of(target);
    ChatModel recorder;
    try {
      recorder =
          ChatReplay.open(
              ChatReplay.Mode.RECORD,
              dir,
              RecordedChatFixtureTest.MODEL,
              c -> LocalChatModel.open(c, 1, org.modeljars.ModelLoadOptions.UNBOUNDED_CONTEXT));
    } catch (RuntimeException | LinkageError e) {
      abort("chat model unavailable, skipping: " + e.getMessage());
      return;
    }
    String live;
    String again;
    try {
      live =
          recorder.complete(
              RecordedChatFixtureTest.SYSTEM,
              RecordedChatFixtureTest.USER,
              RecordedChatFixtureTest.MAX_TOKENS);
      // Greedy decoding: the same prompt on the same machine answers the same text.
      again =
          recorder.complete(
              RecordedChatFixtureTest.SYSTEM,
              RecordedChatFixtureTest.USER,
              RecordedChatFixtureTest.MAX_TOKENS);
    } finally {
      if (recorder instanceof AutoCloseable closeable) {
        try {
          closeable.close();
        } catch (Exception e) {
          throw new IllegalStateException(e);
        }
      }
    }
    System.out.println("[chat-replay] recorded: " + live);
    assertThat(again).isEqualTo(live);

    var replay =
        ChatReplay.open(
            ChatReplay.Mode.REPLAY,
            dir,
            RecordedChatFixtureTest.MODEL,
            configured -> {
              throw new AssertionError("replay must never open the live model");
            });
    assertThat(
            replay.complete(
                RecordedChatFixtureTest.SYSTEM,
                RecordedChatFixtureTest.USER,
                RecordedChatFixtureTest.MAX_TOKENS))
        .isEqualTo(live);
  }
}
