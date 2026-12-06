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
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.admission.WritePolicies;
import com.integrallis.memory.api.admission.WritePolicy;
import com.integrallis.memory.api.erasure.ForgetRefusedException;
import com.integrallis.memory.api.erasure.ForgetSelector;
import com.integrallis.memory.api.erasure.StaleForgetException;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.security.AccessMode;
import com.integrallis.memory.api.security.IsolationPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.dreaming.Generation;
import com.integrallis.memory.security.SecuredMemoryStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #85: forget is two steps, bound and retiring. A dry run lists what a selector matches among the
 * current memories (at most 100) and is bound to the segment's state hash; an apply must cite it,
 * may name only ids it listed, is refused with nothing changed if the segment moved since, and
 * retires (never deletes) exactly the chosen set under a FORGOTTEN claim citing the dry run. Every
 * step is journalled with who asked and why, and the read-only, write-policy and isolation checks
 * of every write path apply.
 */
class ScopedForgetTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[8];
          v[Math.floorMod(text.hashCode(), 8)] = 1;
          return v;
        }

        @Override
        public int dimension() {
          return 8;
        }
      };

  private final Memory memory = Memory.builder().embedder(EMBEDDER).build();
  private final List<AdmissionJournal.Entry> lines = new ArrayList<>();

  @BeforeEach
  void journal() {
    memory.engine().admissionJournal(AdmissionJournal.inMemory(lines));
  }

  @AfterEach
  void tearDown() {
    memory.close();
  }

  private void remember(String id, String type, String predicate, String text) {
    memory.remember(
        SELF,
        MemoryRecord.create(
            id,
            JORDAN,
            type,
            text,
            predicate == null
                ? Map.of("authority", "AGENT")
                : Map.of("authority", "AGENT", "subject", "jordan", "predicate", predicate),
            T0));
  }

  private boolean current(String id) {
    var record = memory.get(SELF, JORDAN, id).orElseThrow();
    return record.validity().isOpenValidity() && record.validity().isCurrentRecord();
  }

  private String state() {
    return Generation.of(memory.engine(), JORDAN).stateHash();
  }

  private List<AdmissionJournal.Entry> linesOf(AdmissionJournal.Outcome outcome) {
    return lines.stream().filter(line -> line.outcome() == outcome).toList();
  }

  @Test
  void aDryRunListsWhatTheSelectorMatchesAndChangesNothing() {
    remember("e1", "episodic", null, "Attended the launch.");
    remember("e2", "episodic", null, "Lunch with Kim.");
    remember("s1", "semantic", "employer", "Jordan works at Acme.");
    var before = state();

    var preview = memory.forgetPreview(SELF, JORDAN, ForgetSelector.ofType("episodic"));

    assertThat(preview.ids()).containsExactlyInAnyOrder("e1", "e2");
    assertThat(preview.total()).isEqualTo(2);
    assertThat(preview.state()).as("bound to the segment's state").isEqualTo(before);
    assertThat(state()).as("a dry run moves nothing, its journal line included").isEqualTo(before);
    assertThat(current("e1")).as("a dry run retires nothing").isTrue();
  }

  @Test
  void anApplyWithoutADryRunIsRefused() {
    remember("e1", "episodic", null, "Attended the launch.");
    var before = state();

    assertThatExceptionOfType(IllegalStateException.class)
        .isThrownBy(
            () ->
                memory.forgetApply(
                    SELF, JORDAN, "no-such-preview", List.of("e1"), WriteAuthority.HUMAN, "test"))
        .withMessageContaining("dry run");
    assertThatExceptionOfType(IllegalStateException.class)
        .isThrownBy(
            () -> memory.forgetApply(SELF, JORDAN, null, null, WriteAuthority.HUMAN, "test"));
    assertThat(current("e1")).isTrue();
    assertThat(state()).isEqualTo(before);
  }

  @Test
  void anApplyNamingIdsOutsideTheDryRunIsRefusedWhole() {
    remember("e1", "episodic", null, "Attended the launch.");
    remember("s1", "semantic", "employer", "Jordan works at Acme.");
    var preview = memory.forgetPreview(SELF, JORDAN, ForgetSelector.ofType("episodic"));

    assertThatExceptionOfType(IllegalArgumentException.class)
        .isThrownBy(
            () ->
                memory.forgetApply(
                    SELF,
                    JORDAN,
                    preview.previewId(),
                    List.of("e1", "s1"),
                    WriteAuthority.HUMAN,
                    null))
        .withMessageContaining("s1");
    assertThat(current("e1")).as("refused whole, nothing retired").isTrue();
    assertThat(current("s1")).isTrue();
  }

  @Test
  void anApplyWithAStalePreviewIsRefusedAndChangesNothing() {
    remember("e1", "episodic", null, "Attended the launch.");
    remember("e2", "episodic", null, "Lunch with Kim.");
    var preview = memory.forgetPreview(SELF, JORDAN, ForgetSelector.ofType("episodic"));
    // The segment moves: a new episode would have matched, so the preview no longer describes it.
    remember("e3", "episodic", null, "Dinner with Ana.");
    var moved = state();

    var stale =
        assertThatExceptionOfType(StaleForgetException.class)
            .isThrownBy(
                () ->
                    memory.forgetApply(
                        SELF, JORDAN, preview.previewId(), null, WriteAuthority.HUMAN, "tidy up"))
            .actual();

    assertThat(stale.expectedState()).isEqualTo(preview.state());
    assertThat(stale.currentState()).isEqualTo(moved);
    assertThat(List.of("e1", "e2", "e3")).allMatch(this::current);
    assertThat(linesOf(AdmissionJournal.Outcome.RETIRED)).isEmpty();
    assertThat(linesOf(AdmissionJournal.Outcome.CONFLICT))
        .singleElement()
        .satisfies(
            line -> {
              assertThat(line.recordId()).isEqualTo(MemoryStore.FORGET_LINE);
              assertThat(line.otherId()).contains(preview.previewId());
              assertThat(line.detail()).contains("jordan").contains("moved");
            });
    assertThatExceptionOfType(IllegalStateException.class)
        .as("a stale preview is spent")
        .isThrownBy(
            () ->
                memory.forgetApply(
                    SELF, JORDAN, preview.previewId(), null, WriteAuthority.HUMAN, null));
  }

  @Test
  void aFreshPreviewRetiresExactlyThePreviewedSetAndNeverDeletes() {
    remember("e1", "episodic", null, "Attended the launch.");
    remember("e2", "episodic", null, "Lunch with Kim.");
    remember("s1", "semantic", "employer", "Jordan works at Acme.");
    var preview = memory.forgetPreview(SELF, JORDAN, ForgetSelector.ofType("episodic"));

    var certificate =
        memory.forgetApply(
            SELF, JORDAN, preview.previewId(), null, WriteAuthority.HUMAN, "user asked");

    assertThat(certificate.forgotten()).containsExactlyInAnyOrder("e1", "e2");
    assertThat(certificate.selector()).isEqualTo("type=episodic");
    assertThat(certificate.authority()).isEqualTo(WriteAuthority.HUMAN);
    assertThat(certificate.issuedBy()).isEqualTo("jordan");
    assertThat(certificate.reason()).isEqualTo("user asked");
    assertThat(certificate.state()).isEqualTo(preview.state());
    for (var id : List.of("e1", "e2")) {
      var retired = memory.get(SELF, JORDAN, id);
      assertThat(retired).as("retired, not deleted: %s", id).isPresent();
      assertThat(retired.get().validity().isOpenValidity()).isFalse();
      assertThat(retired.get().validity().invalidations())
          .singleElement()
          .satisfies(
              claim -> {
                assertThat(claim.reason()).isEqualTo(InvalidationReason.FORGOTTEN);
                assertThat(claim.writerId()).isEqualTo("jordan");
                assertThat(claim.provenanceRef()).contains(preview.previewId());
              });
    }
    assertThat(current("s1")).as("outside the selector").isTrue();
    assertThat(memory.recall(SELF, JORDAN, "Lunch with Kim.", 10))
        .extracting(MemoryRecord::id)
        .doesNotContain("e1", "e2");
    assertThat(memory.forgetPreview(SELF, JORDAN, ForgetSelector.ofType("episodic")).ids())
        .as("a retired memory is not offered again")
        .isEmpty();
  }

  @Test
  void anApplyOfASubsetRetiresOnlyThatSubsetAndSpendsThePreview() {
    remember("e1", "episodic", null, "Attended the launch.");
    remember("e2", "episodic", null, "Lunch with Kim.");
    var preview = memory.forgetPreview(SELF, JORDAN, ForgetSelector.ofType("episodic"));

    var certificate =
        memory.forgetApply(
            SELF, JORDAN, preview.previewId(), List.of("e1"), WriteAuthority.HUMAN, null);

    assertThat(certificate.forgotten()).containsExactly("e1");
    assertThat(certificate.reason()).isEmpty();
    assertThat(current("e1")).isFalse();
    assertThat(current("e2")).as("in the preview but not applied").isTrue();
    assertThatExceptionOfType(IllegalStateException.class)
        .as("a preview is used once")
        .isThrownBy(
            () ->
                memory.forgetApply(
                    SELF, JORDAN, preview.previewId(), List.of("e2"), WriteAuthority.HUMAN, null));
  }

  @Test
  void everyStepIsJournalledWithWhoAskedAndWhy() {
    remember("e1", "episodic", null, "Attended the launch.");
    remember("e2", "episodic", null, "Lunch with Kim.");
    var preview = memory.forgetPreview(SELF, JORDAN, ForgetSelector.ofType("episodic"));

    memory.forgetApply(SELF, JORDAN, preview.previewId(), null, WriteAuthority.HUMAN, "gdpr ask");

    assertThat(linesOf(AdmissionJournal.Outcome.FORGET_PREVIEWED))
        .singleElement()
        .satisfies(
            line -> {
              assertThat(line.recordId()).isEqualTo(Generation.READ_LINE);
              assertThat(line.detail())
                  .contains(preview.previewId())
                  .contains("jordan")
                  .contains("type=episodic")
                  .contains(preview.state());
            });
    assertThat(linesOf(AdmissionJournal.Outcome.RETIRED))
        .hasSize(2)
        .allSatisfy(
            line -> {
              assertThat(line.authority()).contains(WriteAuthority.HUMAN);
              assertThat(line.detail())
                  .contains(preview.previewId())
                  .contains("jordan")
                  .contains("gdpr ask");
            })
        .extracting(AdmissionJournal.Entry::recordId)
        .containsExactlyInAnyOrder("e1", "e2");
    assertThat(linesOf(AdmissionJournal.Outcome.FORGET_APPLIED))
        .singleElement()
        .satisfies(
            line -> {
              assertThat(line.recordId()).isEqualTo(MemoryStore.FORGET_LINE);
              assertThat(line.otherId()).contains(preview.previewId());
              assertThat(line.authority()).contains(WriteAuthority.HUMAN);
              assertThat(line.detail()).contains("jordan").contains("gdpr ask").contains("2 of 2");
            });
    assertThat(linesOf(AdmissionJournal.Outcome.EXCISED)).as("nothing was deleted").isEmpty();
  }

  @Test
  void aReadOnlyAttachmentRefusesTheApply() {
    remember("e1", "episodic", null, "Attended the launch.");
    var preview = memory.forgetPreview(SELF, JORDAN, ForgetSelector.ofType("episodic"));
    memory.attach(SELF, JORDAN, AccessMode.READ_ONLY);

    assertThatExceptionOfType(SecuredMemoryStore.ReadOnlyAttachmentException.class)
        .isThrownBy(
            () ->
                memory.forgetApply(
                    SELF, JORDAN, preview.previewId(), null, WriteAuthority.HUMAN, null));
    assertThat(current("e1")).isTrue();
  }

  @Test
  void theWritePolicyRefusesAnAuthorityThatMayNotSupersede() {
    remember("e1", "episodic", null, "Attended the launch.");
    memory
        .engine()
        .writePolicies(
            WritePolicies.of(
                WritePolicy.permissive(),
                Map.of(JORDAN.segmentKey(), WritePolicy.of("ALL", "HUMAN"))));
    var preview = memory.forgetPreview(SELF, JORDAN, ForgetSelector.ofType("episodic"));

    assertThatExceptionOfType(ForgetRefusedException.class)
        .isThrownBy(
            () ->
                memory.forgetApply(
                    SELF, JORDAN, preview.previewId(), null, WriteAuthority.AGENT, null))
        .withMessageContaining("AGENT");
    assertThatExceptionOfType(ForgetRefusedException.class)
        .as("no authority passes only a permissive policy")
        .isThrownBy(
            () ->
                memory.forgetApply(
                    SELF,
                    JORDAN,
                    memory
                        .forgetPreview(SELF, JORDAN, ForgetSelector.ofType("episodic"))
                        .previewId(),
                    null,
                    null,
                    null));
    assertThat(current("e1")).isTrue();
    assertThat(linesOf(AdmissionJournal.Outcome.REFUSED))
        .hasSize(2)
        .allSatisfy(line -> assertThat(line.recordId()).isEqualTo(MemoryStore.FORGET_LINE));

    var allowed = memory.forgetPreview(SELF, JORDAN, ForgetSelector.ofType("episodic"));
    assertThat(
            memory
                .forgetApply(SELF, JORDAN, allowed.previewId(), null, WriteAuthority.HUMAN, null)
                .forgotten())
        .as("the policy's own authority may forget")
        .containsExactly("e1");
  }

  @Test
  void anIsolatedAgentCannotForgetAnotherAgentsMemory() {
    var isolated = Memory.builder().embedder(EMBEDDER).build();
    isolated.secured().isolation(new IsolationPolicy(false, false, true, List.of()));
    try {
      var planner = Principal.agent("planner", "acme", "jordan");
      var coder = Principal.agent("coder", "acme", "jordan");
      isolated.remember(
          planner,
          MemoryRecord.create(
              "p1",
              JORDAN.withAgent("planner"),
              "episodic",
              "Planner: ship on Friday.",
              Map.of("authority", "AGENT"),
              T0));

      var preview = isolated.forgetPreview(coder, JORDAN, ForgetSelector.ofType("episodic"));
      assertThat(preview.ids()).as("another agent's memory is not listed").isEmpty();
      assertThatExceptionOfType(SecuredMemoryStore.AccessDeniedException.class)
          .isThrownBy(
              () ->
                  isolated.forgetApply(
                      coder,
                      JORDAN,
                      preview.previewId(),
                      List.of("p1"),
                      WriteAuthority.AGENT,
                      null));
      assertThat(
              isolated
                  .get(planner, JORDAN.withAgent("planner"), "p1")
                  .map(r -> r.validity().isOpenValidity()))
          .isEqualTo(Optional.of(true));
    } finally {
      isolated.close();
    }
  }

  @Test
  void selectorsByPredicateAndTimeWindowAndTheCap() {
    remember("s1", "semantic", "employer", "Jordan works at Acme.");
    remember("s2", "semantic", "city", "Jordan lives in Lisbon.");
    assertThat(memory.forgetPreview(SELF, JORDAN, ForgetSelector.ofPredicate("employer")).ids())
        .containsExactly("s1");
    assertThat(
            memory
                .forgetPreview(
                    SELF,
                    JORDAN,
                    ForgetSelector.recordedBetween(T0.minusSeconds(60), T0.plusSeconds(60)))
                .total())
        .isEqualTo(2);
    for (var i = 0; i < 105; i++) {
      remember("bulk" + i, "episodic", null, "Bulk note " + i + ".");
    }
    var capped = memory.forgetPreview(SELF, JORDAN, ForgetSelector.ofType("episodic"));
    assertThat(capped.ids()).hasSize(ForgetSelector.CAP);
    assertThat(capped.total()).isEqualTo(105);
  }

  /**
   * #85, owner decision "all three": a selector by query. The dry run lists what recall answers for
   * the query (at most CAP, read without touching), narrowed by any other condition; the apply
   * still takes ids from that dry run, and the selector the certificate names is the query.
   */
  @Test
  void aQuerySelectorListsWhatRecallAnswersAndTheApplyIsStillBoundToTheDryRun() {
    remember("locker", "semantic", null, "Gale's locker code is zqxv4471.");
    remember("tea", "semantic", null, "Riley drinks oolong tea every morning.");
    remember("locker-note", "episodic", null, "Gale changed the locker code on Monday.");
    var recalled =
        memory
            .recall(
                SELF,
                JORDAN,
                "locker code",
                ForgetSelector.DEFAULT_QUERY_LIMIT,
                MemoryFilter.any(),
                false)
            .stream()
            .map(MemoryRecord::id)
            .toList();
    var before = state();

    var preview = memory.forgetPreview(SELF, JORDAN, ForgetSelector.ofQuery("locker code"));

    // Exactly what recall answers for the query: the definition of the selector.
    assertThat(preview.ids()).containsExactlyInAnyOrderElementsOf(recalled).contains("locker");
    assertThat(preview.selector()).isEqualTo("query=\"locker code\"");
    // A dry run is a read: no access write-back, no state change.
    assertThat(state()).isEqualTo(before);
    assertThat(memory.get(SELF, JORDAN, "locker").orElseThrow().accessCount()).isZero();

    // Narrowed by type, and to recall's first answer: the semantic memory recall ranks first.
    var top =
        memory
            .recall(
                SELF, JORDAN, "locker code", 1, MemoryFilter.any().withTypeIds("semantic"), false)
            .getFirst()
            .id();
    var narrowed =
        memory.forgetPreview(
            SELF,
            JORDAN,
            new ForgetSelector(
                Optional.of("semantic"),
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                Optional.of("locker code"),
                1));
    assertThat(narrowed.ids()).containsExactly(top);
    assertThat(narrowed.selector()).isEqualTo("type=semantic query=\"locker code\" limit=1");

    assertThatExceptionOfType(IllegalArgumentException.class)
        .isThrownBy(
            () ->
                memory.forgetApply(
                    SELF,
                    JORDAN,
                    narrowed.previewId(),
                    List.of("locker-note"),
                    WriteAuthority.HUMAN,
                    null));
    var certificate =
        memory.forgetApply(SELF, JORDAN, narrowed.previewId(), null, WriteAuthority.HUMAN, "gone");
    assertThat(certificate.forgotten()).containsExactly(top);
    assertThat(certificate.selector()).isEqualTo(narrowed.selector());
    assertThat(current(top)).isFalse();
    assertThat(current("locker-note")).isTrue();
  }

  /** Review of #601: a query's line breaks are escaped, so a certificate's selector is one line. */
  @Test
  void aQueryWithLineBreaksAndQuotesDescribesOnOneLine() {
    var selector = ForgetSelector.ofQuery("a \"b\"\nc\rd");

    assertThat(selector.describe())
        .isEqualTo("query=\"a \\\"b\\\"\\nc\\rd\"")
        .doesNotContain("\n")
        .doesNotContain("\r");
  }

  @Test
  void aBlankQueryIsNoSelector() {
    assertThatExceptionOfType(IllegalArgumentException.class)
        .isThrownBy(() -> ForgetSelector.ofQuery("  "))
        .withMessageContaining("query");
  }

  /**
   * Review of #454: a dry run lists at most CAP ids of what matched. Applying it without naming ids
   * must not quietly retire only the listed part, or a caller who read "105 matched" believes all
   * went: the apply is refused, nothing retired, and naming the ids retires exactly those.
   */
  @Test
  void anApplyOfATruncatedDryRunIsRefusedUnlessItNamesTheIds() {
    for (var i = 0; i < 105; i++) {
      remember("bulk" + i, "episodic", null, "Bulk note " + i + ".");
    }
    var capped = memory.forgetPreview(SELF, JORDAN, ForgetSelector.ofType("episodic"));

    assertThatExceptionOfType(IllegalArgumentException.class)
        .isThrownBy(
            () ->
                memory.forgetApply(
                    SELF, JORDAN, capped.previewId(), null, WriteAuthority.HUMAN, null))
        .withMessageContaining("105")
        .withMessageContaining("ids");
    assertThat(current("bulk0")).isTrue();

    var some = capped.ids().subList(0, 3);
    var certificate =
        memory.forgetApply(SELF, JORDAN, capped.previewId(), some, WriteAuthority.HUMAN, null);
    assertThat(certificate.forgotten()).containsExactlyElementsOf(some);
  }
}
