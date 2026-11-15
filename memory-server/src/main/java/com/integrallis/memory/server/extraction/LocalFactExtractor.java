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
import java.util.Map;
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
  private final boolean failOnError;
  private final AtomicInteger calls = new AtomicInteger();
  private final AtomicInteger callFailures = new AtomicInteger();

  /**
   * @param maxOutputTokens the output cap per document; zero or less means the model's default
   */
  public LocalFactExtractor(ChatModel model, PredicateResolver predicates, int maxOutputTokens) {
    this(model, predicates, maxOutputTokens, false);
  }

  /**
   * @param failOnError {@code memory.facts.fail-on-error}, as the hosted extractor reads it (#238):
   *     a failed call throws instead of extracting nothing, so the caller does not store the whole
   *     text as though extraction had found no facts
   */
  public LocalFactExtractor(
      ChatModel model, PredicateResolver predicates, int maxOutputTokens, boolean failOnError) {
    this.model = Objects.requireNonNull(model, "model");
    this.predicates = Objects.requireNonNull(predicates, "predicates");
    this.maxOutputTokens = maxOutputTokens;
    this.failOnError = failOnError;
  }

  /** What answers: {@code modeljars:<coordinate>}. */
  public String model() {
    return model.id();
  }

  /** Where extraction runs: the model's {@link ChatModel#route()}. */
  public String route() {
    return model.route();
  }

  /**
   * {@code modeljars:<coordinate>}, which is what a construction record names this extractor by
   * (#55).
   */
  @Override
  public String modelId() {
    return model.id();
  }

  /**
   * The hosted extractor's instruction digest: the instruction is the same text, so a scope built
   * by either names the same prompt (#55).
   */
  @Override
  public Map<String, String> promptHashes() {
    return Map.of("extractor", LlmFactExtractor.INSTRUCTION_SHA256);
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
      if (failOnError) {
        throw new IllegalStateException("Fact extraction failed: " + e.getMessage(), e);
      }
      return List.of();
    }
    return LlmFactExtractor.parse(content, predicates);
  }

  @Override
  public List<List<Fact>> extractBatch(List<String> texts, List<String> knownPredicates) {
    String system = LlmFactExtractor.instruction(knownPredicates);
    var users = texts.stream().filter(t -> t != null && !t.isBlank()).toList();
    if (users.isEmpty()) {
      return List.of();
    }
    List<String> answers;
    try {
      answers = model.completeBatch(system, users, maxOutputTokens);
      calls.addAndGet(users.size());
    } catch (RuntimeException e) {
      callFailures.addAndGet(users.size());
      if (failOnError) {
        throw new IllegalStateException("Fact extraction batch failed: " + e.getMessage(), e);
      }
      return java.util.Collections.nCopies(users.size(), List.of());
    }
    var results = new java.util.ArrayList<List<Fact>>(answers.size());
    for (int i = 0; i < answers.size(); i++) {
      try {
        results.add(LlmFactExtractor.parse(answers.get(i), predicates));
      } catch (RuntimeException e) {
        callFailures.incrementAndGet();
        if (failOnError) {
          throw new IllegalStateException(
              "Fact extraction failed for text " + i + ": " + e.getMessage(), e);
        }
        results.add(List.of());
      }
    }
    return results;
  }

  @Override
  public void close() throws Exception {
    if (model instanceof AutoCloseable closeable) {
      closeable.close();
    }
  }
}
