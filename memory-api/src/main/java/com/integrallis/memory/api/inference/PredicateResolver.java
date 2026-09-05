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
package com.integrallis.memory.api.inference;

import java.util.Objects;
import java.util.Optional;

/**
 * Turns a predicate as written into the key claims are compared on.
 *
 * <p>Two stages, and the order matters. Morphology runs first so the vocabulary is spared listing
 * every inflection of every term: a file that maps {@code married} to {@code spouse} then also
 * covers {@code is-married-to}, because that reduces to {@code married} before the lookup. Then the
 * vocabulary resolves synonymy, which morphology provably cannot — {@code spouse} and {@code
 * married} share no letters.
 *
 * <p>A predicate no vocabulary defines keeps its canonical form rather than being dropped. A
 * vocabulary is a partial map of a domain, and discarding what it does not list would silently lose
 * claims about anything the deployment had not thought to enumerate.
 *
 * <p>Both stages are switchable, because a stage that cannot be turned off cannot be attributed.
 */
public final class PredicateResolver {

  private final boolean morphology;
  private final PredicateVocabulary vocabulary;

  private PredicateResolver(boolean morphology, PredicateVocabulary vocabulary) {
    this.morphology = morphology;
    this.vocabulary = Objects.requireNonNull(vocabulary, "vocabulary");
  }

  /** Morphology only — no vocabulary supplied, which is the default deployment. */
  public static PredicateResolver morphologyOnly() {
    return new PredicateResolver(true, PredicateVocabulary.none());
  }

  /** Neither stage: predicates pass through as written. The ablation baseline. */
  public static PredicateResolver passthrough() {
    return new PredicateResolver(false, PredicateVocabulary.none());
  }

  /** Morphology, then the given vocabulary. */
  public static PredicateResolver using(PredicateVocabulary vocabulary) {
    return new PredicateResolver(true, vocabulary);
  }

  /** Explicit control of both stages, for ablation. */
  public static PredicateResolver of(boolean morphology, PredicateVocabulary vocabulary) {
    return new PredicateResolver(morphology, vocabulary);
  }

  /** The key a claim with this predicate is identified by. */
  public String resolve(String predicate) {
    var value = morphology ? PredicateCanon.canonical(predicate) : passthroughForm(predicate);
    return vocabulary.lookup(value).map(PredicateVocabulary.Term::canonical).orElse(value);
  }

  /**
   * Whether this relation holds one value at a time, when the vocabulary says so.
   *
   * <p>Cardinality is a property of the relation, not of any claim about it — a marriage is
   * single-valued because of what marriage is. An extractor deciding it per sentence gets it wrong
   * in both directions, and getting it wrong retires a fact that was never contradicted. When a
   * vocabulary declares it, that declaration is better evidence than a guess.
   *
   * @return empty when nothing is declared, leaving the caller's own judgement in force
   */
  public Optional<Boolean> singleValued(String predicate) {
    var value = morphology ? PredicateCanon.canonical(predicate) : passthroughForm(predicate);
    return vocabulary.lookup(value).flatMap(PredicateVocabulary.Term::singleValued);
  }

  /** The relation naming the same fact from the other end, when the vocabulary declares one. */
  public Optional<String> inverse(String predicate) {
    var value = morphology ? PredicateCanon.canonical(predicate) : passthroughForm(predicate);
    return vocabulary.lookup(value).flatMap(PredicateVocabulary.Term::inverse);
  }

  /** A one-line rendering of the configuration, for recording beside a measurement. */
  public String describe() {
    return "predicates=" + (morphology ? "canon" : "raw") + "+vocabulary";
  }

  // Even with morphology off, case and spacing must not make two keys — that is not a technique
  // being ablated, it is the difference between a key and a typo.
  private static String passthroughForm(String predicate) {
    return predicate == null
        ? ""
        : predicate.strip().toLowerCase(java.util.Locale.ROOT).replaceAll("\\s+", "-");
  }
}
