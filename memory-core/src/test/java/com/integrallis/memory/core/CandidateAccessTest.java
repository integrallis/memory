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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.admission.TypedDecisionGate;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.Bm25TextIndex;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Admission reads stored records through one candidate lookup with an access view (#475 review,
 * ready for #469): an answer prepared under one view is never used under another, view ids are
 * unique per rule, neighbours a view hides cannot push a visible near duplicate out, and no method
 * on the admission path reads the segment's indexes any other way.
 */
class CandidateAccessTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
  private static final AdmissionSettings SETTINGS = AdmissionSettings.defaults();

  private final MemoryStore store =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(4),
          new Bm25TextIndex(),
          RetrievalSettings.defaults());

  @AfterEach
  void tearDown() {
    store.close();
  }

  private static MemoryRecord claim(String id, String text, Map<String, String> extra) {
    var metadata = new java.util.HashMap<String, String>(extra);
    metadata.put("subject", "project-alpha");
    metadata.put("predicate", "owner");
    return MemoryRecord.create(id, JORDAN, MemoryType.SEMANTIC, text, metadata, T0);
  }

  @Test
  void anAnswerPreparedUnderOneViewIsNeverUsedUnderAnother() {
    store.admit(
        claim("m1", "Alice owns project alpha.", Map.of()),
        new float[] {1, 0, 0, 0},
        SETTINGS,
        MemoryGovernor.none(),
        T0);
    store.typedDecisionGate(
        (c, i) -> new TypedDecisionGate.Result(TypedDecisionGate.Decision.NEW, 0.99), 0.7, 0.8);
    var viewA = MemoryStore.CandidateAccess.of("test-view-a", record -> true);
    var viewB = MemoryStore.CandidateAccess.of("test-view-b", record -> true);
    var candidate = claim("m2", "Bob owns project alpha.", Map.of());

    assertThatThrownBy(
            () ->
                store.atomicallyGated(
                    List.of(MemoryStore.GateCandidate.of(candidate)),
                    SETTINGS,
                    viewA,
                    () ->
                        store.atomically(
                            JORDAN,
                            snapshot ->
                                store.admit(
                                    candidate,
                                    new float[] {0, 1, 0, 0},
                                    SETTINGS,
                                    MemoryGovernor.none(),
                                    T0,
                                    viewB))))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("no prepared gate answer");
  }

  @Test
  void viewIdsAreUniquePerAccessRule() {
    Predicate<MemoryRecord> rule = record -> true;
    assertThat(MemoryStore.CandidateAccess.of("test-unique", rule))
        .isEqualTo(MemoryStore.CandidateAccess.of("test-unique", rule));
    assertThatThrownBy(() -> MemoryStore.CandidateAccess.of("test-unique", record -> false))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> MemoryStore.CandidateAccess.of("all", rule))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void neighboursAViewHidesCannotPushAVisibleNearDuplicateOut() {
    var same = new float[] {1, 0, 0, 0};
    for (var i = 0; i < 12; i++) {
      store.remember(
          MemoryRecord.create(
              "h" + i,
              JORDAN,
              MemoryType.SEMANTIC,
              "hidden note " + i,
              Map.of("hidden", "true"),
              T0),
          same);
    }
    store.remember(
        MemoryRecord.create("v1", JORDAN, MemoryType.SEMANTIC, "visible note", Map.of(), T0), same);
    var visibleOnly =
        MemoryStore.CandidateAccess.of(
            "test-visible-only", record -> !"true".equals(record.metadata().get("hidden")));

    var decision =
        store.admit(
            MemoryRecord.create("c1", JORDAN, MemoryType.SEMANTIC, "a new note", Map.of(), T0),
            same,
            SETTINGS,
            MemoryGovernor.none(),
            T0,
            visibleOnly);

    assertThat(decision)
        .isInstanceOfSatisfying(
            AdmissionDecision.NearDuplicate.class,
            near -> assertThat(near.existingId()).isEqualTo("v1"));
  }

  /**
   * A code-structure guard: the methods on the admission path read the segment's indexes and
   * records only through {@code candidates}, {@code candidate} and {@code visibleNeighbours}, the
   * helpers that apply the access view.
   */
  @Test
  void theAdmissionPathReadsStoredRecordsOnlyThroughTheCandidateLookup() throws Exception {
    var source =
        Files.readString(Path.of("src/main/java/com/integrallis/memory/core/MemoryStore.java"));
    var admissionPath =
        List.of(
            "decide",
            "admitLocked",
            "supersedeLocked",
            "claimsOnKey",
            "gateIncumbent",
            "askGate",
            "stillAnswers",
            "gated",
            "preparedAnswer",
            "holdsExactly",
            "reassertedReadingOf",
            "adjudicationIncumbent",
            "knownPredicatesVisible");
    var forbidden =
        List.of("lookup(", "index.search(", " get(", "(get(", "documents.", "knownPredicates(");
    for (var method : admissionPath) {
      var bodies = bodiesOf(source, method);
      assertThat(bodies).as("method %s exists", method).isNotEmpty();
      for (var body : bodies) {
        for (var pattern : forbidden) {
          assertThat(body)
              .as("%s reads stored records without the access view (%s)", method, pattern)
              .doesNotContain(pattern);
        }
      }
    }
  }

  /** The bodies of every method declared with this name, found by brace matching. */
  private static List<String> bodiesOf(String source, String name) {
    var bodies = new java.util.ArrayList<String>();
    var declaration =
        java.util.regex.Pattern.compile(
            "\\n  (?:private|public|static|final|<[^>]+>|[\\w.<>\\[\\], ?]+\\s)+"
                + java.util.regex.Pattern.quote(name)
                + "\\(");
    var matcher = declaration.matcher(source);
    while (matcher.find()) {
      var open = source.indexOf('{', matcher.end());
      var semicolon = source.indexOf(';', matcher.end());
      if (open < 0
          || (semicolon >= 0
              && semicolon < open
              && !source.substring(matcher.end(), semicolon).contains("("))) {
        continue;
      }
      var depth = 0;
      for (var i = open; i < source.length(); i++) {
        var c = source.charAt(i);
        if (c == '{') {
          depth++;
        } else if (c == '}' && --depth == 0) {
          bodies.add(stripComments(source.substring(open, i + 1)));
          break;
        }
      }
    }
    return bodies;
  }

  private static String stripComments(String body) {
    return body.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("//[^\\n]*", "");
  }
}
