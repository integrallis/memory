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
package com.integrallis.memory.core.graph;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The graph is a view over claims, and the properties that follow from that.
 *
 * <p>The scenario is the benchmark's own shape: a chain of facts where one link has been updated,
 * and a question that must be answered by walking the chain as it is believed now.
 */
class ClaimGraphTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "reader");
  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant NOW = Instant.parse("2026-06-01T00:00:00Z");

  private final MemoryStore store =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(3),
          new Bm25TextIndex(),
          RetrievalSettings.defaults());

  @AfterEach
  void tearDown() {
    store.close();
  }

  private void claim(
      String id, String subject, String predicate, String object, String text, Instant at) {
    var metadata = new LinkedHashMap<String, String>();
    metadata.put(ClaimGraph.SUBJECT_KEY, subject);
    metadata.put(ClaimGraph.PREDICATE_KEY, predicate);
    metadata.put(ClaimGraph.OBJECT_KEY, object);
    store.admit(
        MemoryRecord.create(id, SCOPE, MemoryType.SEMANTIC, text, metadata, at),
        new float[] {1, 0, 0},
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        at,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
  }

  @Test
  void aChainOfClaimsIsWalkable() {
    // "In which location did the spouse of Igor of Kiev pass away?" — the benchmark's own shape.
    claim(
        "c1",
        "igor-of-kiev",
        "spouse",
        "Olga of Kiev",
        "Igor of Kiev is married to Olga of Kiev.",
        T0);
    claim(
        "c2",
        "olga-of-kiev",
        "death-place",
        "Rodez",
        "Olga of Kiev died in the city of Rodez.",
        T0);

    var graph = ClaimGraph.assemble(store, SCOPE, NOW, record -> true);
    var twoHops =
        graph.walk("igor-of-kiev", 2).stream().filter(p -> p.edges().size() == 2).toList();

    assertThat(twoHops).hasSize(1);
    assertThat(twoHops.getFirst().end()).isEqualTo("Rodez");
    // The answer can cite the claims it walked, not just assert a node.
    assertThat(twoHops.getFirst().evidence())
        .extracting(MemoryRecord::id)
        .containsExactly("c1", "c2");
  }

  @Test
  void aSupersededLinkCannotEnterTheWalk() {
    // The update mechanic: the spouse changes, so the chain must lead somewhere else.
    claim("c1", "roy-rogers", "spouse", "Dale Evans", "Roy Rogers is married to Dale Evans.", T0);
    claim(
        "c2", "dale-evans", "death-place", "Apple Valley", "Dale Evans died in Apple Valley.", T0);
    claim("c3", "john-mcvie", "death-place", "London", "John McVie died in London.", T0);
    // A later claim about the same (subject, predicate): admission retires the earlier one.
    claim("c4", "roy-rogers", "spouse", "John McVie", "Roy Rogers is married to John McVie.", T1);

    var graph = ClaimGraph.assemble(store, SCOPE, NOW, record -> true);
    var ends =
        graph.walk("roy-rogers", 2).stream()
            .filter(p -> p.edges().size() == 2)
            .map(ClaimGraph.Path::end)
            .toList();

    // Only the current spouse's chain exists. The stale one is unreachable by construction —
    // not filtered out afterwards, simply never assembled.
    assertThat(ends).containsExactly("London");
  }

  @Test
  void theGraphAsOfAnEarlierInstantIsTheGraphAsItWasBelievedThen() {
    claim("c1", "roy-rogers", "spouse", "Dale Evans", "Roy Rogers is married to Dale Evans.", T0);
    claim("c4", "roy-rogers", "spouse", "John McVie", "Roy Rogers is married to John McVie.", T1);

    var believedInJanuary =
        ClaimGraph.assemble(store, SCOPE, T0.plus(Duration.ofDays(1)), record -> true)
            .walk("roy-rogers", 1);
    var believedNow = ClaimGraph.assemble(store, SCOPE, NOW, record -> true).walk("roy-rogers", 1);

    // Free time travel: a stored graph would need every edge versioned to answer this.
    assertThat(believedInJanuary).extracting(ClaimGraph.Path::end).containsExactly("Dale Evans");
    assertThat(believedNow).extracting(ClaimGraph.Path::end).containsExactly("John McVie");
  }

  @Test
  void walksRunBackwardsToo() {
    // "Who is married to Olga?" needs the inverse of the stored direction.
    claim("c1", "igor-of-kiev", "spouse", "Olga of Kiev", "Igor of Kiev is married to Olga.", T0);

    var graph = ClaimGraph.assemble(store, SCOPE, NOW, record -> true);

    assertThat(graph.incoming("Olga of Kiev")).hasSize(1);
    assertThat(graph.walk("olga-of-kiev", 1))
        .extracting(ClaimGraph.Path::end)
        .containsExactly("igor-of-kiev");
  }

  @Test
  void memoriesWithoutAClaimShapeAreIgnoredNotBroken() {
    store.admit(
        MemoryRecord.create(
            "prose", SCOPE, MemoryType.SEMANTIC, "A paragraph with no claim shape.", Map.of(), T0),
        new float[] {0, 1, 0},
        AdmissionSettings.defaults(),
        MemoryGovernor.none(),
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
    claim("c1", "a", "rel", "B", "A relates to B.", T0);

    var graph = ClaimGraph.assemble(store, SCOPE, NOW, record -> true);

    assertThat(graph.size()).isEqualTo(1); // the prose memory is still a memory, just not an edge
  }

  @Test
  void seedingNeedsNoRecogniserBecauseTheGraphKnowsItsOwnEntities() {
    claim("c1", "igor-of-kiev", "spouse", "Olga of Kiev", "Igor of Kiev is married to Olga.", T0);
    claim("c2", "olga-of-kiev", "death-place", "Rodez", "Olga of Kiev died in Rodez.", T0);
    claim("c3", "thomas-kyd", "birth-place", "London", "Thomas Kyd was born in London.", T0);

    var graph = ClaimGraph.assemble(store, SCOPE, NOW, record -> true);
    var seeds = graph.seedsIn("In which location did the spouse of Igor of Kiev pass away?", 5);

    // Only entities we hold claims about, and the longest match wins over its prefix.
    assertThat(seeds).contains("igor-of-kiev").doesNotContain("thomas-kyd");
  }

  @Test
  void seedingThenWalkingAnswersTheBenchmarksQuestionShape() {
    claim("c1", "igor-of-kiev", "spouse", "Olga of Kiev", "Igor of Kiev is married to Olga.", T0);
    claim("c2", "olga-of-kiev", "death-place", "Rodez", "Olga of Kiev died in Rodez.", T0);

    var graph = ClaimGraph.assemble(store, SCOPE, NOW, record -> true);
    var question = "In which location did the spouse of Igor of Kiev pass away?";
    var answers =
        graph.seedsIn(question, 3).stream()
            .flatMap(seed -> graph.walk(seed, 2).stream())
            .filter(path -> path.edges().size() == 2)
            .map(ClaimGraph.Path::end)
            .toList();

    // The gold answer, reached with no model in the loop.
    assertThat(answers).contains("Rodez");
  }

  @Test
  void aHubDoesNotMakeAWalkCombinatorial() {
    // The shape a real corpus has and the fixtures did not: many people die in one city, so the
    // inverse edges out of that city are enormous and two hops off it is a product, not a sum.
    // Before bounding, this enumerated every path and was a latent denial of service.
    for (var i = 0; i < 200; i++) {
      claim(
          "d" + i, "person-" + i, "death-place", "London", "Person " + i + " died in London.", T0);
    }
    var graph = ClaimGraph.assemble(store, SCOPE, NOW, record -> true);

    var walked = graph.walk("person-0", 3);

    assertThat(walked).isNotEmpty();
    assertThat(walked).hasSizeLessThanOrEqualTo(512); // bounded, and it returns at all
  }

  @Test
  void centralityRanksHubsAboveLeaves() {
    // A different question from "which entity does the question name": an entity many claims point
    // at is a hub of the story, and seeding by name alone gives every mention equal standing.
    for (var i = 0; i < 8; i++) {
      claim(
          "h" + i, "person-" + i, "death-place", "London", "Person " + i + " died in London.", T0);
    }
    claim("far", "obscure-person", "death-place", "Rodez", "An obscure person died in Rodez.", T0);

    var central = ClaimGraph.assemble(store, SCOPE, NOW, record -> true).central(20);

    // London (eight claims point at it) outranks Rodez (one), and both outrank any person, who is
    // only ever a subject and so is pointed at by nothing. Note Rodez still places well: PageRank
    // rewards being *referred to*, so a rarely-mentioned object beats a frequently-writing subject.
    // That is the intended behaviour and worth stating, because it is not what "importance" would
    // suggest at a glance.
    assertThat(central.indexOf("london")).isEqualTo(0);
    assertThat(central.indexOf("rodez")).isLessThan(central.indexOf("person-0"));
  }

  @Test
  void reachabilityAnswersWhatIsNearWithoutBuildingEveryPath() {
    claim("c1", "igor-of-kiev", "spouse", "Olga of Kiev", "Igor married Olga.", T0);
    claim("c2", "olga-of-kiev", "death-place", "Rodez", "Olga died in Rodez.", T0);
    claim("c3", "thomas-kyd", "birth-place", "London", "Thomas Kyd was born in London.", T0);

    var reachable =
        ClaimGraph.assemble(store, SCOPE, NOW, record -> true).reachableFrom("igor-of-kiev", 2);

    // A set and its distances, computed breadth-first — enumerating paths to derive it would be
    // exponential work for a linear answer.
    assertThat(reachable).containsEntry("igor-of-kiev", 0).containsEntry("olga-of-kiev", 1);
    assertThat(reachable).containsEntry("rodez", 2);
    assertThat(reachable).doesNotContainKey("thomas-kyd"); // a different component entirely
  }

  @Test
  void rankingFromSeedsPrefersWhatThisQuestionsNeighbourhoodConcentratesOn() {
    // Two clusters. The question is about Igor, so Igor's cluster should rank above a busier one
    // he has nothing to do with — which is exactly what a global score cannot express, since it
    // returns the same order whatever is asked.
    claim("c1", "igor-of-kiev", "spouse", "Olga of Kiev", "Igor married Olga.", T0);
    claim("c2", "olga-of-kiev", "death-place", "Rodez", "Olga died in Rodez.", T0);
    for (var i = 0; i < 12; i++) {
      claim(
          "f" + i, "famous-" + i, "death-place", "London", "Famous " + i + " died in London.", T0);
    }

    var ranked =
        ClaimGraph.assemble(store, SCOPE, NOW, record -> true)
            .rankedFrom(Set.of("igor-of-kiev"), 2);

    assertThat(ranked).contains("rodez");
    assertThat(ranked.indexOf("rodez")).isLessThan(ranked.size());
    // London is the graph's biggest hub and is not in Igor's neighbourhood at all, so it must not
    // appear — the restart is what keeps a global hub out of a local answer.
    assertThat(ranked).doesNotContain("london");
  }

  @Test
  void rankingWithNoReachableSeedIsEmptyRatherThanArbitrary() {
    claim("c1", "igor-of-kiev", "spouse", "Olga of Kiev", "Igor married Olga.", T0);
    var graph = ClaimGraph.assemble(store, SCOPE, NOW, record -> true);

    assertThat(graph.rankedFrom(Set.of("nobody-we-hold-claims-about"), 2)).isEmpty();
  }

  @Test
  void depthComesFromTheQuestionRatherThanFromConfiguration() {
    claim("c1", "our-mutual-friend", "author", "Charles Dickens", "Dickens wrote it.", T0);
    claim("c2", "charles-dickens", "spouse", "Catherine Dickens", "He married Catherine.", T0);
    claim("c3", "catherine-dickens", "citizen", "Belgium", "She is Belgian.", T0);
    var graph = ClaimGraph.assemble(store, SCOPE, NOW, record -> true);

    // Three relations named, so four hops are allowed — the count is a floor, because a chain
    // routinely needs a hop the phrasing skips.
    assertThat(graph.depthFor("the citizen of the spouse of the author of X", 5)).isEqualTo(4);
    // One relation named: a shallow walk, which is what stops a one-hop question dragging in a
    // neighbourhood of noise.
    assertThat(graph.depthFor("who is the spouse of X", 5)).isEqualTo(2);
    // Never deeper than the cap, and the cap of zero still switches the stage off entirely.
    assertThat(graph.depthFor("the citizen of the spouse of the author of X", 2)).isEqualTo(2);
    assertThat(graph.depthFor("anything at all", 0)).isEqualTo(0);
  }

  /**
   * The configured hops are a hard cap, with no floor under them: a question-derived depth of 2
   * must not override an explicit 1. A chain A-B-C walked from A at a cap of 1 reaches B's claim
   * and not C's.
   */
  @Test
  void aCapOfOneWalksExactlyOneHop() {
    claim("ab", "a", "knows", "B", "A knows B.", T0);
    claim("bc", "b", "knows", "C", "B knows C.", T0);
    var graph = ClaimGraph.assemble(store, SCOPE, NOW, record -> true);

    var depth = graph.depthFor("who does A know?", 1);
    assertThat(depth).isEqualTo(1);
    var reached =
        graph.walk("a", depth).stream()
            .flatMap(path -> path.evidence().stream())
            .map(MemoryRecord::id)
            .collect(java.util.stream.Collectors.toSet());
    assertThat(reached).contains("ab").doesNotContain("bc");
    // The question-derived minimum still applies under a cap that allows it.
    assertThat(graph.depthFor("who does A know?", 5)).isEqualTo(2);
  }

  @Test
  void cyclesDoNotHangTheWalk() {
    claim("c1", "a", "knows", "B", "A knows B.", T0);
    claim("c2", "b", "knows", "A", "B knows A.", T0);

    var graph = ClaimGraph.assemble(store, SCOPE, NOW, record -> true);

    assertThat(graph.walk("a", 4)).isNotEmpty(); // terminates
  }
}
