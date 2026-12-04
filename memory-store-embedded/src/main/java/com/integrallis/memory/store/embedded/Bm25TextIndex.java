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
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.ScoredId;
import com.integrallis.memory.api.store.CommitResult;
import com.integrallis.memory.api.store.TextIndex;
import com.integrallis.memory.api.text.Tokenizer;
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
 * <p>Tokenisation is delegated to a {@link Tokenizer}, defaulting to Unicode UAX #29 word
 * segmentation. Stemming, stop-words, or segmentation for a language the default handles poorly are
 * supplied by passing a different tokenizer rather than by changing the index.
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

  /** By segment and id (#500): ids are unique within a segment, not across segments. */
  private final Map<EntryKey, Entry> entries = new ConcurrentHashMap<>();

  private final AtomicLong generation = new AtomicLong();
  private final Tokenizer tokenizer;

  /** An index tokenising by the Unicode standard. */
  public Bm25TextIndex() {
    this(Tokenizer.standard());
  }

  /**
   * An index using a supplied tokenizer — for stemming, stop-words, or segmentation of a language
   * the standard tokenizer handles poorly.
   */
  public Bm25TextIndex(Tokenizer tokenizer) {
    this.tokenizer = Objects.requireNonNull(tokenizer, "tokenizer");
  }

  @Override
  public void index(MemoryRecord record) {
    Objects.requireNonNull(record, "record");
    entries.put(EntryKey.of(record), new Entry(record, termFrequencies(record.content())));
  }

  @Override
  public boolean delete(MemoryScope segment, String id) {
    return entries.remove(EntryKey.of(segment, id)) != null;
  }

  @Override
  public boolean contains(MemoryScope segment, String id) {
    return entries.containsKey(EntryKey.of(segment, id));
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

    var queryTerms = tokenizer.tokenize(query);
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

    // Inverse document frequency is a property of the corpus and the term — not of the document
    // being scored — so it is computed once per query term here rather than once per (candidate,
    // term) pair. It used to be called inside the loop below, and since each call scans the whole
    // index the search cost was candidates x terms x corpus: O(n^2 . t).
    //
    // That was harmless while a document became a few chunks and a segment held hundreds of
    // records. Fact extraction turns one chunk into roughly seventy claims, so a 298-chunk sample
    // is ~20,000 records in one segment — 1.2 billion map lookups for a three-term query, and a
    // benchmark arm that died on a 600-second search timeout on 2026-09-05.
    var idf = new HashMap<String, Double>();
    for (var term : queryTerms) {
      idf.computeIfAbsent(term, t -> inverseDocumentFrequency(t, corpusSize));
    }

    var hits = new ArrayList<ScoredId>(candidates.size());
    for (var candidate : candidates) {
      var score = 0.0;
      for (var term : queryTerms) {
        var frequency = candidate.frequencies().getOrDefault(term, 0);
        if (frequency == 0) {
          continue;
        }
        score += idf.get(term) * saturate(frequency, candidate, averageLength);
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

  private Map<String, Integer> termFrequencies(String text) {
    var frequencies = new HashMap<String, Integer>();
    for (var term : tokenizer.tokenize(text)) {
      frequencies.merge(term, 1, Integer::sum);
    }
    return Map.copyOf(frequencies);
  }

  /** An indexed memory: the record (for filtering) and its term frequencies. */
  private record Entry(MemoryRecord record, Map<String, Integer> frequencies) {

    /** Length in tokens, counting repeats — what BM25 normalises against. */
    int length() {
      return frequencies.values().stream().mapToInt(Integer::intValue).sum();
    }
  }
}
