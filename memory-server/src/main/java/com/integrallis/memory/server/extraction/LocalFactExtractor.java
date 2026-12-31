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
  private final com.integrallis.memory.api.extraction.ExtractionSalience salience;
  private final AtomicInteger calls = new AtomicInteger();
  private final AtomicInteger callFailures = new AtomicInteger();

  /**
   * @param maxOutputTokens the output cap per document; zero or less means the model's default
   */
  public LocalFactExtractor(ChatModel model, PredicateResolver predicates, int maxOutputTokens) {
    this(
        model,
        predicates,
        maxOutputTokens,
        false,
        com.integrallis.memory.api.extraction.ExtractionSalience.ALL);
  }

  /**
   * @param failOnError {@code memory.facts.fail-on-error}, as the hosted extractor reads it (#238):
   *     a failed call throws instead of extracting nothing, so the caller does not store the whole
   *     text as though extraction had found no facts
   */
  public LocalFactExtractor(
      ChatModel model, PredicateResolver predicates, int maxOutputTokens, boolean failOnError) {
    this(
        model,
        predicates,
        maxOutputTokens,
        failOnError,
        com.integrallis.memory.api.extraction.ExtractionSalience.ALL);
  }

  public LocalFactExtractor(
      ChatModel model,
      PredicateResolver predicates,
      int maxOutputTokens,
      boolean failOnError,
      com.integrallis.memory.api.extraction.ExtractionSalience salience) {
    this.model = Objects.requireNonNull(model, "model");
    this.predicates = Objects.requireNonNull(predicates, "predicates");
    this.maxOutputTokens = maxOutputTokens;
    this.failOnError = failOnError;
    this.salience = Objects.requireNonNull(salience, "salience");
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
    return Map.of(
        "extractor",
        com.integrallis.memory.api.provenance.Construction.sha256(
            LlmFactExtractor.instruction(List.of(), salience) + "\u0000" + "{knownPredicates}"));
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
          model.complete(
              LlmFactExtractor.instruction(knownPredicates, salience), text, maxOutputTokens);
    } catch (RuntimeException e) {
      callFailures.incrementAndGet();
      if (e instanceof com.integrallis.memory.server.InferenceBudget.Unavailable unavailable)
        throw unavailable;
      if (failOnError) {
        throw new IllegalStateException("Fact extraction failed: " + e.getMessage(), e);
      }
      return List.of();
    }
    return LlmFactExtractor.parse(content, predicates);
  }

  /**
   * The claims a batch of documents assert, over one shared instruction (#32): the local model's
   * scheduler can fill the instruction once and fork per text. Used by memory-bench's
   * FactExtractionProbe batch mode; no server path calls it. Results preserve every input position:
   * null or blank texts produce empty slots without calling the model. A malformed answer batch
   * fails as a whole, because its answers cannot safely be assigned to source documents.
   */
  public List<List<Fact>> extractBatch(List<String> texts, List<String> knownPredicates) {
    Objects.requireNonNull(texts, "texts");
    String system = LlmFactExtractor.instruction(knownPredicates, salience);
    var users = new java.util.ArrayList<String>();
    var positions = new java.util.ArrayList<Integer>();
    var results =
        new java.util.ArrayList<List<Fact>>(java.util.Collections.nCopies(texts.size(), List.of()));
    for (int i = 0; i < texts.size(); i++) {
      var text = texts.get(i);
      if (text != null && !text.isBlank()) {
        users.add(text);
        positions.add(i);
      }
    }
    if (users.isEmpty()) return List.copyOf(results);
    calls.addAndGet(users.size());
    final List<String> answers;
    try {
      answers = List.copyOf(model.completeBatch(system, List.copyOf(users), maxOutputTokens));
      if (answers.size() != users.size()) {
        throw new IllegalStateException("model returned a different number of answers than inputs");
      }
    } catch (RuntimeException e) {
      callFailures.addAndGet(users.size());
      if (e instanceof com.integrallis.memory.server.InferenceBudget.Unavailable unavailable)
        throw unavailable;
      if (failOnError) {
        throw new IllegalStateException("Fact extraction batch failed: " + e.getMessage(), e);
      }
      return List.copyOf(results);
    }
    for (int i = 0; i < answers.size(); i++) {
      try {
        results.set(positions.get(i), LlmFactExtractor.parse(answers.get(i), predicates));
      } catch (RuntimeException e) {
        callFailures.incrementAndGet();
        if (failOnError) {
          throw new IllegalStateException(
              "Fact extraction failed for text " + positions.get(i) + ": " + e.getMessage(), e);
        }
      }
    }
    return List.copyOf(results);
  }

  @Override
  public void close() throws Exception {
    if (model instanceof AutoCloseable closeable) {
      closeable.close();
    }
  }
}
