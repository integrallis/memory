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
        at);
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

    var graph = ClaimGraph.assemble(store, SCOPE, NOW);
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

    var graph = ClaimGraph.assemble(store, SCOPE, NOW);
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
        ClaimGraph.assemble(store, SCOPE, T0.plus(Duration.ofDays(1))).walk("roy-rogers", 1);
    var believedNow = ClaimGraph.assemble(store, SCOPE, NOW).walk("roy-rogers", 1);

    // Free time travel: a stored graph would need every edge versioned to answer this.
    assertThat(believedInJanuary).extracting(ClaimGraph.Path::end).containsExactly("Dale Evans");
    assertThat(believedNow).extracting(ClaimGraph.Path::end).containsExactly("John McVie");
  }

  @Test
  void walksRunBackwardsToo() {
    // "Who is married to Olga?" needs the inverse of the stored direction.
    claim("c1", "igor-of-kiev", "spouse", "Olga of Kiev", "Igor of Kiev is married to Olga.", T0);

    var graph = ClaimGraph.assemble(store, SCOPE, NOW);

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
        T0);
    claim("c1", "a", "rel", "B", "A relates to B.", T0);

    var graph = ClaimGraph.assemble(store, SCOPE, NOW);

    assertThat(graph.size()).isEqualTo(1); // the prose memory is still a memory, just not an edge
  }

  @Test
  void seedingNeedsNoRecogniserBecauseTheGraphKnowsItsOwnEntities() {
    claim("c1", "igor-of-kiev", "spouse", "Olga of Kiev", "Igor of Kiev is married to Olga.", T0);
    claim("c2", "olga-of-kiev", "death-place", "Rodez", "Olga of Kiev died in Rodez.", T0);
    claim("c3", "thomas-kyd", "birth-place", "London", "Thomas Kyd was born in London.", T0);

    var graph = ClaimGraph.assemble(store, SCOPE, NOW);
    var seeds = graph.seedsIn("In which location did the spouse of Igor of Kiev pass away?", 5);

    // Only entities we hold claims about, and the longest match wins over its prefix.
    assertThat(seeds).contains("igor-of-kiev").doesNotContain("thomas-kyd");
  }

  @Test
  void seedingThenWalkingAnswersTheBenchmarksQuestionShape() {
    claim("c1", "igor-of-kiev", "spouse", "Olga of Kiev", "Igor of Kiev is married to Olga.", T0);
    claim("c2", "olga-of-kiev", "death-place", "Rodez", "Olga of Kiev died in Rodez.", T0);

    var graph = ClaimGraph.assemble(store, SCOPE, NOW);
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
  void cyclesDoNotHangTheWalk() {
    claim("c1", "a", "knows", "B", "A knows B.", T0);
    claim("c2", "b", "knows", "A", "B knows A.", T0);

    var graph = ClaimGraph.assemble(store, SCOPE, NOW);

    assertThat(graph.walk("a", 4)).isNotEmpty(); // terminates
  }
}
