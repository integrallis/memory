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
package com.integrallis.memory.bench;

import com.integrallis.memory.api.query.RetrievalSettings;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The named groups of configurations a benchmark run can choose between.
 *
 * <p>Each group varies one thing and holds the rest still, because that is the only arrangement
 * from which a difference in the numbers can be attributed to a cause. Groups are selected by name
 * on the command line so that running a different comparison does not mean editing and rebuilding
 * the harness — a benchmark that has to be recompiled to answer a new question tends not to be
 * asked one.
 */
final class Ablations {

  /** A configuration under a name, so results can be reported against something readable. */
  record Case(String name, RetrievalSettings settings) {}

  private Ablations() {}

  /** Which retrievers run: each alone, then fused. Answers whether the hybrid earns its cost. */
  private static List<Case> retrievers() {
    var base = RetrievalSettings.defaults();
    return List.of(
        new Case("semantic-only", base.semanticOnly()),
        new Case("lexical-only", base.lexicalOnly()),
        new Case("hybrid", base.hybrid()));
  }

  /**
   * The recency lookahead's arms (#723): the two decision modes with recency on as shipped, and
   * each with recency off as the reference. The lookahead itself is set per run with {@code
   * -Dmemory.bench.recencyLookahead}, not per configuration, since a store reads it when built.
   */
  private static List<Case> lookahead() {
    // #723 measured these with recency on at 0.80, the default until #842; pinned so the group
    // keeps its meaning now that recency is off by default.
    var base = RetrievalSettings.defaults().withRecency(0.8);
    return List.of(
        new Case("hybrid", base.hybrid()),
        new Case("semantic-only", base.semanticOnly()),
        new Case("hybrid-recency-off", base.hybrid().withoutRecency()),
        new Case("semantic-only-recency-off", base.semanticOnly().withoutRecency()));
  }

  /**
   * The recency weight's arms (#842): on hybrid and semantic-only, {@code semanticWeight}
   * (relevance against recency in the blend) at 0, 0.2, 0.4, 0.6 and the default 0.8, and recency
   * off.
   */
  private static List<Case> recencyWeight() {
    var cases = new ArrayList<Case>();
    var base = RetrievalSettings.defaults();
    for (var route : List.of("hybrid", "semantic-only")) {
      var routed = "hybrid".equals(route) ? base.hybrid() : base.semanticOnly();
      for (var weight : List.of(0.0, 0.2, 0.4, 0.6, 0.8)) {
        cases.add(new Case(route + "-w" + weight, routed.withRecency(weight)));
      }
      cases.add(new Case(route + "-off", routed.withoutRecency()));
    }
    return List.copyOf(cases);
  }

  /** The similarity a memory must clear to be a semantic candidate. */
  private static List<Case> floor() {
    return sweep(
        "floor",
        List.of(-1.0f, 0.0f, 0.1f, 0.2f, 0.3f, 0.4f, 0.5f),
        (value) -> RetrievalSettings.defaults().withSimilarityFloor(value));
  }

  /** Rank-fusion smoothing: larger values flatten the difference between the top ranks. */
  private static List<Case> fusion() {
    return sweep(
        "rrfK",
        List.of(1, 10, 60, 200),
        (value) -> RetrievalSettings.defaults().withFusionSmoothing(value));
  }

  /** Recency off, then on across the range of weight it is given against relevance. */
  private static List<Case> recency() {
    var cases = new ArrayList<Case>();
    cases.add(new Case("recency-off", RetrievalSettings.defaults().withoutRecency()));
    for (var weight : List.of(0.5, 0.7, 0.8, 0.9, 1.0)) {
      cases.add(new Case("recency-w=" + weight, RetrievalSettings.defaults().withRecency(weight)));
    }
    return List.copyOf(cases);
  }

  /** Diversity off, then on across lambda. Costs relevance; the question is what it buys. */
  private static List<Case> diversity() {
    var cases = new ArrayList<Case>();
    cases.add(new Case("diversity-off", RetrievalSettings.defaults().withoutDiversity()));
    for (var lambda : List.of(0.3, 0.5, 0.7, 0.9)) {
      cases.add(
          new Case("diversity-λ=" + lambda, RetrievalSettings.defaults().withDiversity(lambda)));
    }
    return List.copyOf(cases);
  }

  /** How many candidates each retriever contributes per requested result. */
  private static List<Case> overFetch() {
    return sweep(
        "overFetch",
        List.of(1, 2, 4, 8),
        (value) -> RetrievalSettings.defaults().withOverFetch(value));
  }

  private static <T> List<Case> sweep(
      String label, List<T> values, java.util.function.Function<T, RetrievalSettings> build) {
    return values.stream().map(value -> new Case(label + "=" + value, build.apply(value))).toList();
  }

  /** Every group, by the name used to select it. */
  static Map<String, List<Case>> all() {
    var groups = new LinkedHashMap<String, List<Case>>();
    groups.put("retrievers", retrievers());
    groups.put("floor", floor());
    groups.put("fusion", fusion());
    groups.put("recency", recency());
    groups.put("diversity", diversity());
    groups.put("overfetch", overFetch());
    groups.put("lookahead", lookahead());
    groups.put("recency-weight", recencyWeight());
    return Collections.unmodifiableMap(groups);
  }

  /**
   * Resolves the requested group names, rejecting anything unrecognised.
   *
   * <p>A typo has to fail loudly: silently running the default set under a name the operator
   * believed meant something else would produce a result filed against the wrong question.
   */
  static Map<String, List<Case>> select(String[] names) {
    var available = all();
    if (names.length == 0) {
      return available;
    }
    var chosen = new LinkedHashMap<String, List<Case>>();
    for (var name : names) {
      var group = available.get(name);
      if (group == null) {
        throw new IllegalArgumentException(
            "unknown ablation '" + name + "'; available: " + String.join(", ", available.keySet()));
      }
      chosen.put(name, group);
    }
    return Collections.unmodifiableMap(chosen);
  }
}
