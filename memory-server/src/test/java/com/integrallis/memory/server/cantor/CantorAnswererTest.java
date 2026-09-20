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
package com.integrallis.memory.server.cantor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.ResourceDescriptor;
import com.integrallis.memory.api.temporal.StructuredGuardContract;
import com.integrallis.memory.facade.GuardedJournal;
import com.integrallis.memory.facade.GuardedMemorySession;
import com.integrallis.memory.server.guarded.GuardedServerSettings;
import com.integrallis.memory.server.structured.StructuredServerSettings;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import org.junit.jupiter.api.Test;

class CantorAnswererTest {
  private static final Principal OWNER = Principal.agent("owner", "tenant", "subject");

  @Test
  void followsCurrentValuesWithFreshBm25RetrievalAtEveryHopAndNoEmbedding() {
    try (var fixture = new Fixture("one")) {
      fixture.ingest(
          event("old", "alice-employer", "Acme", 0, 0),
          superseding("new", "alice-employer", "Birch", 2, 2, "old"),
          event("city", "birch-city", "Cedar", 0, 0));
      var calls = new ArrayList<Map<String, Object>>();
      var relations = List.of("works for", "city");
      CantorModel model =
          (stage, request) -> {
            calls.add(request);
            return stage.equals("plan")
                ? decomposition("Ali", relations)
                : stage.equals("select") ? selection(request, relations) : selectAll(request);
          };
      var result = fixture.answer(model, request());
      assertThat(result.get("status")).isEqualTo("answer");
      assertThat(result.get("answer")).isEqualTo("Cedar");
      assertThat(result.get("values")).isEqualTo(List.of("Cedar"));
      assertThat(calls).hasSize(5);
      var trace = objects(result.get("trace"));
      assertThat(trace).hasSize(2);
      assertThat(trace.getFirst().get("entity")).isEqualTo("Alice");
      assertThat(trace.get(1).get("entity")).isEqualTo("Birch");
      assertThat(trace.getFirst().get("evidenceIds")).isEqualTo(List.of("new"));
      for (var hop : trace) {
        var query = object(hop.get("query"));
        assertThat(query.get("validAt")).isEqualTo(10L);
        assertThat(query.get("knownAt")).isEqualTo(10L);
        assertThat(query.get("mode")).isEqualTo("alias_bm25");
        assertThat((String) query.get("question"))
            .contains((String) hop.get("entity"), (String) hop.get("subquestion"));
        var packet = object(hop.get("packet"));
        assertThat(packet.get("support_semantics")).isEqualTo("projected_current");
        assertThat(object(packet.get("diagnostics")).get("dense_documents_scored")).isEqualTo(0L);
      }
    }
  }

  @Test
  void returnsStoredValuesRatherThanModelWrittenAnswer() {
    try (var fixture = new Fixture("one")) {
      fixture.ingest(event("fact", "alice-employer", "Birch", 0, 0));
      var result =
          fixture.answer(
              model(
                  List.of("employer"),
                  (stage, request) ->
                      Map.of(
                          "status",
                          "answer",
                          "evidenceIds",
                          List.of("fact"),
                          "answer",
                          "Invented")),
              request());
      assertThat(result.get("answer")).isEqualTo("Birch");
    }
  }

  @Test
  void rawDocumentAndProposalExtrasNeverReachMatcherOrReaderTrace() {
    try (var fixture = new Fixture("one")) {
      var fact = event("fact", "alice-employer", "Birch", 0, 0);
      fact.put(
          "source_document",
          Map.of("source_text", "OLD PRIVATE ALTERNATIVE", "proposals", List.of("OLD PROPOSAL")));
      fact.put(
          "grounding",
          Map.of(
              "source_sha256",
              "f".repeat(64),
              "untrusted_extra",
              "AUDIT ONLY",
              "source_span",
              Map.of("start", 1, "end", 6, "text", "Birch", "other", "OLD SPAN")));
      fixture.ingest(fact);
      var result =
          fixture.answer(
              model(
                  List.of("employer"),
                  (stage, req) -> {
                    assertThat(req.toString())
                        .doesNotContain("OLD PRIVATE", "OLD PROPOSAL", "AUDIT ONLY", "OLD SPAN");
                    return selectAll(req);
                  }),
              request());
      assertThat(result.get("answer")).isEqualTo("Birch");
      assertThat(result.toString())
          .doesNotContain("OLD PRIVATE", "OLD PROPOSAL", "AUDIT ONLY", "OLD SPAN");
      assertThat(fixture.session.snapshot(OWNER).toString())
          .contains("OLD PRIVATE", "OLD PROPOSAL");
    }
  }

