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
package com.integrallis.memory.server.profile;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.review.ReviewItem;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #38: no silent switches. Every profile field, flipped alone from the permissive baseline and
 * applied through the path the server boots through ({@link ProfileApplier}), changes a named
 * observable — a decision, a validity, a recall result, a review item, an HTTP status. A field
 * missing from this table fails the build, so a new field cannot ship without an observable.
 */
class ProfileAblationTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Principal PLANNER = Principal.agent("planner", "acme", "jordan");
  private static final Principal CODER = Principal.agent("coder", "acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          return new float[] {1, 0, 0, 0};
        }

        @Override
        public int dimension() {
          return 4;
        }
      };

  @TempDir Path root;

  private static MemoryProfile baseline() {
    return new MemoryProfile(
        "baseline", true, "ALL", "ALL", "", false, false, false, "", "none", "", false, false);
  }

  private static MemoryProfile with(MemoryProfile base, String component, Object value)
      throws Exception {
    var components = MemoryProfile.class.getRecordComponents();
    var args = new Object[components.length];
    var types = new Class<?>[components.length];
    for (var i = 0; i < components.length; i++) {
      types[i] = components[i].getType();
      args[i] =
          components[i].getName().equals(component)
              ? value
              : components[i].getAccessor().invoke(base);
    }
    return MemoryProfile.class.getDeclaredConstructor(types).newInstance(args);
  }

  private static <T> T run(MemoryProfile profile, Function<Memory, T> scenario) {
    try (var memory = BuiltWithProfile.build(EMBEDDER, profile)) {
      return scenario.apply(memory);
    }
  }

  private static MemoryRecord record(
      MemoryScope scope, String id, String text, Map<String, String> extra, Instant at) {
    var meta = new HashMap<String, String>(extra);
    meta.putIfAbsent("authority", "AGENT");
    return MemoryRecord.create(id, scope, "semantic", text, meta, at);
  }

  private static final Map<String, String> CLAIM =
      Map.of("subject", "jordan", "predicate", "employer");

  /** Two contradicting claims from the agent: what happened to the first. */
  private static String contradiction(Memory m) {
    m.remember(SELF, record(JORDAN, "old", "Jordan works at Acme.", CLAIM, T0));
    var decision = m.remember(SELF, record(JORDAN, "new", "Jordan works at Globex.", CLAIM, T1));
    return decision.getClass().getSimpleName()
        + " old-open="
        + m.get(SELF, JORDAN, "old").orElseThrow().validity().isOpenValidity();
  }

  /** One plain write by the agent: the decision, or the refusal's type. */
  private static String plainWrite(Memory m) {
    try {
      return m.remember(SELF, record(JORDAN, "w", "A note.", Map.of(), T0))
          .getClass()
          .getSimpleName();
    } catch (RuntimeException e) {
      return e.getClass().getSimpleName();
    }
  }

  /** The coder recalling what the planner wrote. */
  private static String coderSeesPlanner(Memory m) {
    m.remember(PLANNER, record(JORDAN.withAgent("planner"), "p", "Ship on Friday.", Map.of(), T0));
    return m
        .secured()
        .recall(
            CODER,
            JORDAN,
            new float[] {1, 0, 0, 0},
            10,
            com.integrallis.memory.api.query.MemoryFilter.any(),
            T1)
        .stream()
        .map(MemoryRecord::id)
        .sorted()
        .collect(Collectors.joining(","));
  }

  @Test
  void everyProfileFieldChangesANamedObservable() throws Exception {
    Files.writeString(root.resolve("Retry.java"), "LIMIT = 3\n");
    var base = baseline();
    var privateBase = with(base, "agentPrivate", true);

    // field -> (baseline profile, flipped profile, observable)
    record Case(MemoryProfile off, MemoryProfile on, Function<Memory, String> observable) {}
    var cases = new LinkedHashMap<String, Case>();
    cases.put(
        "supersede",
        new Case(base, with(base, "supersede", false), ProfileAblationTest::contradiction));
    cases.put(
        "mayAdmit",
        new Case(base, with(base, "mayAdmit", "HUMAN"), ProfileAblationTest::plainWrite));
    cases.put(
        "maySupersede",
        new Case(base, with(base, "maySupersede", "HUMAN"), ProfileAblationTest::contradiction));
    cases.put(
        "scopes",
        new Case(
            base,
            with(base, "scopes", "acme/jordan=HUMAN/HUMAN"),
            ProfileAblationTest::plainWrite));
    cases.put(
        "requireAgent",
        new Case(base, with(base, "requireAgent", true), ProfileAblationTest::plainWrite));
    cases.put(
        "requireSession",
        new Case(base, with(base, "requireSession", true), ProfileAblationTest::plainWrite));
    cases.put("agentPrivate", new Case(base, privateBase, ProfileAblationTest::coderSeesPlanner));
    cases.put(
        "grants",
        new Case(
            privateBase,
            with(privateBase, "grants", "coder>planner:1"),
            ProfileAblationTest::coderSeesPlanner));
    cases.put(
        "validator",
        new Case(
            with(base, "fileRoot", root.toString()),
            with(with(base, "fileRoot", root.toString()), "validator", "file-citation"),
            m -> {
              m.remember(
                  SELF,
                  record(
                      JORDAN,
                      "c",
                      "The limit is three.",
                      Map.of(
                          "citation.path",
                          "Retry.java",
                          "citation.lines",
                          "1-1",
                          "citation.text",
                          "LIMIT = 3"),
                      T0));
              return String.valueOf(
                  m.recall(SELF, JORDAN, "limit", 5).getFirst().metadata().get("validation"));
            }));
    cases.put("fileRoot", cases.get("validator"));
    cases.put(
        "eventsEnabled",
        new Case(
            base,
            with(base, "eventsEnabled", true),
            m ->
                String.valueOf(
                    new com.integrallis.memory.server.api.EventController(
                            m,
                            ProfileAblationTest.current,
                            com.integrallis.memory.api.inference.PredicateResolver.morphologyOnly())
                        .apply(
                            Map.of(
                                "userId",
                                "jordan",
                                "namespace",
                                "acme",
                                "source",
                                "ci",
                                "subject",
                                "x",
                                "predicate",
                                "y",
                                "reason",
                                "corrected",
                                "authority",
                                "PIPELINE"))
                        .getStatusCode()
                        .value())));
    cases.put(
        "reviewQueue",
        new Case(
            base,
            with(base, "reviewQueue", true),
            m -> {
              m.remember(
                  SELF,
                  record(
                      JORDAN,
                      "old",
                      "Jordan works at Acme.",
                      Map.of(
                          "subject", "jordan", "predicate", "employer", "trust", "authoritative"),
                      T0));
              m.remember(
                  SELF,
                  record(
                      JORDAN,
                      "new",
                      "Jordan works at Globex.",
                      Map.of("subject", "jordan", "predicate", "employer", "trust", "untrusted"),
                      T1));
              return String.valueOf(m.reviewItems(SELF, JORDAN, ReviewItem.Status.OPEN).size());
            }));

    // #39: supersession scoped to a type the claims are not; they are then stored side by side.
    cases.put(
        "supersedeTypes",
        new Case(
            base, with(base, "supersedeTypes", "episodic"), ProfileAblationTest::contradiction));
    // #36: the optional sections. Retrieval: keywords alone find the one note with the word, where
    // hybrid also finds the other (every text embeds alike here). Dreaming: the cadence and the
    // stages the built job runs. Surfaces: what the server's gate answers on each surface.
    cases.put(
        "retrieval",
        new Case(
            base,
            with(
                base,
                "retrieval",
                java.util.Optional.of(
                    new MemoryProfile.Retrieval("lexical", 0, true, "0.80", false, "rrf"))),
            m -> {
              m.remember(SELF, record(JORDAN, "a", "Apples are red.", Map.of(), T0));
              m.remember(SELF, record(JORDAN, "b", "The sky is blue.", Map.of(), T0));
              return String.valueOf(m.recall(SELF, JORDAN, "apples", 10).size());
            }));
    cases.put(
        "dreaming",
        new Case(
            base,
            with(
                base,
                "dreaming",
                java.util.Optional.of(
                    new MemoryProfile.Dreaming(
                        3, 0, false, "", java.util.List.of("duplicate-merge")))),
            m -> m.dreaming().triggers().describe() + " " + m.dreaming().dreamStages()));
    cases.put(
        "surfaces",
        new Case(
            base,
            with(base, "surfaces", java.util.Optional.of(new MemoryProfile.Surfaces(false, false))),
            m -> {
              try {
                return BuiltWithProfile.surfaceStatuses(ProfileAblationTest.current);
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            }));
    cases.put(
        "decay",
        new Case(
            base,
            with(base, "decay", "episodic=ttl:PT1H"),
            m -> {
              m.remember(
                  SELF,
                  MemoryRecord.create(
                      "episode",
                      JORDAN,
                      "episodic",
                      "Lunch with Kim.",
                      Map.of("authority", "AGENT"),
                      T0));
              m.maintain(SELF, JORDAN);
              return "open="
                  + m.get(SELF, JORDAN, "episode").orElseThrow().validity().isOpenValidity();
            }));

    var fields =
        Arrays.stream(MemoryProfile.class.getRecordComponents())
            .map(c -> c.getName())
            .filter(n -> !n.equals("name"))
            .toList();
    assertThat(cases.keySet())
        .as("every profile field has an observable")
        .containsExactlyInAnyOrderElementsOf(fields);

    for (var entry : cases.entrySet()) {
      var c = entry.getValue();
      current = c.off();
      var off = run(c.off(), c.observable());
      current = c.on();
      var on = run(c.on(), c.observable());
      assertThat(on)
          .as(entry.getKey() + " changes its observable (off=" + off + ")")
          .isNotEqualTo(off);
    }
  }

  /** The profile the events scenario's controller is built with; set per run. */
  private static MemoryProfile current;
}
