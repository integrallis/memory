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

import java.util.List;
import java.util.Objects;

/**
 * Turns text into the atomic claims it asserts.
 *
 * <p>Storing a page of text as one memory makes a system unable to notice that one sentence in it
 * has since been contradicted: retrieval returns the whole page, stale sentence included, and the
 * model has no way to tell which half is current. Extracting facts is what makes contradiction a
 * decidable question — {@code (subject, predicate)} identifies a claim, so a later assertion about
 * the same pair can supersede an earlier one.
 *
 * <p>Whether extraction beats chunking is a measured question per corpus, not an article of faith:
 * it costs a model call per document and it can drop nuance that whole-text retrieval keeps. The
 * benchmark decides.
 */
public interface FactExtractor {

  /**
   * One atomic claim.
   *
   * @param subject what the claim is about, normalised enough that two statements about the same
   *     thing agree on it
   * @param predicate which property of the subject is being asserted
   * @param object the asserted value
   * @param text the claim as a readable sentence — what retrieval matches and a model reads
   * @param singleValued whether the predicate holds one value at a time. An employer does; a spoken
   *     language does not. This decides whether a later claim supersedes an earlier one, so getting
   *     it wrong retires a fact that was never contradicted — the knowledge belongs with whoever
   *     reads the predicate, which is the extractor
   */
  record Fact(String subject, String predicate, String object, String text, boolean singleValued) {

    /** A single-valued claim — a new value for the same subject and predicate supersedes it. */
    public static Fact single(String subject, String predicate, String object, String text) {
      return new Fact(subject, predicate, object, text, true);
    }

    /** A multi-valued claim — another value is an addition, not a contradiction. */
    public static Fact many(String subject, String predicate, String object, String text) {
      return new Fact(subject, predicate, object, text, false);
    }

    public Fact {
      Objects.requireNonNull(subject, "subject");
      // Canonicalised here rather than in each extractor, because the invariant belongs to the
      // type: a claim is identified by (subject, predicate) compared literally, so an extractor
      // that spells one relation three ways produces three claims that can never correct each
      // other. Measured 2026-09-05 — 25 chunks yielded 109 distinct predicates, "married",
      // "married-to" and "is-married-to" among them. The readable phrasing survives in `text`.
      predicate = PredicateCanon.canonical(predicate);
      Objects.requireNonNull(predicate, "predicate");
      Objects.requireNonNull(object, "object");
      Objects.requireNonNull(text, "text");
      if (subject.isBlank() || predicate.isBlank() || text.isBlank()) {
        throw new IllegalArgumentException("a fact needs a subject, a predicate and text");
      }
    }
  }

  /**
   * @param text the document to read
   * @return the claims it asserts, in the order they appear; empty when it asserts none
   */
  List<Fact> extract(String text);

  /** Extracts nothing — the default wherever fact extraction is off. */
  static FactExtractor none() {
    return text -> List.of();
  }
}
