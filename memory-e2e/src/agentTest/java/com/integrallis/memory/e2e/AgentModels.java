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
package com.integrallis.memory.e2e;

import com.integrallis.memory.inference.ChatModel;
import com.integrallis.memory.inference.ChatReplay;
import com.integrallis.memory.inference.LocalChatModel;
import java.net.URISyntaxException;
import java.nio.file.Path;

/**
 * A model for an agent's real-model turns, through memory-inference's {@link ChatReplay}: replayed
 * from {@code src/agentTest/resources/chat-replay} by default, so CI needs no weights and every run
 * gets the same words; recorded from the real local model when the run passes {@code
 * -Pagent.record=true} (the task then sets {@value #MODE} to {@code record} and {@value #DIR} to
 * the source directory, and the fixture is committed).
 */
final class AgentModels {

  static final String MODE = "memory.agent.chatReplay";
  static final String DIR = "memory.agent.chatReplayDir";

  /** SmolLM2 360M Instruct Q8_0: the smallest qualified chat model the repository already uses. */
  static final String SMALL =
      "modeljars:org.modeljars.huggingface:huggingfacetb.smollm2-360m-instruct-gguf.q8_0:2.0.0-q8_0.1";

  private AgentModels() {}

  static ChatModel open(String configured) {
    var mode = ChatReplay.Mode.parse(System.getProperty(MODE, "replay"));
    var dir = System.getProperty(DIR, "");
    return ChatReplay.open(
        mode,
        dir.isBlank() ? committed() : Path.of(dir),
        configured,
        // 0 is ModelLoadOptions.UNBOUNDED_CONTEXT: no bound of memory's own, as before
        // (models#392).
        c -> LocalChatModel.open(c, 1, 0));
  }

  private static Path committed() {
    var url = AgentModels.class.getResource("/chat-replay");
    if (url == null) {
      throw new IllegalStateException("no chat-replay fixtures on the agentTest classpath");
    }
    try {
      return Path.of(url.toURI());
    } catch (URISyntaxException e) {
      throw new IllegalStateException(e);
    }
  }
}