  @Test
  void missingHopNeverPromotesAnIntermediateToFinalAnswer() {
    try (var fixture = new Fixture("one")) {
      fixture.ingest(event("fact", "alice-employer", "Birch", 0, 0));
      var result =
          fixture.answer(
              model(List.of("employer", "city"), (stage, req) -> selectAll(req)), request());
      assertStopped(result, "insufficient");
      assertThat(objects(result.get("trace"))).hasSize(2);
    }
  }

  @Test
  void conflictingAndPendingEvidenceStopBeforeSemanticSelection() {
    for (boolean pending : List.of(false, true)) {
      try (var fixture = new Fixture("one")) {
        var second = event("second", "alice-employer", "Acme", 0, 0);
        if (pending) second.remove("temporal_basis");
        fixture.ingest(event("first", "alice-employer", "Birch", 0, 0), second);
        var calls = new ArrayList<String>();
        var result =
            fixture.answer(
                (stage, req) -> {
                  calls.add(stage);
                  if (stage.equals("match"))
                    throw new AssertionError("Conflicted packet reached matcher");
                  return stage.equals("plan")
                      ? decomposition("Alice", List.of("employer"))
                      : Map.of("relation", "employer");
                },
                request());
        assertStopped(result, "review");
        assertThat(calls).containsExactly("plan", "select");
      }
    }
  }

  @Test
  void requiresCompleteFinalCollectionAndRefusesMultipleIntermediateValues() {
    try (var fixture = new Fixture("many")) {
      fixture.ingest(
          event("a", "alice-employer", "Acme", 0, 0), event("b", "alice-employer", "Birch", 0, 0));
      var complete =
          fixture.answer(model(List.of("employer"), (stage, req) -> selectAll(req)), request());
      assertThat(complete.get("answer")).isEqualTo(List.of("Acme", "Birch"));
      assertStopped(
          fixture.answer(
              model(
                  List.of("employer"),
                  (stage, req) -> Map.of("status", "answer", "evidenceIds", List.of("a"))),
              request()),
          "review");
      assertStopped(
          fixture.answer(
              model(List.of("employer", "city"), (stage, req) -> selectAll(req)), request()),
          "review");
      var tooSmall = request();
      tooSmall.put("k", 1);
      assertStopped(
          fixture.answer(model(List.of("employer"), (stage, req) -> selectAll(req)), tooSmall),
          "review");
    }
  }

  @Test
  void rejectsFabricatedDuplicateAndUncertainSelections() {
    List<Map<String, Object>> matches =
        List.of(
            Map.of("status", "answer", "evidenceIds", List.of("made-up")),
            Map.of("status", "answer", "evidenceIds", List.of("fact", "fact")),
            Map.of("status", "answer", "evidenceIds", List.of()),
            Map.of("status", "maybe", "evidenceIds", List.of("fact")),
            Map.of("status", "review", "evidenceIds", List.of("fact")));
    try (var fixture = new Fixture("one")) {
      fixture.ingest(event("fact", "alice-employer", "Birch", 0, 0));
      for (var match : matches) {
        assertStopped(
            fixture.answer(model(List.of("employer"), (stage, req) -> match), request()), "review");
      }
      assertStopped(
          fixture.answer(
              model(
                  List.of("employer"),
                  (stage, req) -> Map.of("status", "insufficient", "evidenceIds", List.of())),
              request()),
          "insufficient");
    }
  }

  @Test
  void unknownInverseAndOverlongPlansFailClosed() {
    record Case(Map<String, Object> plan, Object relation) {}
    List<Case> cases =
        List.of(
            new Case(decomposition("Alice", List.of("employer")), "employs"),
            new Case(decomposition("Alice", List.of("employer")), "unknown"),
            new Case(decomposition("missing", List.of("employer")), "employer"),
            new Case(Map.of("entity", "Alice", "hops", List.of()), "employer"),
            new Case(decomposition("Alice", List.of("a", "b", "c", "d", "e")), "employer"),
            new Case(Map.of("entity", "Alice", "hops", "employer"), "employer"),
            new Case(
                Map.of(
                    "entity",
                    "Alice",
                    "hops",
                    List.of(hop("first", "employer"), hop("second without placeholder", "city"))),
                "employer"),
            new Case(decomposition("Alice", List.of("employer")), null));
    try (var fixture = new Fixture("one")) {
      fixture.ingest(event("fact", "alice-employer", "Birch", 0, 0));
      for (var item : cases) {
        var calls = new ArrayList<String>();
        var result =
            fixture.answer(
                (stage, req) -> {
                  calls.add(stage);
                  if (stage.equals("plan")) return item.plan();
                  if (stage.equals("select")) {
                    var choice = new LinkedHashMap<String, Object>();
                    choice.put("relation", item.relation());
                    return choice;
                  }
                  return selectAll(req);
                },
                request());
        // Nothing invalid is ever used: an inverse, unknown or null label either stops or falls
        // back to the entity's single declared path, which here never completes the question.
        assertThat(result.get("complete")).isEqualTo(false);
        assertThat(result.get("answer")).isNull();
        assertThat(result.get("status")).isIn("review", "insufficient");
        boolean invalidPlan =
            !(item.plan().get("hops") instanceof List<?> hops)
                || hops.isEmpty()
                || hops.size() > 4
                || item.plan().get("entity").equals("missing")
                || hops.toString().contains("second without placeholder");
        // An invalid plan reaches no hop; only the bounded recall pass may follow it.
        if (invalidPlan) assertThat(calls).containsAnyOf("plan").doesNotContain("select", "match");
      }
    }
  }

