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
package com.integrallis.memory.server;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.inference.Reranker;
import com.integrallis.memory.inference.ChatModel;
import com.integrallis.memory.inference.ChatReplay;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * models#392: chat replay wraps the server's {@link LocalModels} under test, and a model it records
 * must still open under the stage's own context bound. The wrapper is the server's own
 * post-processor in record mode over a temporary fixture directory; the seam beneath it records the
 * bound each load received.
 */
class ChatReplayWiringBoundTest {

  private static final String COORDINATE = "modeljars:org.example:stub-chat:1.0.0";

  @Test
  void aRecordedModelOpensUnderTheBoundItsStageAskedFor(@TempDir Path fixtures) {
    var loads = new ArrayList<Integer>();
    var settings = ChatReplayWiring.Settings.of(true, "record", fixtures.toString());
    var wrapped =
        (LocalModels) settings.postProcessAfterInitialization(recording(loads), "localModels");

    wrapped.chat(COORDINATE, 3072);
    wrapped.chat(COORDINATE, 16384);

    assertThat(loads).containsExactly(3072, 16384);
  }

  private static LocalModels recording(List<Integer> loads) {
    return new LocalModels() {
      @Override
      public ChatModel chat(String configured, int maxContextLength) {
        loads.add(maxContextLength);
        return new ChatReplay.Recordable() {
          @Override
          public String id() {
            return configured;
          }

          @Override
          public String route() {
            return "modeljars/stub template=stub";
          }

          @Override
          public String complete(String system, String user, int maxTokens) {
            return "recorded";
          }

          @Override
          public ChatReplay.Provenance provenance() {
            return new ChatReplay.Provenance(
                "org.example:stub-chat:1.0.0", "0".repeat(64), "stub", "stub");
          }
        };
      }

      @Override
      public Reranker reranker(String configured) {
        throw new AssertionError("no reranker in this test");
      }
    };
  }
}
