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

import com.integrallis.memory.api.inference.FactExtractor;
import com.integrallis.memory.api.inference.PredicateResolver;
import com.integrallis.memory.api.inference.Reranker;
import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.server.consolidation.OpenAiSummarizer;
import com.integrallis.memory.server.extraction.LlmFactExtractor;
import com.integrallis.memory.server.rerank.OpenAiReranker;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * How the server builds a hosted client for a stage whose model is named {@code openai:<id>}
 * (#201). Reached only through that prefix: no stage builds one by default. Its own bean, as {@link
 * LocalModels} is, so a test can point a hosted stage at a stub endpoint and prove the route.
 *
 * <p>Every hosted client counts its construction in {@link #constructed()}, wherever it is built
 * from, and {@code /api/v1/config} reports the count ({@code hostedClientsConstructed}). That count
 * is how a test, or an operator, proves a configuration calls no vendor: it is read off the
 * clients' own constructors, not off a setting.
 */
public interface HostedModels {

  /**
   * Hosted fact extraction.
   *
   * @param model the vendor's model id, without the {@code openai:} prefix
   */
  FactExtractor factExtractor(String model, PredicateResolver resolver);

  /** A hosted summarizer for {@code model}, the vendor's id. */
  Summarizer summarizer(String model);

  /** A hosted listwise reranker for {@code model}, the vendor's id. */
  Reranker reranker(String model);

  /** The OpenAI-compatible clients, reading their key and base URL from the environment. */
  static HostedModels openAi() {
    return new HostedModels() {
      @Override
      public FactExtractor factExtractor(String model, PredicateResolver resolver) {
        return new LlmFactExtractor(model, resolver);
      }

      @Override
      public Summarizer summarizer(String model) {
        return new OpenAiSummarizer(model);
      }

      @Override
      public Reranker reranker(String model) {
        return new OpenAiReranker(model);
      }
    };
  }

  /** How many hosted clients this process has tried to construct, from any code path. */
  static int constructed() {
    return Count.CONSTRUCTED.get();
  }

  /** Called first thing by every hosted client's constructor. */
  static void constructing() {
    Count.CONSTRUCTED.incrementAndGet();
  }

  /** Holder for the process-wide count; an interface cannot own mutable state directly. */
  final class Count {
    private static final AtomicInteger CONSTRUCTED = new AtomicInteger();

    private Count() {}
  }
}
