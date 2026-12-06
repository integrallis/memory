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
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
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

  /**
   * #469 review: a view's identity is its id, a value. A second request building the same view with
   * a fresh lambda is the same view (it used to throw: a static registry compared rules by object
   * identity), and nothing is kept per id, so views built per request leave nothing behind.
   */
  @Test
  void aViewIsItsIdAValueWithNoRegistry() {
    for (var i = 0; i < 10_000; i++) {
      var id = "request " + i;
      Predicate<MemoryRecord> fresh = record -> true;
      assertThat(MemoryStore.CandidateAccess.of(id, fresh))
          .isEqualTo(MemoryStore.CandidateAccess.of(id, record -> true));
    }
    assertThat(MemoryStore.CandidateAccess.of("a", r -> true))
        .isNotEqualTo(MemoryStore.CandidateAccess.of("b", r -> true));
    assertThat(MemoryStore.CandidateAccess.system("why").id()).isEqualTo("system: why");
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
    // #469 review: no hand-kept method list. Every MemoryStore method reachable from an engine
    // entry point that admits, supersedes or re-verifies is covered, found by following calls; a
    // method is left out only by naming it below with the reason it may read the store directly.
    var reachable = reachableFrom(source, ENTRY_POINTS);
    assertThat(reachable).as("the entry points are found").containsAll(ENTRY_POINTS);
    assertThat(EXEMPT.keySet()).as("exemptions naming no reachable method").isSubsetOf(reachable);
    for (var method : reachable) {
      if (SANCTIONED.contains(method) || EXEMPT.containsKey(method)) {
        continue;
      }
      for (var body : bodiesOf(source, method)) {
        for (var pattern : FORBIDDEN) {
          assertThat(body)
              .as("%s reads stored records without the access view (%s)", method, pattern)
              .doesNotContain(pattern);
        }
      }
    }
  }

  /** The engine's entry points that admit, supersede or act on existing records. */
  static final List<String> ENTRY_POINTS =
      List.of(
          "admit",
          "supersede",
          "admitForSupersession",
          "supersedeReading",
          "addVerifications",
          "atomicallyGated");

  /**
   * Every form of a direct read: the raw lookups and indexes by any reference, the record read by
   * id however it is spelt, and the unfiltered claim helpers (#469 review G1).
   */
  static final List<String> FORBIDDEN =
      List.of(
          "lookup(",
          "index.",
          "textIndex",
          "idsBy",
          "documents.",
          "Documents.",
          "rawDocuments",
          " get(",
          "(get(",
          "this.get(",
          "withClaimKeyOf(",
          "knownPredicates(");

  /** The view's own implementation: every read through these is filtered by the access view. */
  static final java.util.Set<String> SANCTIONED =
      java.util.Set.of(
          "candidates",
          "candidate",
          "visibleNeighbours",
          "knownPredicatesVisible",
          "candidateVector");

  /**
   * Methods reachable from an entry point that read the store directly, each with why that cannot
   * compare a caller's write with, close or name a record outside its reach. Reviewed; the guard
   * does not look inside them, so adding one is a decision.
   */
  static final java.util.Map<String, String> EXEMPT =
      java.util.Map.ofEntries(
          java.util.Map.entry("write", "writes the candidate"),
          java.util.Map.entry("writeWithExistingEmbedding", "writes the candidate"),
          java.util.Map.entry("commitIndexes", "makes writes visible; reads nothing"),
          java.util.Map.entry("putReview", "stores a review item"),
          java.util.Map.entry("putReviewAt", "stores a review item"),
          java.util.Map.entry("reviewItems", "the review queue's own items, not records"),
          java.util.Map.entry("recordConstruction", "the construction record, not a memory"),
          java.util.Map.entry("provenanceEpoch", "the erasure epoch a write is stamped with"),
          java.util.Map.entry("epochOf", "the erasure epoch a write is stamped with"),
          java.util.Map.entry("entryFor", "journal bookkeeping"),
          java.util.Map.entry("nextSequence", "journal bookkeeping"),
          java.util.Map.entry("journalConsolidation", "journal bookkeeping"),
          java.util.Map.entry(
              "addVerificationsLocked",
              "acts on the record its entry point checked against the view (requireWithinReach)"),
          java.util.Map.entry(
              "supersedeReadingLocked",
              "acts on the records its entry point checked against the view (requireWithinReach)"),
          java.util.Map.entry(
              "settleSupersessionLocked", "settles the caller's own pending reading, by id"),
          java.util.Map.entry(
              "cascadeFrom", "the derived-source cascade after the writer's own retirement"),
          java.util.Map.entry(
              "flagDerived", "the derived-source cascade after the writer's own retirement"),
          java.util.Map.entry(
              "hiddenIdRefusal",
              "reads the record stored under the candidate's own id past the view, to refuse a"
                  + " write that would replace it (#613); it answers only refused or not, in"
                  + " words naming no owner, and compares nothing"),
          java.util.Map.entry(
              "requireDerivationWithinSegment",
              "returns at once for a caller's view, so a cited id answers the same wherever it"
                  + " is; under a system view it refuses a source in another segment"));

  /** The MemoryStore methods reachable from {@code entries} by name, not entering exemptions. */
  static java.util.Set<String> reachableFrom(String source, List<String> entries) {
    var seen = new java.util.TreeSet<String>();
    var stack = new java.util.ArrayDeque<>(entries);
    var call = java.util.regex.Pattern.compile("(?<![\\w.])(\\w+)\\(|this\\.(\\w+)\\(");
    while (!stack.isEmpty()) {
      var name = stack.pop();
      if (seen.contains(name)) {
        continue;
      }
      var bodies = bodiesOf(source, name);
      if (bodies.isEmpty()) {
        continue;
      }
      seen.add(name);
      if (SANCTIONED.contains(name) || EXEMPT.containsKey(name)) {
        continue;
      }
      for (var body : bodies) {
        var matcher = call.matcher(body);
        while (matcher.find()) {
          var callee = matcher.group(1) != null ? matcher.group(1) : matcher.group(2);
          if (!seen.contains(callee) && !Character.isUpperCase(callee.charAt(0))) {
            stack.push(callee);
          }
        }
      }
    }
    return seen;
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
