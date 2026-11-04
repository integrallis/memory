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

import com.integrallis.memory.api.inference.PredicateResolver;
import java.util.List;

/** {@link HostedBaseUrlTest}'s child: builds one hosted stage from the environment and calls it. */
public final class HostedStageProbe {

  private static final String MODEL = "gpt-4o-mini-2024-07-18";

  private HostedStageProbe() {}

  public static void main(String[] args) {
    var hosted = HostedModels.openAi();
    try {
      switch (args[0]) {
        case "summarizer" ->
            System.out.println(hosted.summarizer(MODEL).summarize(List.of("a", "b"), "Summarize."));
        case "reranker" ->
            System.out.println(hosted.reranker(MODEL).rerank("q", List.of("a", "b")));
        case "facts" ->
            System.out.println(
                hosted
                    .factExtractor(MODEL, PredicateResolver.morphologyOnly())
                    .extract("Ana lives in Lisbon."));
        default -> throw new IllegalArgumentException(args[0]);
      }
    } catch (RuntimeException failed) {
      System.out.println("failed: " + failed);
    }
  }
}
