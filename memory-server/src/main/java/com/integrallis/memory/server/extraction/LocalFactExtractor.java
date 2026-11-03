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
package com.integrallis.memory.server.extraction;

import com.integrallis.memory.api.inference.FactExtractor;
import com.integrallis.memory.api.inference.PredicateResolver;
import com.integrallis.memory.inference.ChatModel;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Fact extraction on a local model (#134): the same instruction and the same parser as {@link
 * LlmFactExtractor}, answered by a {@link ChatModel} instead of a hosted endpoint, so swapping the
 * model changes nothing but the model.
 */
public final class LocalFactExtractor implements FactExtractor, AutoCloseable {

  private final ChatModel model;
  private final PredicateResolver predicates;
  private final int maxOutputTokens;
  private final AtomicInteger calls = new AtomicInteger();
  private final AtomicInteger callFailures = new AtomicInteger();

  /**
   * @param maxOutputTokens the output cap per document; zero or less means the model's default
   */
  public LocalFactExtractor(ChatModel model, PredicateResolver predicates, int maxOutputTokens) {
    this.model = Objects.requireNonNull(model, "model");
    this.predicates = Objects.requireNonNull(predicates, "predicates");
    this.maxOutputTokens = maxOutputTokens;
  }

  /** What answers: {@code modeljars:<coordinate>}. */
  public String model() {
    return model.id();
  }

  /** Extraction calls made. */
  public int calls() {
    return calls.get();
  }

  /** Calls that failed and so extracted nothing; the caller stores the whole text instead. */
  public int callFailures() {
    return callFailures.get();
  }

  @Override
  public List<Fact> extract(String text) {
    return extract(text, List.of());
  }

  @Override
  public List<Fact> extract(String text, List<String> knownPredicates) {
    if (text == null || text.isBlank()) {
      return List.of();
    }
    calls.incrementAndGet();
    String content;
    try {
      content =
          model.complete(LlmFactExtractor.instruction(knownPredicates), text, maxOutputTokens);
    } catch (RuntimeException e) {
      callFailures.incrementAndGet();
      return List.of();
    }
    return LlmFactExtractor.parse(content, predicates);
  }

  @Override
  public void close() throws Exception {
    if (model instanceof AutoCloseable closeable) {
      closeable.close();
    }
  }
}
