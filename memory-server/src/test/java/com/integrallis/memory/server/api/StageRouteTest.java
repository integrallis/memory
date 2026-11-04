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
package com.integrallis.memory.server.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.inference.PredicateResolver;
import com.integrallis.memory.inference.ChatModel;
import com.integrallis.memory.inference.ModelRef;
import com.integrallis.memory.server.consolidation.LocalSummarizer;
import com.integrallis.memory.server.extraction.LocalFactExtractor;
import org.junit.jupiter.api.Test;

/**
 * The route {@code /api/v1/config} reports for each model-backed stage (#134). The summarizer and
 * reranker beans are not built under the test profile, so their routes are checked here, against
 * the same function the endpoint calls.
 */
class StageRouteTest {

  private static ChatModel stub(String route) {
    return new ChatModel() {
      @Override
      public String id() {
        return "modeljars:org.example:stub:1";
      }

      @Override
      public String route() {
        return route;
      }

      @Override
      public String complete(String system, String user, int maxTokens) {
        return "";
      }
    };
  }

  private static final ModelRef LOCAL = ModelRef.parse("s", "modeljars:org.example:stub:1");
  private static final ModelRef HOSTED = ModelRef.parse("s", "openai:gpt-4o-mini-2024-07-18");

  @Test
  void anOffStageReportsTheRouteItsSettingSelectsMarkedOffWhateverItsBean() {
    // #201: the default's locality is visible before anyone switches the stage on.
    assertThat(ConfigController.route(false, LOCAL, new LocalSummarizer(stub("modeljars/x"))))
        .isEqualTo("modeljars (off)");
    assertThat(ConfigController.route(false, LOCAL, null)).isEqualTo("modeljars (off)");
    assertThat(ConfigController.route(false, HOSTED, null)).isEqualTo("hosted (off)");
  }

  @Test
  void aLocalStageReportsItsModelsRoute() {
    assertThat(
            ConfigController.route(
                true,
                LOCAL,
                new LocalSummarizer(stub("modeljars/rust-ffm template=chatml-no-think"))))
        .isEqualTo("modeljars/rust-ffm template=chatml-no-think");
    assertThat(
            ConfigController.route(
                true,
                LOCAL,
                new LocalFactExtractor(
                    stub("modeljars/java template=t"), PredicateResolver.morphologyOnly(), 0)))
        .isEqualTo("modeljars/java template=t");
  }

  @Test
  void aStageThatIsOnWithoutABeanOrWithAnotherBeanSaysSo() {
    assertThat(ConfigController.route(true, LOCAL, null)).isEqualTo("absent");
    assertThat(ConfigController.route(true, LOCAL, "something else"))
        .isEqualTo("custom java.lang.String");
  }

  @Test
  void theModelKeyIsTheIdTheStagePins() {
    assertThat(ConfigController.pinned(LOCAL)).isEqualTo("modeljars:org.example:stub:1");
    assertThat(ConfigController.pinned(HOSTED)).isEqualTo("gpt-4o-mini-2024-07-18");
  }

  @Test
  void aModelThatCannotSayWhereItRunsIsUnreportedNotGuessed() {
    ChatModel bare =
        new ChatModel() {
          @Override
          public String id() {
            return "x";
          }

          @Override
          public String complete(String system, String user, int maxTokens) {
            return "";
          }
        };
    assertThat(bare.route()).isEqualTo("unreported");
  }
}
