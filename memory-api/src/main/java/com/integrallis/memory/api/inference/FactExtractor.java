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
import java.util.Map;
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

    public Fact {
      Objects.requireNonNull(subject, "subject");
      // NOT canonicalised here. Enforcing it in the constructor made the stage unswitchable, and
      // a stage that cannot be turned off cannot be attributed: the measurement would read "claim
      // keying doesn't matter" when the truth is "it never varied". Extractors apply
      // PredicateCanon under a recorded flag instead.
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

  /**
   * The claims a document asserts, given the relations this memory already uses.
   *
   * <p>Extraction is called once per document with no memory of the last call, so the same relation
   * gets named differently on different documents and the two claims stop sharing a key.
   * <b>Measured 2026-09-07</b>: "Bengaluru is located in the continent of Asia" and its later
   * correction to Oceania extracted as {@code location} six times out of six and as {@code
   * located-in} three times out of six, and supersession fired on only 3 of 6 repetitions because a
   * claim can only correct one it shares a key with. Where the predicate was stable — {@code
   * birthplace}, {@code capital} — supersession fired 6 times out of 6.
   *
   * <p>So the vocabulary has to converge as data accumulates rather than being re-invented per
   * document. The known relations are a *preference*, not a closed set: a genuinely new relation
   * must still be nameable, or the first document would fix the schema forever.
   *
   * @param text the document to read
   * @param knownPredicates relations already used in this memory, most useful first; may be empty
   * @return the claims it asserts, in the order they appear; empty when it asserts none
   */
  default List<Fact> extract(String text, List<String> knownPredicates) {
    return extract(text);
  }

  /**
   * The claims a batch of documents assert, given the relations this memory already uses.
   *
   * <p>The default implementation is sequential per-text calls; a shared-prefix local model may
   * override to pre-fill the system instruction once and fork per-text for lower latency (#32).
   *
   * @param texts the documents to read, in order
   * @param knownPredicates relations already used in this memory; may be empty
   * @return one list of facts per text, in the same order
   */
  default List<List<Fact>> extractBatch(List<String> texts, List<String> knownPredicates) {
    return texts.stream().map(t -> extract(t, knownPredicates)).toList();
  }

  /**
   * Which model this extractor runs, for a scope's construction record (#55): a dated snapshot id
   * for a hosted model, {@code modeljars:<coordinate>} for an in-process one.
   *
   * <p>The default is {@code unidentified} rather than the class name: a lambda's class name
   * changes from one process to the next, and a construction that changed on every restart would
   * report a configuration change that never happened. Two unidentified extractors therefore look
   * alike, which is what {@code unidentified} says.
   */
  default String modelId() {
    return "unidentified";
  }

  /**
   * SHA-256 of each instruction this extractor sends, keyed by a stage name; empty when it sends
   * none or cannot say (#55). A prompt edit changes what a scope holds as surely as a model change.
   */
  default Map<String, String> promptHashes() {
    return Map.of();
  }

  /** Extracts nothing — the default wherever fact extraction is off. */
  static FactExtractor none() {
    return NONE;
  }

  /** The one extractor that extracts nothing, named {@code none} in a construction record. */
  FactExtractor NONE =
      new FactExtractor() {
        @Override
        public List<Fact> extract(String text) {
          return List.of();
        }

        @Override
        public String modelId() {
          return "none";
        }
      };
}
