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

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.ServiceLoader;
import java.util.Set;

/**
 * Which stored relations should be treated as naming the same thing, for the purpose of correction.
 *
 * <p><b>The problem this exists for, measured.</b> A claim can only correct one it shares a {@code
 * (subject, predicate)} key with. Extraction runs once per document with no memory of the last
 * call, so the same relation is named differently on different documents and the correction is
 * silently lost. Measured 2026-09-07 against the live server, six repetitions per pair: "Bengaluru
 * is located in the continent of Asia" and its later correction to Oceania extracted as {@code
 * location} six times and {@code located-in} three times, and supersession fired on <b>3 of 6</b>.
 * Pairs whose predicate came out stable — {@code birthplace}, {@code capital} — superseded 6 of 6.
 * In a full Conflict_Resolution run this costs roughly 55 of 800 answers, each one returning a
 * value the corpus had already corrected.
 *
 * <p><b>Why a lookup rather than a rewrite.</b> Read from source 2026-09-07, the field splits three
 * ways: Graphiti resolves every extracted edge against existing ones with an LLM call apiece
 * ({@code edge_operations.py:623}), which at our extraction density would add tens of thousands of
 * calls per benchmark run; Cognee maps names onto a supplied OWL ontology by fuzzy string match;
 * HippoRAG-v2 does not merge at all and instead adds cosine-KNN <em>synonymy edges</em> between
 * entity embeddings ({@code HippoRAG.py:1265}). This interface takes HippoRAG's shape — consult an
 * equivalence, never rewrite a record — and applies it to <b>relations</b> rather than entities,
 * which is our variation and not something that codebase does.
 *
 * <p>Nothing stored is altered. The predicate a record carries stays exactly as extracted, and an
 * equivalence is consulted only when admission looks for a claim to supersede. A wrong answer here
 * therefore costs a missed correction or an over-eager one; it can never corrupt a record, and it
 * can be changed without a migration.
 *
 * <p><b>Empty by default</b>, for the same reason {@link PredicateVocabulary} is: an equivalence
 * that merges {@code founded-by} with {@code founded-in} would corrupt multi-hop chains, and those
 * two are far closer in any embedding than {@code location} is to {@code located-in}. Whether a
 * threshold separates them is a measurement, and until it has been made the shipped default treats
 * every relation as its own class — which is exactly today's behaviour.
 *
 * @see PredicateVocabulary for the declared, supplied form of the same knowledge
 */
@FunctionalInterface
public interface PredicateEquivalence {

  /**
   * The relations that may stand in for {@code predicate} when looking for a claim to correct.
   *
   * <p>The returned set is a <em>widening</em> of the exact key: callers try the exact predicate
   * first and consult these only when it finds nothing. It should not contain {@code predicate}
   * itself, and returning an empty set means "no alternatives", which is the safe answer.
   *
   * @param predicate the canonical predicate of the incoming claim
   * @param known the relations this scope already holds, so an implementation can restrict itself
   *     to relations that actually exist rather than inventing candidates
   * @return relations to also try, most likely first; empty when there are none
   */
  Set<String> alternativesFor(String predicate, List<String> known);

  /**
   * The no-widening default, as a singleton so callers can test identity against it.
   *
   * <p>A constant rather than a fresh lambda per call because {@code MemoryStore.describeSeams}
   * answers "did anyone install one of these" by asking {@code equivalence == none()}. With a new
   * lambda each call that comparison is always false, so the store would have reported a seam
   * installed on every deployment including the ones that installed nothing — a detector with the
   * exact defect it exists to detect.
   */
  PredicateEquivalence NONE = (predicate, known) -> Set.of();

  /**
   * Every relation is its own class — no widening, exactly today's behaviour.
   *
   * <p>The default, and the arm every existing measurement was taken under.
   */
  static PredicateEquivalence none() {
    return NONE;
  }

  /**
   * Implementations on the classpath, combined; {@link #none()} when there are none.
   *
   * <p>Discovery rather than configuration so a deployment adds one by dropping a jar, matching how
   * {@link PredicateVocabulary} is supplied.
   */
  static PredicateEquivalence discover() {
    var found = new ArrayList<PredicateEquivalence>();
    ServiceLoader.load(PredicateEquivalence.class).forEach(found::add);
    return combined(found);
  }

