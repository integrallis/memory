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
package com.integrallis.memory.bench.dataset;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * A derived turn haystack: one JSON line per conversation with dated {@code turns} and {@code
 * queries} carrying gold turn ids and an {@code askedAt}. Every question is searched against every
 * turn of its own conversation, and the turns its gold names are the relevant ones.
 *
 * <p>Two published datasets are read this way:
 *
 * <ul>
 *   <li><b>LoCoMo-10</b> ({@link #locomo}), from the haystack {@code
 *       memory-bench/harness/derivative_keys.py prepare} writes from {@code locomo10.json} (the
 *       C3/C5 record, {@code benchmark-results/2026-11-08-c3-c5-derivative-keys}): a turn is {@code
 *       Speaker said, "text"} (plus {@code and shared <caption>}), dated by its session's date-time
 *       plus its index in seconds; gold is the question's resolvable evidence ids; category 5 and
 *       questions with no resolvable evidence are left out; every question is asked one day after
 *       the last session. The file's published derivatives are not read. Source: LoCoMo (CC BY-NC
 *       4.0), Maharana et al., ACL 2024; snap-research/locomo.
 *   <li><b>BEAM 100K</b> ({@link #beam}), from the haystack {@code
 *       memory-bench/harness/beam_turns.py} writes from {@code Mohammadta/BEAM} @ {@code 3205395e}:
 *       a turn is one message, {@code role: content}, dated by its session's time anchor plus its
 *       index in seconds; gold is every message id in {@code source_chat_ids}; abstention questions
 *       are left out; every question is asked one day after the last anchor. Source: BEAM (CC BY-SA
 *       4.0), Tavakoli et al., <i>Beyond a Million Tokens</i>, 2025.
 * </ul>
 *
 * <p>Both span weeks to months, so turns differ in age and recency has something to act on.
 */
public final class TurnHaystackEvalSet implements EvalSet {

  private final String name;
  private final String provenance;
  private final List<Query> queries;

  private TurnHaystackEvalSet(String name, String provenance, List<Query> queries) {
    this.name = name;
    this.provenance = provenance;
    this.queries = queries;
  }

  /** LoCoMo-10's C3/C5 turn haystack, the first {@code limit} questions. */
  public static TurnHaystackEvalSet locomo(Path file, int limit) {
    return load(
        file,
        "locomo",
        "locomo-turns",
        "LoCoMo-10 (CC BY-NC 4.0), Maharana et al. ACL 2024, snap-research/locomo, as raw turns"
            + " via memory-bench/harness/derivative_keys.py (the C3/C5 haystack)",
        limit);
  }

  /** BEAM 100K's turn haystack (#842), the first {@code limit} questions. */
  public static TurnHaystackEvalSet beam(Path file, int limit) {
    return load(
        file,
        "beam",
        "beam-turns",
        "BEAM 100K (CC BY-SA 4.0), Tavakoli et al. 2025, Mohammadta/BEAM @ 3205395e, as raw"
            + " messages via memory-bench/harness/beam_turns.py",
        limit);
  }

  /**
   * Reads the first {@code limit} questions in file order (conversation by conversation, each
   * conversation's questions in order).
   */
  static TurnHaystackEvalSet load(
      Path file, String dataset, String label, String provenance, int limit) {
    var mapper = new ObjectMapper();
    var queries = new ArrayList<Query>();
    try (var lines = Files.newBufferedReader(file)) {
      String line;
      while ((line = lines.readLine()) != null && queries.size() < limit) {
        if (line.isBlank()) {
          continue;
        }
        var haystack = mapper.readTree(line);
        if (!dataset.equals(haystack.path("dataset").asText())) {
          throw new IllegalStateException(
              "expected "
                  + dataset
                  + " haystacks in "
                  + file
                  + ", found "
                  + haystack.path("dataset"));
        }
        var documents = new LinkedHashMap<String, String>();
        var times = new LinkedHashMap<String, Instant>();
        for (var turn : haystack.path("turns")) {
          var id = turn.path("id").asText();
          documents.put(id, turn.path("text").asText());
          times.put(id, Instant.parse(turn.path("time").asText()));
        }
        for (var question : haystack.path("queries")) {
          if (queries.size() >= limit) {
            break;
          }
          queries.add(query(question, documents, times));
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read " + dataset + " haystacks at " + file, e);
    }
    if (queries.isEmpty()) {
      throw new IllegalStateException("no questions in " + file);
    }
    return new TurnHaystackEvalSet(
        label + "[" + queries.size() + "]", provenance, List.copyOf(queries));
  }

  private static Query query(
      JsonNode question,
      LinkedHashMap<String, String> documents,
      LinkedHashMap<String, Instant> times) {
    var relevant = new LinkedHashSet<String>();
    question.path("gold").forEach(id -> relevant.add(id.asText()));
    if (relevant.isEmpty()) {
      throw new IllegalStateException(
          "question " + question.path("id").asText() + " carries no gold turn");
    }
    return new Query(
        question.path("id").asText(),
        question.path("text").asText(),
        documents,
        relevant,
        times,
        Instant.parse(question.path("askedAt").asText()));
  }

  @Override
  public String name() {
    return name;
  }

  @Override
  public String provenance() {
    return provenance;
  }

  @Override
  public List<Query> queries() {
    return queries;
  }
}