  @Test
  void detourFollowsADeclaredRelationAndKeepsTheSubquestionPending() {
    try (var fixture = new Fixture("one")) {
      fixture.ingest(
          event("fact", "alice-employer", "Birch", 0, 0),
          event("city", "birch-city", "Cedar", 0, 0));
      var selections = new ArrayList<Map<String, Object>>();
      CantorModel model =
          (stage, request) -> {
            if (stage.equals("plan"))
              return Map.of(
                  "entity", "Alice", "hops", List.of(hop("Which city is Alice in?", "city")));
            if (stage.equals("select")) {
              selections.add(request);
              return request.get("entity").equals("Alice")
                  ? Map.of("relation", "employer", "answers", false)
                  : Map.of("relation", "city", "answers", true);
            }
            return selectAll(request);
          };
      var result = fixture.answer(model, request());
      assertThat(result.get("answer")).isEqualTo("Cedar");
      assertThat(selections).hasSize(2);
      assertThat(selections.get(1).get("subquestion")).isEqualTo("Which city is Alice in?");
      var trace = objects(result.get("trace"));
      assertThat(trace).hasSize(2);
      assertThat(trace.getFirst().get("detour")).isEqualTo(true);
      CantorModel endless =
          (stage, request) ->
              stage.equals("plan")
                  ? Map.of(
                      "entity", "Alice", "hops", List.of(hop("Which city is Alice in?", "city")))
                  : stage.equals("select")
                      ? Map.of(
                          "relation",
                          request.get("entity").equals("Alice") ? "employer" : "city",
                          "answers",
                          false)
                      : selectAll(request);
      // Both detours are spent; Cedar records nothing further, so it answers the pending property.
      var bounded = fixture.answer(endless, request());
      assertThat(bounded.get("answer")).isEqualTo("Cedar");
      assertThat(objects(bounded.get("trace"))).hasSize(2);
    }
  }

  @Test
  void aWiderBeamEnumeratesBranchesFromTheStoreWithoutAskingTheModel() {
    // Candidate generation must add no model call: a hop's value is fixed by its key, because a
    // non-final hop admits exactly one current value, so a branch resolves from the store alone.
    // Counting the stages the model is asked for is what proves that rather than asserting it.
    try (var fixture = new Fixture("one")) {
      fixture.ingest(
          event("fact", "alice-employer", "Birch", 0, 0),
          event("city", "birch-city", "Cedar", 0, 0));
      var stages = new ArrayList<String>();
      var chain = model(List.of("employer", "city"), (stage, request) -> selectAll(request));
      CantorModel counted =
          (stage, request) -> {
            stages.add(stage);
            return chain.complete(stage, request);
          };

      var narrow = fixture.answerWithBeam(counted, request(), 1);
      int callsAtWidthOne = stages.size();
      assertThat(narrow.get("answer")).isEqualTo("Cedar");
      assertThat(narrow).doesNotContainKey("candidates");

      stages.clear();
      var wide = fixture.answerWithBeam(counted, request(), 4);
      assertThat(wide.get("answer")).isEqualTo("Cedar");
      assertThat(stages).hasSize(callsAtWidthOne);

      // The walk chains a resolved value into the next hop, so both depths are reached.
      var candidates = objects(wide.get("candidates"));
      assertThat(candidates.stream().map(c -> c.get("value")).toList())
          .containsExactlyInAnyOrder("Birch", "Cedar");
      assertThat(candidates.stream().map(c -> c.get("depth")).toList())
          .containsExactlyInAnyOrder(1L, 2L);
    }
  }

