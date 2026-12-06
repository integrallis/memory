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
package com.integrallis.memory.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.temporal.TemporalValidity;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The two further fusion inputs, the question's time window (#68) and the entity boost (#71),
 * through {@link MemoryStore#recall}: each reorders exactly one pair with its switch on and changes
 * nothing with it off, and a {@link RecallTrace} reports what each signal contributed.
 *
 * <p>Semantic retrieval only, recency off, so the only rankings are the semantic one and the switch
 * under test. With reciprocal rank fusion at k=1 a record second by meaning (1/3) and first in the
 * added ranking (1/2) scores 5/6 and overtakes the record first by meaning alone (1/2).
 */
class FusionListsRecallTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "dana");
  private static final Instant NOW = Instant.parse("2026-04-15T10:00:00Z");
  private static final RetrievalSettings BASE =
      RetrievalSettings.defaults().semanticOnly().withoutRecency();
  private static final float[] QUERY = {1, 0, 0};

  private static MemoryRecord dated(
      String id, String text, String occurred, Map<String, String> m) {
    var record = MemoryRecord.create(id, SCOPE, MemoryType.EPISODIC, text, m, NOW);
    return record.withValidity(TemporalValidity.startingAt(Instant.parse(occurred), NOW));
  }

  private static MemoryStore store(RetrievalSettings settings) {
    var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            new Bm25TextIndex(),
            settings);
    // By meaning: lasagna 1.0, risotto 0.8, curry 0.6. Only the risotto happened in March 2026, and
    // only the risotto names Marco.
    store.remember(
        dated("lasagna", "Cooked lasagna with Priya", "2026-01-10T19:00:00Z", Map.of()),
        new float[] {1, 0, 0});
    store.remember(
        dated(
            "risotto",
            "Cooked risotto with Marco",
            "2026-03-14T19:00:00Z",
            Map.of("entities", "Marco,risotto")),
        new float[] {0.8f, 0.6f, 0});
    store.remember(
        dated("curry", "Cooked curry alone", "2026-02-10T19:00:00Z", Map.of()),
        new float[] {0.6f, 0.8f, 0});
    return store;
  }

  /** Every record served, recording into {@code trace} (#519's trace, which #71 also writes). */
  private static MemoryStore.RecallAccess traced(RecallTrace trace) {
    return new MemoryStore.RecallAccess() {
      @Override
      public boolean readable(MemoryRecord record) {
        return true;
      }

      @Override
      public RecallTrace trace() {
        return trace;
      }
    };
  }

  private static List<String> recall(RetrievalSettings settings, String question) {
    try (var store = store(settings)) {
      return store.recall(SCOPE, question, QUERY, 3, MemoryFilter.any(), NOW, false).stream()
          .map(MemoryRecord::id)
          .toList();
    }
  }

  @Test
  void theTemporalWindowReordersExactlyOnePairOnlyWhenOn() {
    var question = "What did I cook in March 2026?";
    assertThat(recall(BASE, question)).containsExactly("lasagna", "risotto", "curry");
    assertThat(recall(BASE.withTemporalWindow(true), question))
        .containsExactly("risotto", "lasagna", "curry");
  }

  @Test
  void aQuestionNamingNoWindowRanksAsWithTheSwitchOff() {
    var question = "What did I cook?";
    assertThat(recall(BASE.withTemporalWindow(true), question))
        .containsExactly("lasagna", "risotto", "curry");
  }

  @Test
  void theEntityBoostReordersExactlyOnePairOnlyWhenOn() {
    var question = "What did Marco and I cook?";
    assertThat(recall(BASE, question)).containsExactly("lasagna", "risotto", "curry");
    assertThat(recall(BASE.withEntityBoost(true), question))
        .containsExactly("risotto", "lasagna", "curry");
  }

  @Test
  void aQueryNamingNoIndexedEntityRanksAsWithTheSwitchOff() {
    assertThat(recall(BASE.withEntityBoost(true), "What did Priya cook?"))
        .containsExactly("lasagna", "risotto", "curry");
  }

  @Test
  void theTraceReportsEachSignalsContribution() {
    var trace = new RecallTrace();
    try (var store = store(BASE.withTemporalWindow(true).withEntityBoost(true))) {
      var ids =
          store
              .recall(
                  SCOPE,
                  "What did Marco and I cook in March 2026?",
                  QUERY,
                  3,
                  MemoryFilter.any(),
                  NOW,
                  false,
                  traced(trace))
              .stream()
              .map(MemoryRecord::id)
              .toList();
      assertThat(ids.getFirst()).isEqualTo("risotto");
    }
    assertThat(trace.window()).isPresent();
    assertThat(trace.window().get().toString())
        .isEqualTo("2026-03-01T00:00:00Z/2026-04-01T00:00:00Z");

    var risotto = trace.explain("risotto");
    assertThat(risotto.keySet()).containsExactly("semantic", "temporalWindow", "entity", "fusion");
    assertThat(risotto.get("semantic").rank()).isEqualTo(2);
    assertThat(risotto.get("semantic").score()).isCloseTo(0.8, within(1e-5));
    assertThat(risotto.get("temporalWindow").rank()).isEqualTo(1);
    assertThat(risotto.get("entity").rank()).isEqualTo(1);
    assertThat(risotto.get("entity").score()).isCloseTo(0.5, within(1e-6));
    assertThat(risotto.get("fusion").rank()).isEqualTo(1);
    // 1/(1+2) + 1/(1+1) + 1/(1+1)
    assertThat(risotto.get("fusion").score()).isCloseTo(1.0 / 3 + 1.0, within(1e-5));

    var lasagna = trace.explain("lasagna");
    assertThat(lasagna.keySet()).containsExactly("semantic", "fusion");
    assertThat(lasagna.get("semantic").rank()).isEqualTo(1);
    assertThat(lasagna.get("fusion").rank()).isEqualTo(2);

    assertThat(trace.explain("no-such-record")).isEmpty();
  }

  @Test
  void withNoFurtherChannelTheTraceRepeatsTheOneRanking() {
    var trace = new RecallTrace();
    try (var store = store(BASE)) {
      store.recall(
          SCOPE, "What did I cook?", QUERY, 3, MemoryFilter.any(), NOW, false, traced(trace));
    }
    assertThat(trace.explain("curry").keySet()).containsExactly("semantic", "fusion");
    assertThat(trace.window()).isEmpty();
    assertThat(trace.explain("curry").get("semantic"))
        .isEqualTo(trace.explain("curry").get("fusion"));
  }

  /**
   * The source layer's channels are named in kebab-case in the trace, as the REST explain reports
   * them: {@code source-semantic} (and {@code source-lexical} when keywords retrieve).
   */
  @Test
  void theSourceChannelIsNamedInKebabCase() {
    var trace = new RecallTrace();
    try (var store = store(BASE.withSourceChannel(true))) {
      store.remember(
          MemoryRecord.create(
              "source-1",
              SCOPE,
              com.integrallis.memory.api.model.SourceLayer.TYPE_ID,
              "We cooked risotto with Marco on a Saturday in March.",
              Map.of(),
              NOW),
          new float[] {0.9f, 0.1f, 0});
      store.recall(
          SCOPE, "What did I cook?", QUERY, 3, MemoryFilter.any(), NOW, false, traced(trace));
    }
    assertThat(trace.explain("source-1").keySet()).containsExactly("source-semantic", "fusion");
  }
}
