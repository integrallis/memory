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
package com.integrallis.memory.store.embedded;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.ScoredId;
import com.integrallis.memory.api.store.CommitResult;
import com.integrallis.memory.api.store.TextIndex;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * An in-memory {@link TextIndex} scoring with Okapi BM25.
 *
 * <p>BM25 rather than raw term frequency because two of its properties matter for memory
 * specifically. <b>Saturation</b>: a memory that repeats a word eight times is not eight times more
 * relevant, and without saturation a rambling memory outranks a precise one. <b>Length
 * normalisation</b>: a short, exact memory should beat the same phrase buried in a long transcript,
 * which is the common shape here since memories vary from a sentence to a session summary.
 *
 * <p>Tokenisation is deliberately simple — lowercase, split on anything that is not a letter or
 * digit — with no stemming, stop-word list, or language detection. That is honest for a default: it
 * matches identifiers, codes, and names exactly, which is what a keyword index is for beside vector
 * search, and it behaves the same in every language rather than well in one.
 *
 * <p>Filters are evaluated against the indexed {@link MemoryRecord} using {@link
 * MemoryFilter#matches(MemoryRecord)} — the reference semantics — and applied before ranking, so a
 * filtered-out memory never consumes a result slot.
 */
public final class Bm25TextIndex implements TextIndex {

  /** Term-frequency saturation. The conventional value; higher saturates more slowly. */
  private static final double K1 = 1.2;

  /** Length-normalisation strength, in {@code [0, 1]}. The conventional value. */
  private static final double B = 0.75;

  private final Map<String, Entry> entries = new ConcurrentHashMap<>();
  private final AtomicLong generation = new AtomicLong();

  @Override
  public void index(MemoryRecord record) {
    Objects.requireNonNull(record, "record");
    entries.put(record.id(), new Entry(record, termFrequencies(record.content())));
  }

  @Override
  public boolean delete(String id) {
    return entries.remove(Objects.requireNonNull(id, "id")) != null;
  }

  @Override
  public boolean contains(String id) {
    return entries.containsKey(Objects.requireNonNull(id, "id"));
  }

  @Override
  public int size() {
    return entries.size();
  }

  @Override
  public List<ScoredId> search(String query, int k, MemoryFilter filter) {
    Objects.requireNonNull(query, "query");
    Objects.requireNonNull(filter, "filter");
    if (k <= 0) {
      throw new IllegalArgumentException("k must be positive: " + k);
    }

    var queryTerms = tokenise(query);
    if (queryTerms.isEmpty() || entries.isEmpty()) {
      return List.of();
    }

    // Statistics come from the whole index, not the filtered subset: how rare a term is, is a
    // property of the corpus, and letting a filter change it would make scores incomparable
    // between queries.
    var candidates = entries.values().stream().filter(e -> filter.matches(e.record())).toList();
    if (candidates.isEmpty()) {
      return List.of();
    }
    var corpusSize = entries.size();
    var averageLength = entries.values().stream().mapToInt(Entry::length).average().orElse(0.0);

    var hits = new ArrayList<ScoredId>(candidates.size());
    for (var candidate : candidates) {
      var score = 0.0;
      for (var term : queryTerms) {
        var frequency = candidate.frequencies().getOrDefault(term, 0);
        if (frequency == 0) {
          continue;
        }
        score +=
            inverseDocumentFrequency(term, corpusSize)
                * saturate(frequency, candidate, averageLength);
      }
      if (score > 0.0) {
        hits.add(new ScoredId(candidate.record().id(), (float) score));
      }
    }
    // Ties break on identifier so repeated searches cannot disagree.
    hits.sort(Comparator.comparingDouble(ScoredId::score).reversed().thenComparing(ScoredId::id));
    return List.copyOf(hits.subList(0, Math.min(k, hits.size())));
  }

  @Override
  public CommitResult commit() {
    return new CommitResult(generation.incrementAndGet());
  }

  @Override
  public void clear() {
    entries.clear();
  }

  @Override
  public void close() {
    entries.clear();
  }

  /**
   * How much a term's presence tells us, given how many memories contain it. A term in every memory
   * discriminates nothing and contributes nothing; a term in one memory contributes most.
   */
  private double inverseDocumentFrequency(String term, int corpusSize) {
    var containing = 0;
    for (var entry : entries.values()) {
      if (entry.frequencies().containsKey(term)) {
        containing++;
      }
    }
    return Math.log(1.0 + (corpusSize - containing + 0.5) / (containing + 0.5));
  }

  /** Term frequency with saturation and length normalisation — the BM25 kernel. */
  private static double saturate(int frequency, Entry entry, double averageLength) {
    var normalisedLength = averageLength == 0.0 ? 1.0 : entry.length() / averageLength;
    return (frequency * (K1 + 1.0)) / (frequency + K1 * (1.0 - B + B * normalisedLength));
  }

  private static Map<String, Integer> termFrequencies(String text) {
    var frequencies = new HashMap<String, Integer>();
    for (var term : tokenise(text)) {
      frequencies.merge(term, 1, Integer::sum);
    }
    return Map.copyOf(frequencies);
  }

  /**
   * Lowercase, split on anything that is not a letter or digit, discard empties. {@link
   * Character#toLowerCase(char)} is locale-independent, so an identifier matches the same way
   * whatever locale the JVM runs in.
   */
  private static List<String> tokenise(String text) {
    var terms = new ArrayList<String>();
    var current = new StringBuilder();
    for (var i = 0; i < text.length(); i++) {
      var c = text.charAt(i);
      if (Character.isLetterOrDigit(c)) {
        current.append(Character.toLowerCase(c));
      } else if (!current.isEmpty()) {
        terms.add(current.toString());
        current.setLength(0);
      }
    }
    if (!current.isEmpty()) {
      terms.add(current.toString());
    }
    return terms;
  }

  /** An indexed memory: the record (for filtering) and its term frequencies. */
  private record Entry(MemoryRecord record, Map<String, Integer> frequencies) {

    /** Length in tokens, counting repeats — what BM25 normalises against. */
    int length() {
      return frequencies.values().stream().mapToInt(Integer::intValue).sum();
    }
  }
}