  @Test
  void beamWidthIsReportedAndRefusesAWidthBelowOne() {
    try (var fixture = new Fixture("one")) {
      CantorModel idle = (stage, request) -> Map.of();
      assertThat(new CantorAnswerer(fixture.catalog, idle).beamWidth()).isOne();
      assertThat(new CantorAnswerer(fixture.catalog, idle, false, 2, 3).beamWidth()).isEqualTo(3);
      org.assertj.core.api.Assertions.assertThatThrownBy(
              () -> new CantorAnswerer(fixture.catalog, idle, false, 2, 0))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void detourBudgetIsObservableAndZeroRefusesInsteadOfWandering() {
    // An ablation whose switch silently does nothing measures "this stage does not matter" when the
    // truth is "this stage never ran". The same fixture is answered at both budgets, so the switch
    // is shown to change the outcome rather than merely being accepted.
    try (var fixture = new Fixture("one")) {
      fixture.ingest(
          event("fact", "alice-employer", "Birch", 0, 0),
          event("city", "birch-city", "Cedar", 0, 0));
      CantorModel model =
          (stage, request) -> {
            if (stage.equals("plan"))
              return Map.of(
                  "entity", "Alice", "hops", List.of(hop("Which city is Alice in?", "city")));
            if (stage.equals("select"))
              return request.get("entity").equals("Alice")
                  ? Map.of("relation", "employer", "answers", false)
                  : Map.of("relation", "city", "answers", true);
            return selectAll(request);
          };
      var wandering = fixture.answerWithDetours(model, request(), 2);
      assertThat(wandering.get("answer")).isEqualTo("Cedar");
      assertThat(objects(wandering.get("trace")).getFirst().get("detour")).isEqualTo(true);

      var refused = fixture.answerWithDetours(model, request(), 0);
      assertThat(refused.get("status")).isEqualTo("review");
      assertThat(refused.get("reason")).isEqualTo("undeclared_hop");
      var trace = objects(refused.get("trace"));
      assertThat(trace).hasSize(1);
      assertThat(trace.getFirst()).doesNotContainKey("detour");
    }
  }

  @Test
  void detourBudgetIsReportedAndRefusesANegativeBound() {
    try (var fixture = new Fixture("one")) {
      CantorModel idle = (stage, request) -> Map.of();
      assertThat(new CantorAnswerer(fixture.catalog, idle).maxDetours())
          .isEqualTo(CantorAnswerer.MAX_DETOURS);
      assertThat(new CantorAnswerer(fixture.catalog, idle, false, 0).maxDetours()).isZero();
      org.assertj.core.api.Assertions.assertThatThrownBy(
              () -> new CantorAnswerer(fixture.catalog, idle, false, -1))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void detourIntoALeafValueAnswersTheFinalPendingPropertyAndSinglePathsAreFollowed() {
    try (var fixture = new Fixture("one")) {
      fixture.ingest(event("fact", "alice-employer", "Zed", 0, 0));
      var selections = new ArrayList<Map<String, Object>>();
      CantorModel model =
          (stage, request) -> {
            if (stage.equals("plan")) {
              assertThat(object(request.get("catalog")).get("candidateEntities"))
                  .isEqualTo(List.of("Alice"));
              return Map.of(
                  "entity", "Alice", "hops", List.of(hop("Where does Alice work?", "workplace")));
            }
            if (stage.equals("select")) {
              selections.add(request);
              return Map.of("relation", "employer", "answers", false);
            }
            return selectAll(request);
          };
      var result = fixture.answer(model, request());
      assertThat(result.get("answer")).isEqualTo("Zed");
      assertThat(objects(result.get("trace")).getLast().get("leafAnswer")).isEqualTo(true);
      CantorModel refusing =
          (stage, request) ->
              stage.equals("plan")
                  ? Map.of(
                      "entity",
                      "Alice",
                      "hops",
                      List.of(hop("Where does Alice work?", "workplace")))
                  : stage.equals("select")
                      ? new LinkedHashMap<String, Object>()
                      : selectAll(request);
      var forced = fixture.answer(refusing, request());
      assertThat(forced.get("answer")).isEqualTo("Zed");
      assertThat(objects(forced.get("trace")).getFirst().get("singlePath")).isEqualTo(true);
    }
  }

  @Test
  void overDecomposedPlanEndsAtTheLastSupportedValueAndOneHopBudgetsNeverDetour() {
    try (var fixture = new Fixture("one")) {
      fixture.ingest(event("fact", "alice-employer", "Zed", 0, 0));
      CantorModel overPlanned =
          (stage, request) ->
              stage.equals("plan")
                  ? decomposition("Alice", List.of("employer", "city"))
                  : stage.equals("select")
                      ? Map.of("relation", "employer", "answers", true)
                      : selectAll(request);
      var result = fixture.answer(overPlanned, request());
      assertThat(result.get("answer")).isEqualTo("Zed");
      var last = objects(result.get("trace")).getLast();
      assertThat(last.get("leafAnswer")).isEqualTo(true);
      assertThat(last.get("unconsumedHops")).isEqualTo(1L);
      var selects = new ArrayList<Map<String, Object>>();
      CantorModel detouring =
          (stage, request) -> {
            if (stage.equals("plan")) return decomposition("Alice", List.of("workplace"));
            if (stage.equals("select")) {
              selects.add(request);
              return Map.of("relation", "employer", "answers", false);
            }
            return selectAll(request);
          };
      var single = new LinkedHashMap<>(request());
      single.put("maxHops", 1);
      var answered = fixture.answer(detouring, single);
      assertThat(answered.get("answer")).isEqualTo("Zed");
      assertThat(selects.getFirst().get("detourAllowed")).isEqualTo(false);
    }
  }

  @Test
  void recallFallbackAnswersFromStoredEvidenceWhenTheStrictChainStops() {
    try (var fixture = new Fixture("one")) {
      fixture.ingest(
          event("fact", "alice-employer", "Birch", 0, 0),
          event("city", "birch-city", "Cedar", 0, 0));
      var stages = new ArrayList<String>();
      CantorModel model =
          (stage, request) -> {
            stages.add(stage);
            if (stage.equals("plan"))
              return Map.of(
                  "entity", "Alice", "hops", List.of(hop("Which city is Alice in?", "city")));
            if (stage.equals("select")) return Map.of("relation", (Object) null);
            if (stage.equals("recall")) {
              var evidence = objects(request.get("evidence"));
              assertThat(evidence).isNotEmpty();
              var city =
                  evidence.stream()
                      .filter(e -> "Cedar".equals(e.get("value")))
                      .findFirst()
                      .orElseThrow();
              return Map.of("status", "answer", "evidenceIds", List.of(city.get("id")));
            }
            return selectAll(request);
          };
      var result = fixture.answer(model, request());
      assertThat(result.get("status")).isEqualTo("answer");
      assertThat(result.get("answer")).isEqualTo("Cedar");
      assertThat(result.get("assurance")).isEqualTo("recalled");
      assertThat(stages).contains("recall");
      CantorModel refusing =
          (stage, request) ->
              stage.equals("plan")
                  ? Map.of(
                      "entity", "Alice", "hops", List.of(hop("Which city is Alice in?", "city")))
                  : stage.equals("select")
                      ? Map.of("relation", (Object) null)
                      : Map.of("status", "insufficient", "evidenceIds", List.of());
      var stopped = fixture.answer(refusing, request());
      assertStopped(stopped, "review");
      assertThat(stopped.get("assurance")).isNull();
    }
  }

  @Test
  void relationSelectionIsRestrictedToTheCurrentEntityAndItsDeclaredRelations() {
    try (var fixture = new Fixture("one")) {
      fixture.ingest(
          event("fact", "alice-employer", "Birch", 0, 0),
          event("city", "birch-city", "Cedar", 0, 0));
      var selections = new ArrayList<Map<String, Object>>();
      CantorModel model =
          (stage, request) -> {
            if (stage.equals("plan")) return decomposition("Alice", List.of("employer", "city"));
            if (stage.equals("select")) {
              selections.add(request);
              return Map.of(
                  "relation", ((Number) request.get("hop")).intValue() == 1 ? "employer" : "city");
            }
            return selectAll(request);
          };
      var result = fixture.answer(model, request());
      assertThat(result.get("answer")).isEqualTo("Cedar");
      assertThat(selections).hasSize(2);
      assertThat(selections.get(0).get("entity")).isEqualTo("Alice");
      assertThat(selections.get(1).get("entity")).isEqualTo("Birch");
      assertThat(selections.get(1).get("subquestion").toString())
          .contains("Birch")
          .doesNotContain("{answer}");
      assertThat(objects(selections.get(1).get("declaredRelations")).getFirst().get("relation"))
          .isEqualTo("city");
    }
  }

  @Test
  void aCompletedChainIsOfferedItsNeighbourhoodAndKeepsItsAnswerWhenNothingBetterIsStored() {
    try (var fixture = new Fixture("one")) {
      fixture.ingest(
          event("employer", "alice-employer", "Birch", 0, 0),
          event("city", "birch-city", "Cedar", 0, 0));
      var stages = new ArrayList<String>();
      var relations = List.of("works for", "city");
      CantorModel model =
          (stage, request) -> {
            stages.add(stage);
            if (stage.equals("plan")) return decomposition("Ali", relations);
            if (stage.equals("select")) return selection(request, relations);
            if (stage.equals("confirm")) {
              // The chain is right, so the pass keeps it by citing the same stored evidence.
              assertThat(request.get("chainAnswer")).isEqualTo(List.of("Cedar"));
              assertThat(objects(request.get("evidence"))).isNotEmpty();
              return Map.of("status", "answer", "evidenceIds", request.get("chainEvidenceIds"));
            }
            return selectAll(request);
          };
      var result = fixture.answerConfirming(model, request());
      assertThat(result.get("answer")).isEqualTo("Cedar");
      assertThat(result.get("assurance")).isNull();
      assertThat(stages).contains("confirm");
      assertThat(objects(result.get("trace"))).hasSize(2);
    }
  }

  @Test
  void theNeighbourhoodCorrectsAChainThatCommittedToAWrongIntermediateValue() {
    try (var fixture = new Fixture("one")) {
      fixture.ingest(
          event("employer", "alice-employer", "Birch", 0, 0),
          event("city", "birch-city", "Cedar", 0, 0));
      var relations = List.of("works for", "city");
      CantorModel model =
          (stage, request) -> {
            if (stage.equals("plan")) return decomposition("Ali", relations);
            if (stage.equals("select")) return selection(request, relations);
            if (stage.equals("confirm")) {
              // A stored item the chain did not cite answers the question instead.
              var other =
                  objects(request.get("evidence")).stream()
                      .filter(item -> "Birch".equals(item.get("value")))
                      .findFirst()
                      .orElseThrow();
              return Map.of("status", "answer", "evidenceIds", List.of(other.get("id")));
            }
            return selectAll(request);
          };
      var result = fixture.answerConfirming(model, request());
      assertThat(result.get("answer")).isEqualTo("Birch");
      assertThat(result.get("assurance")).isEqualTo("confirmed");
      assertThat(result.get("evidenceIds")).isEqualTo(List.of("employer"));
      var last = objects(result.get("trace")).getLast();
      assertThat(last.get("assurance")).isEqualTo("confirmed");
      assertThat(last.get("chainAnswer")).isEqualTo(List.of("Cedar"));
    }
  }

  @Test
  void confirmationIsOffByDefaultAndNeverInventsOrRunsOnASingleHop() {
    try (var fixture = new Fixture("one")) {
      fixture.ingest(
          event("employer", "alice-employer", "Birch", 0, 0),
          event("city", "birch-city", "Cedar", 0, 0));
      var relations = List.of("works for", "city");
      // Off by default: the stage is never reached, so the chain's answer stands.
      var stages = new ArrayList<String>();
      CantorModel plain =
          (stage, request) -> {
            stages.add(stage);
            if (stage.equals("plan")) return decomposition("Ali", relations);
            if (stage.equals("select")) return selection(request, relations);
            if (stage.equals("confirm")) throw new AssertionError("confirmation is not enabled");
            return selectAll(request);
          };
      assertThat(fixture.answer(plain, request()).get("answer")).isEqualTo("Cedar");
      assertThat(stages).doesNotContain("confirm");

      // A cited id that is not stored evidence is refused and the chain's answer stands.
      CantorModel invented =
          (stage, request) -> {
            if (stage.equals("plan")) return decomposition("Ali", relations);
            if (stage.equals("select")) return selection(request, relations);
            if (stage.equals("confirm"))
              return Map.of("status", "answer", "evidenceIds", List.of("not-stored"));
            return selectAll(request);
          };
      var result = fixture.answerConfirming(invented, request());
      assertThat(result.get("answer")).isEqualTo("Cedar");
      assertThat(result.get("assurance")).isNull();

      // A single-hop question never pays for the pass.
      var single = new ArrayList<String>();
      CantorModel oneHop =
          (stage, request) -> {
            single.add(stage);
            if (stage.equals("plan")) return decomposition("Ali", List.of("works for"));
            if (stage.equals("select")) return selection(request, List.of("works for"));
            if (stage.equals("confirm")) throw new AssertionError("single hop must not confirm");
            return selectAll(request);
          };
      assertThat(fixture.answerConfirming(oneHop, request()).get("answer")).isEqualTo("Birch");
      assertThat(single).doesNotContain("confirm");
    }
  }

  @Test
  void requestBoundsAndAuthorizationAreCheckedBeforeAnyModelCall() {
    try (var fixture = new Fixture("one")) {
      var answerer =
          new CantorAnswerer(
              fixture.catalog,
              (stage, req) -> {
                throw new AssertionError("Model was invoked");
              });
      assertThatThrownBy(
              () ->
                  answerer.answer(
                      fixture.session, Principal.agent("owner", "other", "subject"), request()))
          .isInstanceOf(SecurityException.class);
      for (var change :
          List.of(
              Map.<String, Object>of("maxHops", 9),
              Map.<String, Object>of("k", 0),
              Map.<String, Object>of("knownAt", 1.5),
              Map.<String, Object>of("candidateLimit", 1),
              Map.<String, Object>of("question", ""))) {
        var request = request();
        request.putAll(change);
        assertThatThrownBy(() -> answerer.answer(fixture.session, OWNER, request))
            .isInstanceOf(IllegalArgumentException.class);
      }
    }
  }

  @Test
  void coordinatesExcludeFutureKnowledgeAndFutureValidity() {
    try (var fixture = new Fixture("one")) {
      fixture.ingest(
          event("old", "alice-employer", "Acme", 0, 0),
          superseding("new", "alice-employer", "Birch", 20, 20, "old"));
      var answerer = model(List.of("employer"), (stage, req) -> selectAll(req));
      assertThat(fixture.answer(answerer, request()).get("answer")).isEqualTo("Acme");
      var knownLater = request();
      knownLater.put("knownAt", 30L);
      assertThat(fixture.answer(answerer, knownLater).get("answer")).isEqualTo("Acme");
      knownLater.put("validAt", 30L);
      assertThat(fixture.answer(answerer, knownLater).get("answer")).isEqualTo("Birch");
    }
  }

  @Test
  void laterMatchFailureDoesNotExposePriorAnswerAndSnapshotChangesStopTheChain() {
    try (var fixture = new Fixture("one")) {
      fixture.ingest(
          event("fact", "alice-employer", "Birch", 0, 0),
          event("city", "birch-city", "Cedar", 0, 0));
      var result =
          fixture.answer(
              model(
                  List.of("employer", "city"),
                  (stage, req) -> {
                    if (((Number) req.get("hop")).intValue() == 2)
                      return Map.of("status", "review");
                    return selectAll(req);
                  }),
              request());
      assertStopped(result, "review");
      var changing =
          fixture.answer(
              (stage, req) -> {
                if (stage.equals("plan")) {
                  fixture.ingest(event("concurrent", "alice-employer", "Acme", 0, 0));
                  return decomposition("Alice", List.of("employer"));
                }
                if (stage.equals("select")) return Map.of("relation", "employer");
                throw new AssertionError("Mixed snapshot reached matcher");
              },
              request());
      assertStopped(changing, "review");
      assertThat(changing.get("reason")).isEqualTo("snapshot_changed");
    }
  }

  @Test
  void resourceAndEnvironmentCannotBeChangedByThePlan() {
    try (var fixture = new Fixture("one")) {
      fixture.ingest(event("fact", "alice-employer", "Birch", 0, 0));
      var wrong = request();
      wrong.put("environment", "test");
      assertStopped(
          fixture.answer(model(List.of("employer"), (stage, req) -> selectAll(req)), wrong),
          "review");
    }
  }

  private static void assertStopped(Map<String, Object> result, String status) {
    assertThat(result.get("status")).isEqualTo(status);
    assertThat(result.get("complete")).isEqualTo(false);
    assertThat(result.get("answer")).isNull();
    assertThat(result.get("values")).isEqualTo(List.of());
  }

  private static Map<String, Object> hop(String subquestion, String property) {
    return Map.of("subquestion", subquestion, "property", property);
  }

  private static Map<String, Object> decomposition(String entity, List<String> relations) {
    var hops = new ArrayList<Map<String, Object>>();
    for (int index = 0; index < relations.size(); index++) {
      hops.add(
          hop(
              index == 0
                  ? "What is the " + relations.get(0) + " of " + entity + "?"
                  : "What is the " + relations.get(index) + " of {answer}?",
              relations.get(index)));
    }
    return Map.of("entity", entity, "hops", hops);
  }

  private static Map<String, Object> selection(Map<String, Object> req, List<String> relations) {
    return Map.of("relation", relations.get(((Number) req.get("hop")).intValue() - 1));
  }

  private static CantorModel model(
      List<String> relations, BiFunction<String, Map<String, Object>, Map<String, Object>> match) {
    return (stage, req) ->
        stage.equals("plan")
            ? decomposition("Alice", relations)
            : stage.equals("select") ? selection(req, relations) : match.apply(stage, req);
  }

  private static Map<String, Object> selectAll(Map<String, Object> request) {
    // A recall request carries broad evidence rather than one hop packet; these fixtures decline it
    // so the strict-path expectations stay unchanged.
    if (request.containsKey("evidence"))
      return Map.of("status", "insufficient", "evidenceIds", List.of());
    var support = objects(object(request.get("packet")).get("current_support"));
    return Map.of(
        "status", "answer", "evidenceIds", support.stream().map(e -> e.get("id")).toList());
  }

  private static Map<String, Object> request() {
    return new LinkedHashMap<>(
        Map.of(
            "question",
            "Which city is Alice's employer in?",
            "validAt",
            10L,
            "knownAt",
            10L,
            "resourceId",
            "work",
            "environment",
            "prod",
            "k",
            10,
            "candidateLimit",
            20,
            "maxHops",
            4));
  }

  private static Map<String, Object> event(
      String id, String key, String value, long recorded, long valid) {
    var event = new LinkedHashMap<String, Object>();
    event.putAll(
        Map.of(
            "id",
            id,
            "key",
            key,
            "value",
            value,
            "text",
            key + " " + value,
            "source",
            "owner",
            "recorded_at",
            recorded,
            "valid_from",
            valid,
            "metadata_status",
            "verified",
            "supersedes",
            List.of()));
    event.put("valid_to", null);
    event.put(
        "temporal_basis",
        Map.of(
            "valid_from",
            Map.of("kind", "writer_attested"),
            "valid_to",
            Map.of("kind", "open_end")));
    return event;
  }

  private static Map<String, Object> superseding(
      String id, String key, String value, long recorded, long valid, String old) {
    var event = event(id, key, value, recorded, valid);
    event.put("supersedes", List.of(old));
    return event;
  }

  private static Map<String, Object> object(Object input) {
    if (!(input instanceof Map<?, ?> map)) throw new AssertionError("Expected map");
    var result = new LinkedHashMap<String, Object>();
    map.forEach((key, value) -> result.put((String) key, value));
    return result;
  }

  private static List<Map<String, Object>> objects(Object input) {
    if (!(input instanceof List<?> values)) throw new AssertionError("Expected list");
    return values.stream().map(CantorAnswererTest::object).toList();
  }

  private static final class Fixture implements AutoCloseable {
    private final InMemoryDocumentStore store = new InMemoryDocumentStore();
    private final CantorCatalog catalog;
    private final GuardedMemorySession session;

    Fixture(String cardinality) {
      var descriptors =
          Map.of(
              "alice-employer",
              new ResourceDescriptor("Alice", "work", "prod", "employer"),
              "birch-city",
              new ResourceDescriptor("Birch", "work", "prod", "city"),
              "acme-city",
              new ResourceDescriptor("Acme", "work", "prod", "city"));
      var policies = new LinkedHashMap<String, Object>();
      descriptors
          .keySet()
          .forEach(
              key ->
                  policies.put(
                      key,
                      Map.of(
                          "writers",
                          List.of("owner"),
                          "resolvers",
                          List.of("owner"),
                          "cardinality",
                          key.equals("alice-employer") ? cardinality : "one")));
      var contract =
          new StructuredGuardContract(
              "cantor-guard-contract-v1",
              "catalog-1",
              LocalDate.of(2026, 1, 1),
              Set.of("owner"),
              descriptors);
      var settings =
          new GuardedServerSettings(
              "/tmp/cantor-answerer-test",
              policies,
              contract,
              List.of(
                  new StructuredServerSettings.Account(
                      "a".repeat(64), "owner", "tenant", Set.of("subject"))));
      catalog =
          new CantorCatalog(
              settings,
              Map.of("Ali", "Alice"),
              Map.of("works for", "employer"),
              Map.of("employs", "employer"));
      session =
          new GuardedMemorySession(
              MemoryScope.of("tenant", "subject"),
              new GuardedJournal(store, policies, contract),
              text -> {
                throw new AssertionError("BM25 answering must never embed");
              });
    }

    @SafeVarargs
    final void ingest(Map<String, Object>... events) {
      session.ingestEvents(OWNER, List.of(events));
    }

    Map<String, Object> answer(CantorModel model, Map<String, Object> request) {
      return new CantorAnswerer(catalog, model).answer(session, OWNER, request);
    }

    Map<String, Object> answerConfirming(CantorModel model, Map<String, Object> request) {
      return new CantorAnswerer(catalog, model, true).answer(session, OWNER, request);
    }

    Map<String, Object> answerWithDetours(
        CantorModel model, Map<String, Object> request, int maxDetours) {
      return new CantorAnswerer(catalog, model, false, maxDetours).answer(session, OWNER, request);
    }

    Map<String, Object> answerWithBeam(
        CantorModel model, Map<String, Object> request, int beamWidth) {
      return new CantorAnswerer(catalog, model, false, CantorAnswerer.MAX_DETOURS, beamWidth)
          .answer(session, OWNER, request);
    }

    @Override
    public void close() {
      store.close();
    }
  }
}
