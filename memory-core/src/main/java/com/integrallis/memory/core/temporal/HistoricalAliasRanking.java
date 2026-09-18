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
package com.integrallis.memory.core.temporal;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Pattern;

/** Exact-scan lexical/cosine reference retrieval; no ANN or latency claim. */
final class HistoricalAliasRanking {
  private static final Pattern TERM = Pattern.compile("[\\p{L}\\p{N}_]+");
  private static final double K1 = 1.2;
  private static final double B = 0.75;
  private static final int RRF = 60;

  private HistoricalAliasRanking() {}

  record Ranking(Map<String, Double> scores, Map<String, Object> channels) {}

  static List<String> ordered(Map<String, Double> scores, int limit) {
    return scores.keySet().stream()
        .sorted(
            Comparator.<String>comparingDouble(scores::get)
                .reversed()
                .thenComparing(TemporalFields::compareUnicode))
        .limit(limit)
        .toList();
  }

  static Ranking rank(
      List<Map<String, Object>> documents,
      String question,
      Map<String, double[]> vectors,
      int limit) {
    return rank(documents, question, vectors, limit, true);
  }

  /** Pure BM25 scores over historical anchors; no vector lookup or reciprocal-rank fusion. */
  static Ranking rankBm25(List<Map<String, Object>> documents, String question, int limit) {
    return rank(documents, question, Map.of(), limit, false);
  }

  private static Ranking rank(
      List<Map<String, Object>> documents,
      String question,
      Map<String, double[]> vectors,
      int limit,
      boolean includeDense) {
    if (documents.isEmpty()) {
      return new Ranking(Map.of(), TemporalFields.fields("bm25", List.of(), "dense", List.of()));
    }
    var counts = documents.stream().map(e -> terms((String) e.get("text"))).toList();
    var lengths =
        counts.stream()
            .mapToInt(c -> c.values().stream().mapToInt(Integer::intValue).sum())
            .toArray();
    double average = java.util.Arrays.stream(lengths).sum() / (double) lengths.length;
    var queryTerms = new TreeSet<String>(TemporalFields::compareUnicode);
    queryTerms.addAll(terms(question).keySet());
    var idf = new LinkedHashMap<String, Double>();
    for (String term : queryTerms) {
      long frequency = counts.stream().filter(c -> c.containsKey(term)).count();
      idf.put(term, Math.log(1 + (documents.size() - frequency + 0.5) / (frequency + 0.5)));
    }
    var queryVector = includeDense ? unit(vectors.get(question)) : new double[0];
    var lexical = new LinkedHashMap<String, Double>();
    var dense = new LinkedHashMap<String, Double>();
    for (int n = 0; n < documents.size(); n++) {
      var document = documents.get(n);
      var count = counts.get(n);
      double score = 0;
      for (String term : queryTerms) {
        int frequency = count.getOrDefault(term, 0);
        if (frequency > 0) {
          score +=
              idf.get(term)
                  * frequency
                  * (K1 + 1)
                  / (frequency + K1 * (1 - B + B * lengths[n] / average));
        }
      }
      String id = (String) document.get("id");
      if (score > 0) {
        lexical.put(id, score);
      }
      if (!includeDense) {
        continue;
      }
      var vector = unit(vectors.get((String) document.get("text")));
      if (vector.length != queryVector.length) {
        throw new IllegalArgumentException("Query and evidence vector dimensions disagree");
      }
      double cosine = 0;
      for (int d = 0; d < vector.length; d++) {
        cosine += vector[d] * queryVector[d];
      }
      dense.put(id, cosine);
    }
    var lexicalIds = ordered(lexical, limit);
    if (!includeDense) {
      var scores = new LinkedHashMap<String, Double>();
      lexicalIds.forEach(id -> scores.put(id, lexical.get(id)));
      return new Ranking(scores, TemporalFields.fields("bm25", lexicalIds, "dense", List.of()));
    }
    var denseIds = ordered(dense, limit);
    var fused = new LinkedHashMap<String, Double>();
    for (var channel : List.of(lexicalIds, denseIds)) {
      for (int rank = 0; rank < channel.size(); rank++) {
        fused.merge(channel.get(rank), 1.0 / (RRF + rank + 1), Double::sum);
      }
    }
    return new Ranking(fused, TemporalFields.fields("bm25", lexicalIds, "dense", denseIds));
  }

  private static Map<String, Integer> terms(String text) {
    var counts = new LinkedHashMap<String, Integer>();
    var matcher = TERM.matcher(UnicodeCaseFold.fold(text));
    while (matcher.find()) {
      counts.merge(matcher.group(), 1, Integer::sum);
    }
    return counts;
  }

  private static double[] unit(double[] vector) {
    if (vector == null || vector.length == 0) {
      throw new IllegalArgumentException("Missing embedding vector");
    }
    double sum = 0;
    for (double component : vector) {
      if (!Double.isFinite(component)) {
        throw new IllegalArgumentException("Embedding components must be finite");
      }
      sum += component * component;
    }
    double norm = Math.sqrt(sum);
    if (norm == 0 || !Double.isFinite(norm)) {
      throw new IllegalArgumentException("Embedding norm must be finite and nonzero");
    }
    var unit = new double[vector.length];
    for (int i = 0; i < vector.length; i++) {
      unit[i] = vector[i] / norm;
    }
    return unit;
  }
}
