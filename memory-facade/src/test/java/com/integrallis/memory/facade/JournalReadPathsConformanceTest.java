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
package com.integrallis.memory.facade;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.security.IsolationPolicy;
import com.integrallis.memory.api.security.Principal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #293 re-review: no path that returns journal lines hands a caller a line about a record it may
 * not read. Under agent privacy the user writes U, the planner's private P supersedes it and P2
 * supersedes P. A record's history follows supersession forward and includes lines naming it, so
 * {@code journalHistory(U)} reaches P's and P2's lines; as the coder, none of them may come back,
 * from any path. Every public {@link Memory} method returning journal entries must be probed here.
 */
class JournalReadPathsConformanceTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final MemoryScope PLANNER_SCOPE = JORDAN.withAgent("planner");
  private static final Principal USER = Principal.user("jordan", "acme");
  private static final Principal PLANNER = Principal.agent("planner", "acme", "jordan");
  private static final Principal CODER = Principal.agent("coder", "acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");
  private static final Set<String> PRIVATE = Set.of("planner-secret-1", "planner-secret-2");

  /** The journal-returning paths this test probes, by name. */
  private static final Set<String> PROBED = Set.of("journal", "journalHistory");

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[4];
          v[Math.floorMod(text.hashCode(), 4)] = 1;
          return v;
        }

        @Override
        public int dimension() {
          return 4;
        }
      };

  private final Memory memory =
      Memory.builder().embedder(EMBEDDER).clock(Clock.fixed(T1, ZoneOffset.UTC)).build();
  private final List<AdmissionJournal.Entry> lines = new ArrayList<>();

  private static MemoryRecord claim(MemoryScope scope, String id, String text, Instant validFrom) {
    return MemoryRecord.create(
        id,
        scope,
        MemoryType.SEMANTIC.id(),
        text,
        Map.of(
            "subject",
            "release",
            "predicate",
            "day",
            "cardinality",
            "one",
            WriteAuthority.KEY,
            "HUMAN"),
        validFrom);
  }

  @BeforeEach
  void setUp() {
    memory.engine().admissionJournal(AdmissionJournal.inMemory(lines));
    memory.secured().isolation(new IsolationPolicy(false, false, true, List.of()));
    memory.remember(USER, claim(JORDAN, "U", "Release on Monday.", T0));
    memory.remember(PLANNER, claim(PLANNER_SCOPE, "planner-secret-1", "Release on Friday.", T1));
    memory.remember(
        PLANNER,
        claim(PLANNER_SCOPE, "planner-secret-2", "Release on Sunday.", T1.plusSeconds(10)));
  }

  @AfterEach
  void tearDown() {
    memory.close();
  }

  private static List<String> recordIds(List<AdmissionJournal.Entry> entries) {
    return entries.stream().map(AdmissionJournal.Entry::recordId).toList();
  }

  @Test
  void theFixtureReallyLinksThePrivateLinesToU() {
    assertThat(recordIds(memory.journalHistory(USER, JORDAN, "U").orElseThrow()))
        .as("the user, who may read everything, sees the chain from U")
        .containsAll(PRIVATE);
  }

  @Test
  void noJournalPathReturnsALineAboutARecordTheCallerCannotRead() {
    assertThat(recordIds(memory.journalHistory(CODER, JORDAN, "U").orElseThrow()))
        .as("journalHistory(U) as coder")
        .doesNotContainAnyElementsOf(PRIVATE);
    assertThat(recordIds(memory.journal(CODER, JORDAN).orElseThrow()))
        .as("journal as coder")
        .doesNotContainAnyElementsOf(PRIVATE);
    assertThat(String.join("\n", memory.projection(CODER, JORDAN).values()))
        .as("projection as coder")
        .doesNotContain("planner-secret");
    assertThat(memory.since(CODER, JORDAN, Instant.MIN))
        .extracting(MemoryRecord::id)
        .as("since as coder")
        .doesNotContainAnyElementsOf(PRIVATE);
  }

  @Test
  void everyPublicPathReturningJournalLinesIsProbed() {
    var returning =
        Arrays.stream(Memory.class.getMethods())
            .filter(m -> m.getGenericReturnType().getTypeName().contains("AdmissionJournal$Entry"))
            .map(java.lang.reflect.Method::getName)
            .collect(Collectors.toSet());
    assertThat(PROBED).as("add a probe for each new path").containsAll(returning);
  }
}
