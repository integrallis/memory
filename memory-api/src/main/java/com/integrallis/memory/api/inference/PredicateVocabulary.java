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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.ServiceLoader;

/**
 * The relations a deployment recognises, and what it knows about them.
 *
 * <p>{@link PredicateCanon} handles morphology — {@code is-married-to} and {@code married-to} are
 * one key — and that is all morphology can do. Measured 2026-09-05, the larger half of the problem
 * is <em>synonymy</em>: {@code spouse} and {@code married} name one relation while sharing no
 * letters, as do {@code birthplace} and {@code born-in}. No amount of affix stripping reaches
 * those, and measurement rules out the obvious library answer — OpenNLP's Porter stemmer makes
 * three merges where the affix rules make thirty-six, reaches none of the synonymy families, and
 * mangles ({@code founded} to {@code found}, {@code employer} to {@code employ} but {@code
 * employed-by} to {@code emploi-by}).
 *
 * <p>What closes it is knowing which words name the same relation, and that is knowledge about a
 * domain rather than about English. So it is supplied rather than inferred.
 *
 * <p><b>Empty by default, deliberately.</b> There is an obvious vocabulary for the benchmark we
 * measure on — FactConsolidation derives from Wikidata, so its relations are Wikidata properties —
 * and shipping it would raise our conflict-resolution scores while saying nothing about a Slack
 * export or a codebase. A corpus that scores our own assumptions back to us is the failure this
 * project's working agreement names first. A deployment that genuinely has an ontology — an org
 * chart, a CRM schema, an issue taxonomy — supplies it here, and choosing Wikidata is then a user's
 * decision about their own data rather than ours about our benchmark.
 *
 * <p>Implementations are found by {@link ServiceLoader}, so a deployment adds one by dropping a jar
 * on the classpath, or supplies a file with {@link #fromTsv} and no Java at all.
 */
public interface PredicateVocabulary {

  /**
   * What the vocabulary knows about one relation.
   *
   * @param canonical the key every spelling of this relation reduces to
   * @param singleValued whether it holds one value at a time, when the vocabulary says. This
   *     belongs to the relation rather than to any claim about it — a marriage is single-valued
   *     because of what marriage is — and an extractor guessing it per-sentence gets it wrong in
   *     both directions. Empty means the vocabulary has no opinion and the extractor's guess
   *     stands.
   * @param inverse the relation naming the same fact from the other end, when there is one: {@code
   *     spouse} is its own inverse, {@code parent} inverts to {@code child}. A walk that crosses an
   *     edge backwards can then say what it crossed instead of inventing a label
   */
  record Term(String canonical, Optional<Boolean> singleValued, Optional<String> inverse) {

    public Term {
      Objects.requireNonNull(canonical, "canonical");
      Objects.requireNonNull(singleValued, "singleValued");
      Objects.requireNonNull(inverse, "inverse");
      if (canonical.isBlank()) {
        throw new IllegalArgumentException("a term needs a canonical form");
      }
    }

    /** A term that only renames. */
    public static Term of(String canonical) {
      return new Term(canonical, Optional.empty(), Optional.empty());
    }
  }

  /**
   * The term this predicate names, if this vocabulary defines it.
   *
   * @param predicate a predicate as written, in any spelling
   * @return the term, or empty when the vocabulary does not cover it — an unknown relation is left
   *     exactly as it was, never dropped, because a vocabulary is a partial map of a domain and
   *     discarding what it does not list would lose real claims
   */
  Optional<Term> lookup(String predicate);

  /** Knows nothing — the default, and what runs unless a deployment supplies otherwise. */
  static PredicateVocabulary none() {
    return predicate -> Optional.empty();
  }

  /**
   * The vocabularies on the classpath, combined; the first to define a predicate wins.
   *
   * <p>Order is the {@link ServiceLoader}'s, which is classpath order — deterministic for a given
   * deployment but not something to rely on for precedence. A deployment needing precedence should
   * supply one vocabulary that composes its own sources.
   */
  static PredicateVocabulary discover() {
    var found = new ArrayList<PredicateVocabulary>();
    ServiceLoader.load(PredicateVocabulary.class).forEach(found::add);
    return combined(List.copyOf(found));
  }

  /** Several vocabularies as one; the first to define a predicate wins. */
  static PredicateVocabulary combined(List<PredicateVocabulary> vocabularies) {
    var all = List.copyOf(vocabularies);
    if (all.isEmpty()) {
      return none();
    }
    if (all.size() == 1) {
      return all.getFirst();
    }
    return predicate -> {
      for (var vocabulary : all) {
        var term = vocabulary.lookup(predicate);
        if (term.isPresent()) {
          return term;
        }
      }
      return Optional.empty();
    };
  }

  /** A vocabulary from an explicit map of spelling to term. */
  static PredicateVocabulary of(Map<String, Term> terms) {
    var index = new LinkedHashMap<String, Term>();
    terms.forEach((alias, term) -> index.put(normalise(alias), term));
    return predicate -> Optional.ofNullable(index.get(normalise(predicate)));
  }

  /**
   * A vocabulary from a tab-separated file, so a deployment supplies one without writing Java.
   *
   * <p>Columns: {@code alias}, {@code canonical}, and optionally {@code one|many} and an inverse.
   * Blank lines and lines starting with {@code #} are ignored. A canonical form is also registered
   * as an alias of itself, so a file need not repeat every term twice.
   *
   * <pre>
   * # alias        canonical    cardinality  inverse
   * married        spouse       one          spouse
   * married-to     spouse       one          spouse
   * born-in        birthplace   one
   * speaks         language     many
   * </pre>
   *
   * @throws UncheckedIOException if the file cannot be read — a vocabulary that silently failed to
   *     load would look exactly like a vocabulary that decided nothing
   */
  static PredicateVocabulary fromTsv(Path file) {
    Objects.requireNonNull(file, "file");
    List<String> lines;
    try {
      lines = Files.readAllLines(file, StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read predicate vocabulary: " + file, e);
    }
    var terms = new LinkedHashMap<String, Term>();
    for (var line : lines) {
      var trimmed = line.strip();
      if (trimmed.isEmpty() || trimmed.startsWith("#")) {
        continue;
      }
      var columns = trimmed.split("\t+");
      if (columns.length < 2) {
        continue; // a malformed row costs its own term, never the file
      }
      var canonical = normalise(columns[1]);
      var singleValued =
          columns.length > 2 && !columns[2].isBlank()
              ? Optional.of(!"many".equalsIgnoreCase(columns[2].strip()))
              : Optional.<Boolean>empty();
      var inverse =
          columns.length > 3 && !columns[3].isBlank()
              ? Optional.of(normalise(columns[3]))
              : Optional.<String>empty();
      var term = new Term(canonical, singleValued, inverse);
      terms.put(normalise(columns[0]), term);
      terms.putIfAbsent(canonical, term);
    }
    return of(terms);
  }

  private static String normalise(String value) {
    return value == null ? "" : value.strip().toLowerCase(Locale.ROOT).replaceAll("\\s+", "-");
  }
}