  /** The union of several equivalences, in order; {@link #none()} when the list is empty. */
  static PredicateEquivalence combined(List<PredicateEquivalence> equivalences) {
    Objects.requireNonNull(equivalences, "equivalences");
    var copy = List.copyOf(equivalences);
    if (copy.isEmpty()) {
      return none();
    }
    if (copy.size() == 1) {
      return copy.getFirst();
    }
    return (predicate, known) -> {
      var union = new java.util.LinkedHashSet<String>();
      for (var equivalence : copy) {
        union.addAll(equivalence.alternativesFor(predicate, known));
      }
      union.remove(predicate);
      return union;
    };
  }

  /**
   * An equivalence read from a declared vocabulary: two relations are equivalent when the
   * vocabulary resolves both to the same canonical term.
   *
   * <p>This is the enterprise path and it needs no embeddings, no threshold and no measurement to
   * justify — a deployment that says {@code reports-to} and {@code manager} are one relation is
   * stating a fact about its own schema. It is also the i18n path: a vocabulary mapping {@code
   * responsable-de} and {@code vorgesetzter} onto {@code manager} makes them equivalent here with
   * no further work, because nothing in this interface is English.
   *
   * @param vocabulary the declared vocabulary; {@link PredicateVocabulary#none()} yields {@link
   *     #none()}
   */
  static PredicateEquivalence fromVocabulary(PredicateVocabulary vocabulary) {
    Objects.requireNonNull(vocabulary, "vocabulary");
    return (predicate, known) -> {
      var canonical = vocabulary.lookup(predicate).map(PredicateVocabulary.Term::canonical);
      if (canonical.isEmpty()) {
        return Set.of();
      }
      var alternatives = new java.util.LinkedHashSet<String>();
      for (var candidate : known) {
        if (candidate.equals(predicate)) {
          continue;
        }
        vocabulary
            .lookup(candidate)
            .map(PredicateVocabulary.Term::canonical)
            .filter(canonical.get()::equals)
            .ifPresent(match -> alternatives.add(candidate));
      }
      return alternatives;
    };
  }

  /**
   * An equivalence derived from object-domain agreement (#53): two predicates are equivalent if the
   * Jaccard overlap of their object sets is at or above {@code threshold}.
   *
   * <p>The object domain for each predicate is supplied by {@code domainOf}, which maps a predicate
   * to the set of objects it relates to in the current scope. A predicate not in the map is treated
   * as having an empty domain — it widens to nothing.
   *
   * <p>Typical thresholds to sweep: 0.5 (loose), 0.75 (moderate), 0.9 (strict). The right value is
   * found by labelling a must-merge / must-not-merge set and choosing the highest threshold that
   * retains all must-merges with zero false fusions on the must-not-merge set.
   *
   * @param domainOf maps each predicate to the objects it relates to; empty for predicates not in
   *     the map
   * @param threshold Jaccard similarity floor in [0, 1]; higher means stricter
   */
  static PredicateEquivalence fromDomainAgreement(
      java.util.function.Function<String, java.util.Set<String>> domainOf, double threshold) {
    Objects.requireNonNull(domainOf, "domainOf");
    if (!(threshold >= 0.0 && threshold <= 1.0)) {
      throw new IllegalArgumentException("threshold must be in [0, 1]: " + threshold);
    }
    return (predicate, known) -> {
      var objects = domainOf.apply(predicate);
      if (objects == null || objects.isEmpty()) {
        return Set.of();
      }
      var alternatives = new java.util.LinkedHashSet<String>();
      for (var candidate : known) {
        if (candidate.equals(predicate)) {
          continue;
        }
        var candidateObjects = domainOf.apply(candidate);
        if (candidateObjects == null || candidateObjects.isEmpty()) {
          continue;
        }
        var intersection = new java.util.HashSet<>(objects);
        intersection.retainAll(candidateObjects);
        var union = new java.util.HashSet<>(objects);
        union.addAll(candidateObjects);
        var jaccard = union.isEmpty() ? 0.0 : (double) intersection.size() / union.size();
        if (jaccard >= threshold) {
          alternatives.add(candidate);
        }
      }
      return alternatives;
    };
  }
}
