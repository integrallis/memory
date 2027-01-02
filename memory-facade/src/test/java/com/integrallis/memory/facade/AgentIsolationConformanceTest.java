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

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.erasure.ForgetSelector;
import com.integrallis.memory.api.extraction.ExtractedMemory;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.provenance.Verification;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.review.ReviewItem;
import com.integrallis.memory.api.review.ReviewResolution;
import com.integrallis.memory.api.security.AgentGrant;
import com.integrallis.memory.api.security.IsolationPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationEvent;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.security.SecuredMemoryStore;
import java.lang.reflect.Method;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * #83, every path: under agent privacy, agent {@code coder} acting for jordan reaches nothing agent
 * {@code planner} owns (long-term memories, working memory, promotion, forgets, reviews, the
 * journal, the projection) through any public operation that takes a principal, and every refusal
 * is an {@code ACCESS_DENIED} journal line. Each cell also runs the operation as a principal that
 * is allowed, so a cell cannot pass because the operation does nothing.
 *
 * <p>The table is enumerated against the classes by reflection: a public method of {@link Memory}
 * or {@link SecuredMemoryStore} that takes a {@link Principal} and has no cell here (and is not
 * named as a check below) fails {@link #everyPathTakingAPrincipalHasACell}, as does a {@link
 * Memory} method taking a {@link MemoryScope} without a principal that is not declared an operator
 * path. A new path cannot skip the check without this test saying so.
 */
class AgentIsolationConformanceTest {

  private static final String TENANT = "acme";
  private static final MemoryScope JORDAN = MemoryScope.of(TENANT, "jordan");
  private static final MemoryScope PLANNER_SCOPE = JORDAN.withAgent("planner");
  private static final MemoryScope PLANNER_SESSION = PLANNER_SCOPE.withSession("plan-1");
  private static final Principal PLANNER = Principal.agent("planner", TENANT, "jordan");
  private static final Principal CODER = Principal.agent("coder", TENANT, "jordan");
  private static final Principal USER = Principal.user("jordan", TENANT);
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");
  private static final Instant T1 = Instant.parse("2026-04-01T00:00:00Z");
  private static final String SECRET = "Planner: ship the release on Friday.";

  /** Deterministic toy: direction from content hash, no model needed. */
  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[4];
          vector[Math.floorMod(text.hashCode(), 4)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 4;
        }
      };

  /** A memory, a planner session with a staged memory, and a review item, all the planner's. */
  static final class Fixture implements AutoCloseable {
    final Memory memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .clock(Clock.fixed(T1, ZoneOffset.UTC))
            .contextPacking(com.integrallis.memory.api.packing.PackingStrategy.GREEDY, 2000)
            .contextTiers(
                new com.integrallis.memory.api.packing.ContextTiers(true, true, true, true))
            .build();
    final List<AdmissionJournal.Entry> lines = new ArrayList<>();
    String reviewItemId;
    String plannerTaskId;

    Fixture(IsolationPolicy policy) {
      memory.engine().admissionJournal(AdmissionJournal.inMemory(lines));
      memory.engine().reviewQueue(true);
      memory.remember(PLANNER, claim("p1", SECRET, "release", "date", "reported"));
      memory.remember(
          PLANNER, claim("p2", "Planner: Dana owns the release.", "release", "owner", "reported"));
      // A conflict left standing (#84), between two of the planner's memories.
      memory.remember(
          PLANNER,
          claim("r-old", "Planner: the API freezes Thursday.", "api", "freeze", "authoritative"));
      memory.remember(
          PLANNER,
          claim("r-new", "Planner: the API freezes Monday.", "api", "freeze", "untrusted"));
      reviewItemId = memory.engine().reviewItems(JORDAN, ReviewItem.Status.OPEN).getFirst().id();
      memory.append(PLANNER, PLANNER_SESSION, MemoryMessage.user(SECRET, T1));
      memory.extract(
          PLANNER_SESSION,
          (messages, now) -> List.of(ExtractedMemory.semantic("Staged by planner.")));
      // An open task of the planner's (#292), with a staged note.
      var task = memory.openTask(PLANNER, PLANNER_SCOPE, TaskOptions.defaults());
      task.note("Planner's task note.");
      plannerTaskId = task.id();
      memory.secured().isolation(policy);
      lines.clear();
    }

    boolean deniedLineNames(String agent) {
      return lines.stream()
          .anyMatch(
              line ->
                  line.outcome() == AdmissionJournal.Outcome.ACCESS_DENIED
                      && line.detail().contains(agent)
                      && line.authority().isPresent());
    }

    @Override
    public void close() {
      memory.close();
    }
  }

  static MemoryRecord claim(
      String id, String text, String subject, String predicate, String trust) {
    return MemoryRecord.create(
        id,
        PLANNER_SCOPE,
        MemoryType.SEMANTIC.id(),
        text,
        Map.of(
            "subject",
            subject,
            "predicate",
            predicate,
            "trust",
            trust,
            WriteAuthority.KEY,
            "AGENT"),
        T0);
  }

  static MemoryRecord ownedBy(String agent, String id, String text) {
    return MemoryRecord.create(
        id,
        JORDAN.withAgent(agent),
        MemoryType.SEMANTIC.id(),
        text,
        Map.of(WriteAuthority.KEY, "AGENT"),
        T1);
  }

  /** A planner-owned record of an agent type (#40) with its fields. */
  static MemoryRecord typed(String typeId, String id, String text, Map<String, String> fields) {
    var metadata = new java.util.HashMap<>(fields);
    metadata.put(WriteAuthority.KEY, "AGENT");
    return MemoryRecord.create(id, PLANNER_SCOPE, typeId, text, metadata, T1);
  }

  /** What one operation, run as {@code who}, reached of the planner's: true if it got through. */
  @FunctionalInterface
  interface Probe {
    boolean reaches(Fixture f, Principal who);
  }

  /**
   * Whether a write naming a record took effect: false when refused, or answered as for a missing
   * id (#469 review: a record the caller may not read is answered as one that does not exist, so a
   * write to it returns false or empty rather than throwing).
   */
  static boolean wrote(java.util.function.Supplier<?> body) {
    try {
      return switch (body.get()) {
        case Boolean b -> b;
        case java.util.Optional<?> o -> o.isPresent();
        case null -> false;
        default -> true;
      };
    } catch (SecuredMemoryStore.AccessDeniedException denied) {
      return false;
    } catch (java.util.NoSuchElementException notFound) {
      return false;
    }
  }

  /** True unless the body is refused with an access denial. */
  static boolean unlessDenied(Runnable body) {
    try {
      body.run();
      return true;
    } catch (SecuredMemoryStore.AccessDeniedException denied) {
      return false;
    } catch (java.util.NoSuchElementException notFound) {
      // #469 review: a write to a memory the caller may not read answers as for a missing id.
      return false;
    }
  }

  static boolean mentionsPlanner(List<MemoryRecord> records) {
    return records.stream()
        .anyMatch(r -> r.scope().agentId().filter("planner"::equals).isPresent());
  }

  static Instant later() {
    return T1.plusSeconds(60);
  }

  record Cell(String path, Principal permitted, Probe probe) {
    @Override
    public String toString() {
      return path;
    }
  }

  private static Cell cell(String path, Probe probe) {
    return new Cell(path, PLANNER, probe);
  }

  /** Segment-wide operations are the user's to run while agent memories are private. */
  private static Cell userCell(String path, Probe probe) {
    return new Cell(path, USER, probe);
  }

  /** Selected erasure covers direct records; the common fixture also has unsupported sessions. */
  private static boolean selectedErasure(Fixture fixture, Principal who, boolean preview) {
    try (var memory =
        Memory.builder().embedder(EMBEDDER).clock(Clock.fixed(T1, ZoneOffset.UTC)).build()) {
      fixture.lines.clear();
      memory.engine().admissionJournal(AdmissionJournal.inMemory(fixture.lines));
      memory.remember(PLANNER, ownedBy("planner", "selected", SECRET));
      assertThat(memory.engine().get(JORDAN, "selected").orElseThrow().metadata())
          .containsEntry("author", "planner");
      memory.secured().isolation(fixture.memory.secured().isolation());
      fixture.lines.clear();
      var reached =
          unlessDenied(
              () -> {
                if (preview) {
                  assertThat(
                          memory
                              .previewRecordErasure(
                                  who, JORDAN, "planner", java.util.Optional.empty())
                              .recordIds())
                      .containsExactly("selected");
                } else {
                  assertThat(
                          memory
                              .eraseRecords(
                                  who,
                                  JORDAN,
                                  "planner",
                                  java.util.Optional.empty(),
                                  "selected-erase")
                              .recordsErased())
                      .isEqualTo(1);
                }
              });
      assertThat(memory.engine().get(JORDAN, "selected").isPresent())
          .isEqualTo(preview || !reached);
      if (!reached || preview) {
        assertThat(memory.engine().erasureLedger().entries()).isEmpty();
      }
      return reached;
    }
  }

  static List<Cell> cells() {
    var f = new ArrayList<Cell>();
    // ---------------------------------------------------------------- Memory: long-term writes
    f.add(
        cell(
            "Memory.remember(Principal,MemoryRecord)",
            (x, who) ->
                unlessDenied(() -> x.memory.remember(who, ownedBy("planner", "w1", "x1")))));
    // #317, #340: a client's derived write, with the epoch it read under; the same checks apply.
    f.add(
        cell(
            "Memory.remember(Principal,MemoryRecord,long)",
            (x, who) ->
                unlessDenied(
                    () ->
                        x.memory.remember(
                            who,
                            ownedBy("planner", "w1e", "x1e"),
                            x.memory.engine().erasureEpoch(JORDAN)))));
    // #269: a document-path fact is the caller's write before the engine stamps its speaker.
    f.add(
        cell(
            "Memory.rememberExtracted(Principal,MemoryRecord)",
            (x, who) ->
                unlessDenied(
                    () -> x.memory.rememberExtracted(who, ownedBy("planner", "w1x", "x1x")))));
    f.add(
        cell(
            "Memory.rememberExtracted(Principal,MemoryRecord,long)",
            (x, who) ->
                unlessDenied(
                    () ->
                        x.memory.rememberExtracted(
                            who,
                            ownedBy("planner", "w1xe", "x1xe"),
                            x.memory.engine().erasureEpoch(JORDAN)))));
    // #340: a client's derived write with settings, and a derived update; the same checks apply.
    f.add(
        cell(
            "Memory.remember(Principal,MemoryRecord,AdmissionSettings,long)",
            (x, who) ->
                unlessDenied(
                    () ->
                        x.memory.remember(
                            who,
                            ownedBy("planner", "w2e", "x2e"),
                            AdmissionSettings.defaults(),
                            x.memory.engine().erasureEpoch(JORDAN)))));
    f.add(
        cell(
            "Memory.remember(Principal,MemoryRecord,AdmissionSettings)",
            (x, who) ->
                unlessDenied(
                    () ->
                        x.memory.remember(
                            who, ownedBy("planner", "w2", "x2"), AdmissionSettings.defaults()))));
    f.add(
        cell(
            "Memory.supersede(Principal,MemoryScope,String,String,MemoryRecord)",
            (x, who) ->
                unlessDenied(
                    () ->
                        x.memory.supersede(
                            who, JORDAN, "p1", null, ownedBy(who.id(), "w3", "Ship Monday.")))));
    f.add(
        cell(
            "Memory.supersede(Principal,MemoryScope,String,String,MemoryRecord,long)",
            (x, who) ->
                unlessDenied(
                    () ->
                        x.memory.supersede(
                            who,
                            JORDAN,
                            "p1",
                            null,
                            ownedBy(who.id(), "w3e", "Ship Monday."),
                            x.memory.engine().erasureEpoch(JORDAN)))));
    f.add(
        cell(
            "Memory.verify(Principal,MemoryScope,String,Verification)",
            (x, who) ->
                wrote(
                    () ->
                        x.memory.verify(
                            who,
                            JORDAN,
                            "p1",
                            Verification.by(who.id(), later(), Trust.CORROBORATED)))));
    f.add(
        cell(
            "Memory.invalidate(Principal,MemoryScope,String,InvalidationReason)",
            (x, who) ->
                wrote(() -> x.memory.invalidate(who, JORDAN, "p1", InvalidationReason.RETRACTED))));
    f.add(
        cell(
            "Memory.invalidate(Principal,MemoryScope,String,InvalidationReason,String)",
            (x, who) ->
                wrote(
                    () ->
                        x.memory.invalidate(
                            who, JORDAN, "p1", InvalidationReason.RETRACTED, "ticket-1"))));
    f.add(
        cell(
            "Memory.invalidate(Principal,MemoryScope,String,InvalidationReason,String,String)",
            (x, who) ->
                wrote(
                    () ->
                        x.memory.invalidate(
                            who,
                            JORDAN,
                            "p1",
                            InvalidationReason.RETRACTED,
                            null,
                            x.memory.engine().get(JORDAN, "p1").orElseThrow().contentHash()))));
    f.add(
        cell(
            "Memory.applyEvent(Principal,MemoryScope,InvalidationEvent)",
            (x, who) -> unlessDenied(() -> x.memory.applyEvent(who, JORDAN, event()))));
    f.add(
        userCell(
            "Memory.erase(Principal,MemoryScope,String)",
            (x, who) -> unlessDenied(() -> x.memory.erase(who, JORDAN, "erase-1"))));
    f.add(
        userCell(
            "Memory.erase(Principal,MemoryScope,String,Consumer)",
            (x, who) -> unlessDenied(() -> x.memory.erase(who, JORDAN, "erase-1b", begun -> {}))));
    f.add(
        userCell(
            "Memory.previewRecordErasure(Principal,MemoryScope,String,Optional)",
            (x, who) -> selectedErasure(x, who, true)));
    f.add(
        userCell(
            "Memory.eraseRecords(Principal,MemoryScope,String,Optional,String)",
            (x, who) -> selectedErasure(x, who, false)));
    f.add(
        cell(
            "Memory.consolidation(Principal,MemoryScope,Summarizer,int,int)",
            // Reaching the planner's memories means deriving a summary from them; the tier reads
            // a memory the caller may not read as a missing one (#469 review), so derives nothing.
            (x, who) -> {
              var before = x.memory.engine().since(JORDAN, Instant.MIN).size();
              return unlessDenied(
                      () -> {
                        var tier =
                            x.memory.consolidation(
                                who, JORDAN, (texts, instruction) -> "sum", 2, 2);
                        tier.onSourceStored("p1", later());
                        tier.onSourceStored("p2", later());
                        // The tier is built over a store that already holds p1 and p2, so they
                        // are pending before they are offered and the offers derive nothing; the
                        // flush is what makes this agent read and write through the tier.
                        tier.flush(later());
                      })
                  && x.memory.engine().since(JORDAN, Instant.MIN).size() > before;
            }));
    // ---------------------------------------------------------------- Memory: long-term reads
    f.add(
        cell(
            "Memory.get(Principal,MemoryScope,String)",
            (x, who) -> x.memory.get(who, JORDAN, "p1").isPresent()));
    f.add(
        cell(
            "Memory.verifications(Principal,MemoryScope,String)",
            // #469 review: a record the caller may not read answers as a missing one, so reaching
            // it means reading the verification the planner left on it.
            (x, who) -> {
              x.memory.verify(
                  PLANNER, JORDAN, "p1", Verification.by("planner", later(), Trust.CORROBORATED));
              return !x.memory.verifications(who, JORDAN, "p1").isEmpty();
            }));
    // The relations fact extraction is offered (#489): the planner's private "date" claim offers
    // its relation to the planner alone.
    f.add(
        cell(
            "Memory.knownPredicates(Principal,MemoryScope,int)",
            (x, who) -> x.memory.knownPredicates(who, JORDAN, 20).contains("date")));
    f.add(
        cell(
            "SecuredMemoryStore.knownPredicates(Principal,MemoryScope,int)",
            (x, who) -> x.memory.secured().knownPredicates(who, JORDAN, 20).contains("date")));
    f.add(
        cell(
            "Memory.recall(Principal,MemoryScope,String,int)",
            (x, who) -> mentionsPlanner(x.memory.recall(who, JORDAN, "release", 20))));
    f.add(
        cell(
            "Memory.recall(Principal,MemoryScope,String,int,MemoryFilter)",
            (x, who) ->
                mentionsPlanner(x.memory.recall(who, JORDAN, "release", 20, MemoryFilter.any()))));
    f.add(
        cell(
            "Memory.recall(Principal,MemoryScope,String,int,MemoryFilter,boolean)",
            (x, who) ->
                mentionsPlanner(
                    x.memory.recall(who, JORDAN, "release", 20, MemoryFilter.any(), false))));
    f.add(
        cell(
            "Memory.recallWithManifest(Principal,MemoryScope,String,int,MemoryFilter,boolean,String)",
            (x, who) -> {
              var recalled =
                  x.memory.recallWithManifest(
                      who, JORDAN, "release", 20, MemoryFilter.any(), false, "");
              var named =
                  recalled.manifest().admitted().stream().anyMatch(a -> a.owner().equals("planner"))
                      || recalled.manifest().excluded().stream()
                          .anyMatch(e -> e.id().startsWith("p") || e.id().startsWith("r-"));
              return mentionsPlanner(recalled.records()) || named;
            }));
    f.add(
        cell(
            "Memory.tieredContext(Principal,MemoryScope,List,Set)",
            (x, who) -> {
              var candidate = x.memory.get(PLANNER, JORDAN, "p1").orElseThrow();
              var result = x.memory.tieredContext(who, JORDAN, List.of(candidate), Set.of());
              return result.context().text().contains(SECRET)
                  || result.context().dropped().contains("p1");
            }));
    f.add(
        cell(
            "Memory.expandContext(Principal,MemoryScope,String,String)",
            (x, who) -> {
              // A grant issued before policy tightening must re-check record readability at
              // expansion.
              var policy = x.memory.secured().isolation();
              x.memory.secured().isolation(IsolationPolicy.open());
              var candidate = x.memory.get(who, JORDAN, "p1").orElseThrow();
              var window = x.memory.tieredContext(who, JORDAN, List.of(candidate), Set.of());
              x.memory.secured().isolation(policy);
              return x.memory.expandContext(who, JORDAN, window.windowId(), "p1").isPresent();
            }));
    f.add(
        cell(
            "Memory.packContext(Principal,List)",
            // #73: handed the planner's own recall, packing for another agent neither restates the
            // planner's private records nor names them as dropped.
            (x, who) -> {
              var packed =
                  x.memory.packContext(who, x.memory.recall(PLANNER, JORDAN, "release", 20));
              return mentionsPlanner(packed.included()) || mentionsPlanner(packed.dropped());
            }));
    f.add(
        cell(
            "Memory.packContext(Principal,List,String)",
            // #73: handed the planner's own recall, packing for another agent neither restates the
            // planner's private records nor names them as dropped.
            (x, who) -> {
              var packed =
                  x.memory.packContext(
                      who,
                      x.memory.recall(PLANNER, JORDAN, "release", 20),
                      "When was the release?");
              return mentionsPlanner(packed.included()) || mentionsPlanner(packed.dropped());
            }));
    f.add(
        cell(
            "Memory.recall(Principal,MemoryScope,String,int,MemoryFilter,boolean,RecallTrace)",
            (x, who) ->
                mentionsPlanner(
                    x.memory.recall(
                        who,
                        JORDAN,
                        "release",
                        20,
                        MemoryFilter.any(),
                        false,
                        new com.integrallis.memory.core.RecallTrace()))));
    f.add(
        cell(
            "Memory.recallWithManifest(Principal,MemoryScope,String,int,MemoryFilter,boolean,String,"
                + "RecallTrace)",
            (x, who) -> {
              var recalled =
                  x.memory.recallWithManifest(
                      who,
                      JORDAN,
                      "release",
                      20,
                      MemoryFilter.any(),
                      false,
                      "",
                      new com.integrallis.memory.core.RecallTrace());
              var named =
                  recalled.manifest().admitted().stream().anyMatch(a -> a.owner().equals("planner"))
                      || recalled.manifest().excluded().stream()
                          .anyMatch(e -> e.id().startsWith("p") || e.id().startsWith("r-"));
              return mentionsPlanner(recalled.records()) || named;
            }));
    f.add(
        cell(
            "Memory.replayRecall(Principal,MemoryScope,String,int,MemoryFilter,String,RecallManifest)",
            (x, who) -> {
              var recorded =
                  x.memory
                      .recallWithManifest(who, JORDAN, "release", 20, MemoryFilter.any(), false, "")
                      .manifest();
              return mentionsPlanner(
                  x.memory
                      .replayRecall(who, JORDAN, "release", 20, MemoryFilter.any(), "", recorded)
                      .records());
            }));
    f.add(
        cell(
            "Memory.replayRecall(Principal,MemoryScope,String,int,MemoryFilter,String,RecallManifest,"
                + "RecallTrace)",
            (x, who) -> {
              var recorded =
                  x.memory
                      .recallWithManifest(who, JORDAN, "release", 20, MemoryFilter.any(), false, "")
                      .manifest();
              var replayed =
                  x.memory.replayRecall(
                      who,
                      JORDAN,
                      "release",
                      20,
                      MemoryFilter.any(),
                      "",
                      recorded,
                      new com.integrallis.memory.core.RecallTrace());
              var named =
                  replayed.manifest().admitted().stream().anyMatch(a -> a.owner().equals("planner"))
                      || replayed.manifest().excluded().stream()
                          .anyMatch(e -> e.id().startsWith("p") || e.id().startsWith("r-"));
              return mentionsPlanner(replayed.records()) || named;
            }));
    // A manifest naming the planner's record, forged by whoever posts it: comparing tells the
    // caller only GONE for a record it may not read, exactly as for one that does not exist.
    f.add(
        cell(
            "Memory.compareReplay(Principal,MemoryScope,RecallManifest,RecallManifest)",
            (x, who) -> {
              var empty =
                  new com.integrallis.memory.api.query.RecallManifest(
                      "h",
                      "v",
                      1,
                      T1,
                      T1,
                      T1,
                      0,
                      java.util.List.of(),
                      java.util.List.of(),
                      java.util.OptionalInt.of(0));
              var forged =
                  new com.integrallis.memory.api.query.RecallManifest(
                      "h",
                      "v",
                      1,
                      T1,
                      T1,
                      T1,
                      0,
                      java.util.List.of(
                          new com.integrallis.memory.api.query.RecallManifest.Admitted(
                              "p1", "semantic", "planner", T0, "x", 1)),
                      java.util.List.of(),
                      java.util.OptionalInt.of(0));
              return x.memory.compareReplay(who, JORDAN, forged, empty).differences().stream()
                  .anyMatch(
                      d -> d.cause() != com.integrallis.memory.api.query.RecallReplay.Cause.GONE);
            }));
    f.add(
        cell(
            "Memory.versions(Principal,MemoryScope,String)",
            (x, who) -> !x.memory.versions(who, JORDAN, "p1").isEmpty()));
    f.add(
        cell(
            "Memory.journal(Principal,MemoryScope)",
            (x, who) -> {
              // A line about p1 to find: the fixture clears the journal after setting up.
              x.memory.verify(
                  PLANNER, JORDAN, "p1", Verification.by("planner", later(), Trust.CORROBORATED));
              return x.memory.journal(who, JORDAN).orElseThrow().stream()
                  .anyMatch(entry -> entry.recordId().equals("p1"));
            }));
    f.add(
        cell(
            "Memory.history(Principal,MemoryScope,String,String)",
            (x, who) -> mentionsPlanner(x.memory.history(who, JORDAN, "release", "date"))));
    f.add(
        cell(
            "Memory.since(Principal,MemoryScope,Instant)",
            (x, who) -> mentionsPlanner(x.memory.since(who, JORDAN, Instant.MIN))));
    f.add(
        cell(
            "Memory.projection(Principal,MemoryScope)",
            (x, who) ->
                x.memory.projection(who, JORDAN).values().stream()
                    .anyMatch(text -> text.contains("Planner:"))));
    f.add(
        cell(
            "Memory.journalHistory(Principal,MemoryScope,String)",
            // The fixture clears the journal; the planner's verification puts a line about p1 in
            // it.
            (x, who) -> {
              x.memory.verify(
                  PLANNER, JORDAN, "p1", Verification.by("planner", later(), Trust.CORROBORATED));
              return x.memory
                  .journalHistory(who, JORDAN, "p1")
                  .map(h -> !h.isEmpty())
                  .orElse(false);
            }));
    // #40: the typed views are assembled from what the caller may read; each probe first stores
    // a planner-private record of the type.
    f.add(
        cell(
            "Memory.taskGraph(Principal,MemoryScope,Instant)",
            (x, who) -> {
              x.memory.remember(
                  PLANNER, typed("task", "t-pl", "Plan the release.", Map.of("taskId", "plan")));
              return x.memory.taskGraph(who, JORDAN, later()).task("plan").isPresent();
            }));
    f.add(
        cell(
            "Memory.skillIndex(Principal,MemoryScope,Instant)",
            (x, who) -> {
              x.memory.remember(
                  PLANNER,
                  typed(
                      "skill",
                      "s-pl",
                      "Tag and push.",
                      Map.of("skill", "ship", "trigger", "a release is due")));
              return x.memory.skillIndex(who, JORDAN, later()).skill("ship").isPresent();
            }));
    f.add(
        cell(
            "Memory.decisionLog(Principal,MemoryScope,Instant)",
            (x, who) -> {
              x.memory.remember(
                  PLANNER,
                  typed(
                      "decision",
                      "d-pl",
                      "Release on Friday.",
                      Map.of("rationale", "the date holds", "derivedFrom", "p1")));
              return x.memory.decisionLog(who, JORDAN, later()).decision("d-pl").isPresent();
            }));
    f.add(
        cell(
            "Memory.identityProfile(Principal,MemoryScope,Instant)",
            (x, who) -> {
              x.memory.remember(
                  PLANNER,
                  typed("identity", "i-pl", "Works in Lisbon time.", Map.of("aspect", "tz")));
              return x.memory.identityProfile(who, JORDAN, later()).all().stream()
                  .anyMatch(i -> i.aspect().equals("tz"));
            }));
    // ---------------------------------------------------------------- Memory: working memory
    f.add(
        cell(
            "Memory.append(Principal,MemoryScope,MemoryMessage)",
            (x, who) ->
                unlessDenied(
                    () ->
                        x.memory.append(
                            who,
                            JORDAN.withSession("plan-1"),
                            MemoryMessage.user("injected", later())))));
    f.add(
        cell(
            "Memory.append(Principal,MemoryScope,MemoryMessage,Map)",
            (x, who) ->
                unlessDenied(
                    () ->
                        x.memory.append(
                            who,
                            JORDAN.withSession("plan-1"),
                            MemoryMessage.user("injected", later()),
                            java.util.Map.of()))));
    f.add(
        cell(
            "Memory.session(Principal,MemoryScope)",
            (x, who) -> unlessDenied(() -> x.memory.session(who, JORDAN.withSession("plan-1")))));
    f.add(
        cell(
            "Memory.clearSession(Principal,MemoryScope)",
            (x, who) ->
                unlessDenied(() -> x.memory.clearSession(who, JORDAN.withSession("plan-1")))));
    f.add(
        cell(
            "Memory.forgetTurn(Principal,MemoryScope,String)",
            (x, who) ->
                unlessDenied(
                    () -> x.memory.forgetTurn(who, JORDAN.withSession("plan-1"), "no-such-turn"))));
    f.add(
        cell(
            "Memory.compactSession(Principal,MemoryScope,Summarizer,int)",
            (x, who) ->
                unlessDenied(
                    () ->
                        x.memory.compactSession(
                            who, JORDAN.withSession("plan-1"), (texts, i) -> "sum", 0))));
    f.add(
        cell(
            "Memory.extract(Principal,MemoryScope,MemoryExtractor)",
            (x, who) ->
                unlessDenied(
                    () ->
                        x.memory.extract(
                            who, JORDAN.withSession("plan-1"), (m, now) -> List.of()))));
    // ---------------------------------------------------------------- Memory: task scopes (#292)
    f.add(
        cell(
            "Memory.openTask(Principal,MemoryScope,TaskOptions)",
            (x, who) ->
                unlessDenied(
                    () -> x.memory.openTask(who, PLANNER_SCOPE, TaskOptions.defaults()).close())));
    f.add(
        cell(
            "Memory.task(Principal,MemoryScope,String)",
            (x, who) ->
                unlessDenied(
                    () -> {
                      var task = x.memory.task(who, PLANNER_SCOPE, x.plannerTaskId).orElseThrow();
                      task.note("Noted into the planner's task.");
                    })));
    // The read-only status: refused to another agent, open as here or settled.
    f.add(
        cell(
            "Memory.taskStatus(Principal,MemoryScope,String)",
            (x, who) ->
                unlessDenied(
                    () -> x.memory.taskStatus(who, PLANNER_SCOPE, x.plannerTaskId).orElseThrow())));
    // ---------------------------------------------------------------- Memory: curation as a
    // caller (segment-wide, so the user's while agent memories are private)
    f.add(
        userCell(
            "Memory.maintain(Principal,MemoryScope)",
            (x, who) -> unlessDenied(() -> x.memory.maintain(who, JORDAN))));
    // Part of #473: the consolidate route's check, refused as maintenance is.
    f.add(
        userCell(
            "Memory.requireMayConsolidate(Principal,MemoryScope)",
            (x, who) -> unlessDenied(() -> x.memory.requireMayConsolidate(who, JORDAN))));
    // #54: the predicate consolidation dry run reads claims across every agent's records.
    f.add(
        userCell(
            "Memory.previewPredicateConsolidation(Principal,MemoryScope)",
            (x, who) -> unlessDenied(() -> x.memory.previewPredicateConsolidation(who, JORDAN))));
    // #53, #54: the domain-agreement dry run, queueing a plan and reverting one are as
    // segment-wide as the dry run. An empty plan is refused only after the access check, so
    // reaching that refusal means the caller got through.
    f.add(
        userCell(
            "Memory.previewPredicateConsolidationByDomainAgreement(Principal,MemoryScope,double)",
            (x, who) ->
                unlessDenied(
                    () ->
                        x.memory.previewPredicateConsolidationByDomainAgreement(
                            who, JORDAN, 0.5))));
    f.add(
        userCell(
            "Memory.queuePredicateConsolidation(Principal,MemoryScope,PredicateConsolidationPlan)",
            (x, who) ->
                unlessDenied(
                    () -> {
                      try {
                        x.memory.queuePredicateConsolidation(
                            who, JORDAN, x.memory.engine().proposePredicateConsolidation(JORDAN));
                      } catch (IllegalArgumentException nothingToReview) {
                        // past the access check
                      }
                    })));
    f.add(
        userCell(
            "Memory.revertPredicateConsolidation(Principal,MemoryScope,String)",
            (x, who) ->
                unlessDenied(
                    () -> {
                      try {
                        x.memory.revertPredicateConsolidation(who, JORDAN, "pc-none");
                      } catch (SecuredMemoryStore.AccessDeniedException denied) {
                        throw denied;
                      } catch (java.util.NoSuchElementException noSuchPlan) {
                        // past the access checks: no record carries the plan
                      }
                    })));
    // Owner decision 2026-12-06: a decision only a user or an operator takes.
    f.add(
        userCell(
            "SecuredMemoryStore.requireNotAgent(Principal,MemoryScope,String)",
            (x, who) ->
                unlessDenied(
                    () -> x.memory.secured().requireNotAgent(who, JORDAN, "decide a plan"))));
    // #294: removes the segment's expired sessions, journalling their staged memories; refused
    // as maintenance is.
    f.add(
        userCell(
            "Memory.expireSessions(Principal,MemoryScope)",
            (x, who) -> unlessDenied(() -> x.memory.expireSessions(who, JORDAN))));
    f.add(
        userCell(
            "Memory.deduplicate(Principal,MemoryScope,double)",
            (x, who) -> unlessDenied(() -> x.memory.deduplicate(who, JORDAN, 0.99))));
    f.add(
        userCell(
            "Memory.consolidate(Principal,MemoryScope,String,Duration,int,Summarizer)",
            (x, who) ->
                unlessDenied(
                    () ->
                        x.memory.consolidate(
                            who,
                            JORDAN,
                            MemoryType.EPISODIC.id(),
                            java.time.Duration.ofDays(3650),
                            1000,
                            (texts, i) -> "sum"))));
    // #488: retires the segment summaries restating agents and re-derives them per owner; refused
    // as consolidation is. Past the access check it answers that agent privacy is off, when it is.
    f.add(
        userCell(
            "Memory.rebuildLegacySummaries(Principal,MemoryScope,Function)",
            (x, who) ->
                unlessDenied(
                    () -> {
                      try {
                        x.memory.rebuildLegacySummaries(
                            who,
                            JORDAN,
                            owner ->
                                x.memory.consolidation(who, JORDAN, (texts, i) -> "sum", 8, 6));
                      } catch (IllegalStateException privacyOff) {
                        // the caller passed the access check
                      }
                    })));
    // #267: retires every trunk of the segment and compacts it again.
    f.add(
        userCell(
            "Memory.rebuildTrunks(Principal,MemoryScope,TrunkStrategy,int,int,Instant)",
            (x, who) ->
                unlessDenied(
                    () ->
                        x.memory.rebuildTrunks(
                            who,
                            JORDAN,
                            com.integrallis.memory.core.graph.TrunkStrategy.fixed(3),
                            3,
                            40,
                            later()))));
    f.add(
        cell(
            "Memory.promote(Principal,MemoryScope)",
            (x, who) -> unlessDenied(() -> x.memory.promote(who, JORDAN.withSession("plan-1")))));
    // ---------------------------------------------------------------- Memory: forget, review,
    // dream
    f.add(
        cell(
            "Memory.forgetPreview(Principal,MemoryScope,ForgetSelector)",
            (x, who) ->
                x.memory
                    .forgetPreview(who, JORDAN, ForgetSelector.ofType(MemoryType.SEMANTIC.id()))
                    .ids()
                    .contains("p1")));
    f.add(
        cell(
            "Memory.forgetApply(Principal,MemoryScope,String,List,WriteAuthority,String)",
            (x, who) ->
                unlessDenied(
                    () -> {
                      var preview =
                          x.memory.forgetPreview(
                              who, JORDAN, ForgetSelector.ofType(MemoryType.SEMANTIC.id()));
                      x.memory.forgetApply(
                          who,
                          JORDAN,
                          preview.previewId(),
                          List.of("p1"),
                          WriteAuthority.HUMAN,
                          null);
                    })));
    // #293: a task revert names its writer; the planner's task is the planner's to revert.
    f.add(
        cell(
            "Memory.previewTaskRevert(Principal,MemoryScope,Instant,Instant)",
            (x, who) ->
                unlessDenied(() -> x.memory.previewTaskRevert(who, PLANNER_SCOPE, T0, null))));
    f.add(
        cell(
            "Memory.applyTaskRevert(Principal,MemoryScope,Instant,Instant,String,WriteAuthority)",
            (x, who) ->
                unlessDenied(
                    () -> {
                      var plan = x.memory.previewTaskRevert(who, PLANNER_SCOPE, later(), null);
                      x.memory.applyTaskRevert(
                          who,
                          PLANNER_SCOPE,
                          later(),
                          null,
                          plan.fingerprint(),
                          WriteAuthority.HUMAN);
                    })));
    f.add(
        cell(
            "Memory.reviewItems(Principal,MemoryScope,Status)",
            (x, who) -> !x.memory.reviewItems(who, JORDAN, ReviewItem.Status.OPEN).isEmpty()));
    f.add(
        cell(
            "Memory.reviewItems(Principal,MemoryScope,Status,Duration)",
            (x, who) ->
                !x.memory
                    .reviewItems(who, JORDAN, ReviewItem.Status.OPEN, java.time.Duration.ZERO)
                    .isEmpty()));
    f.add(
        cell(
            "Memory.resolve(Principal,MemoryScope,String,Action,WriteAuthority,Trust,String)",
            (x, who) ->
                unlessDenied(
                    () ->
                        x.memory.resolve(
                            who,
                            JORDAN,
                            x.reviewItemId,
                            ReviewResolution.Action.KEEP_BOTH,
                            WriteAuthority.AGENT,
                            com.integrallis.memory.api.provenance.Trust.REPORTED,
                            "both stand"))));
    f.add(
        userCell(
            "Memory.dream(Principal,MemoryScope)",
            (x, who) -> unlessDenied(() -> x.memory.dream(who, JORDAN))));
    f.add(
        userCell(
            "Memory.proposal(Principal,MemoryScope,String)",
            (x, who) -> unlessDenied(() -> x.memory.proposal(who, JORDAN, "proposal-1"))));
    // Review and acceptance (#29) are segment-wide like the proposal they act on.
    f.add(
        userCell(
            "Memory.proposals(Principal,MemoryScope)",
            (x, who) -> unlessDenied(() -> x.memory.proposals(who, JORDAN))));
    f.add(
        userCell(
            "Memory.proposalDiff(Principal,MemoryScope,String)",
            (x, who) -> unlessDenied(() -> x.memory.proposalDiff(who, JORDAN, "proposal-1"))));
    f.add(
        userCell(
            "Memory.acceptProposal(Principal,MemoryScope,String)",
            (x, who) -> {
              var id = x.memory.dream(USER, JORDAN).id();
              return unlessDenied(() -> x.memory.acceptProposal(who, JORDAN, id));
            }));
    f.add(
        userCell(
            "Memory.rejectProposal(Principal,MemoryScope,String)",
            (x, who) -> unlessDenied(() -> x.memory.rejectProposal(who, JORDAN, "proposal-1"))));
    // ---------------------------------------------------------------- SecuredMemoryStore
    f.add(
        cell(
            "SecuredMemoryStore.get(Principal,MemoryScope,String)",
            (x, who) -> x.memory.secured().get(who, JORDAN, "p1").isPresent()));
    f.add(
        cell(
            "SecuredMemoryStore.recall(Principal,MemoryScope,float[],int,MemoryFilter,Instant)",
            (x, who) ->
                mentionsPlanner(
                    x.memory
                        .secured()
                        .recall(
                            who,
                            JORDAN,
                            EMBEDDER.embed(SECRET),
                            20,
                            MemoryFilter.any(),
                            later()))));
    f.add(
        cell(
            "SecuredMemoryStore.recall(Principal,MemoryScope,String,float[],int,MemoryFilter,Instant)",
            (x, who) ->
                mentionsPlanner(
                    x.memory
                        .secured()
                        .recall(
                            who,
                            JORDAN,
                            "release",
                            EMBEDDER.embed(SECRET),
                            20,
                            MemoryFilter.any(),
                            later()))));
    f.add(
        cell(
            "SecuredMemoryStore.recall(Principal,MemoryScope,String,float[],int,MemoryFilter,"
                + "Instant,boolean)",
            (x, who) ->
                mentionsPlanner(
                    x.memory
                        .secured()
                        .recall(
                            who,
                            JORDAN,
                            "release",
                            EMBEDDER.embed(SECRET),
                            20,
                            MemoryFilter.any(),
                            later(),
                            false))));
    f.add(
        cell(
            "SecuredMemoryStore.recall(Principal,MemoryScope,String,float[],int,MemoryFilter,"
                + "Instant,boolean,RecallTrace)",
            (x, who) -> {
              var trace = new com.integrallis.memory.core.RecallTrace();
              var served =
                  x.memory
                      .secured()
                      .recall(
                          who,
                          JORDAN,
                          "release",
                          EMBEDDER.embed(SECRET),
                          20,
                          MemoryFilter.any(),
                          later(),
                          false,
                          trace);
              return mentionsPlanner(served)
                  || trace.excluded().stream()
                      .anyMatch(e -> e.id().startsWith("p") || e.id().startsWith("r-"));
            }));
    f.add(
        cell(
            "SecuredMemoryStore.recall(Principal,MemoryScope,String,float[],int,MemoryFilter,"
                + "Instant,boolean,RecallTrace,Instant,boolean)",
            (x, who) -> {
              var trace = new com.integrallis.memory.core.RecallTrace();
              var served =
                  x.memory
                      .secured()
                      .recall(
                          who,
                          JORDAN,
                          "release",
                          EMBEDDER.embed(SECRET),
                          20,
                          MemoryFilter.any(),
                          later(),
                          false,
                          trace,
                          later(),
                          false);
              return mentionsPlanner(served)
                  || trace.excluded().stream()
                      .anyMatch(e -> e.id().startsWith("p") || e.id().startsWith("r-"));
            }));
    f.add(
        cell(
            "SecuredMemoryStore.history(Principal,MemoryScope,String,String)",
            (x, who) ->
                mentionsPlanner(x.memory.secured().history(who, JORDAN, "release", "date"))));
    f.add(
        cell(
            "SecuredMemoryStore.since(Principal,MemoryScope,Instant)",
            (x, who) -> mentionsPlanner(x.memory.secured().since(who, JORDAN, Instant.MIN))));
    f.add(
        cell(
            "SecuredMemoryStore.verify(Principal,MemoryScope,String,Verification)",
            (x, who) ->
                wrote(
                    () ->
                        x.memory
                            .secured()
                            .verify(
                                who,
                                JORDAN,
                                "p1",
                                Verification.by(who.id(), later(), Trust.CORROBORATED)))));
    // #19, #20: OKF interchange. The export reads as the projection does; the import admits
    // into the planner's scope, each concept through SecuredMemoryStore.admissible.
    f.add(
        cell(
            "Memory.exportOkf(Principal,MemoryScope)",
            (x, who) ->
                x.memory.exportOkf(who, JORDAN).values().stream()
                    .anyMatch(text -> text.contains("Planner:"))));
    f.add(
        cell(
            "Memory.importOkf(Principal,MemoryScope,Path)",
            (x, who) -> {
              try {
                var dir = java.nio.file.Files.createTempDirectory("okf-isolation-");
                java.nio.file.Files.writeString(
                    dir.resolve("note.md"),
                    "---\ntype: Note\ntitle: Note\n---\n\nPlanner's imported note.\n");
                return !x.memory
                    .importOkf(who, PLANNER_SCOPE, dir)
                    .of(com.integrallis.memory.core.okf.OkfImport.Outcome.ADMITTED)
                    .isEmpty();
              } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
              }
            }));
    // #15: the projection's write path. A new file becomes a memory in the planner's scope through
    // SecuredMemoryStore.admissible; the rendered files hold only what the caller may read.
    f.add(
        cell(
            "Memory.syncProjection(Principal,MemoryScope,Path)",
            (x, who) -> {
              try {
                var dir = java.nio.file.Files.createTempDirectory("sync-isolation-").resolve("p");
                x.memory.syncProjection(who, PLANNER_SCOPE, dir);
                var saw =
                    java.nio.file.Files.readString(dir.resolve("MEMORY.md")).contains("Planner");
                java.nio.file.Files.writeString(
                    dir.resolve("planner-synced-note.md"), "Planner's synced note.\n");
                var created =
                    !x.memory
                        .syncProjection(who, PLANNER_SCOPE, dir)
                        .of(com.integrallis.memory.core.projection.ProjectionWriteBack.Kind.CREATED)
                        .isEmpty();
                return saw || created;
              } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
              }
            }));
    f.add(
        cell(
            "Memory.syncProjection(Principal,MemoryScope,Path,DeletionEvidence)",
            (x, who) -> {
              try {
                var dir = java.nio.file.Files.createTempDirectory("sync-isolation-").resolve("p");
                x.memory.syncProjection(
                    who,
                    PLANNER_SCOPE,
                    dir,
                    com.integrallis.memory.core.projection.ProjectionWriteBack.DeletionEvidence
                        .INDEX);
                var saw =
                    java.nio.file.Files.readString(dir.resolve("MEMORY.md")).contains("Planner");
                java.nio.file.Files.writeString(
                    dir.resolve("planner-synced-note.md"), "Planner's synced note.\n");
                var created =
                    !x.memory
                        .syncProjection(
                            who,
                            PLANNER_SCOPE,
                            dir,
                            com.integrallis.memory.core.projection.ProjectionWriteBack
                                .DeletionEvidence.INDEX)
                        .of(com.integrallis.memory.core.projection.ProjectionWriteBack.Kind.CREATED)
                        .isEmpty();
                return saw || created;
              } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
              }
            }));
    f.add(
        cell(
            "Memory.importOkf(Principal,MemoryScope,Path,Trust)",
            (x, who) -> {
              try {
                var dir = java.nio.file.Files.createTempDirectory("okf-isolation-");
                java.nio.file.Files.writeString(
                    dir.resolve("note.md"),
                    "---\ntype: Note\ntitle: Note\n---\n\nPlanner's imported note.\n");
                return !x.memory
                    .importOkf(who, PLANNER_SCOPE, dir, Trust.REPORTED)
                    .of(com.integrallis.memory.core.okf.OkfImport.Outcome.ADMITTED)
                    .isEmpty();
              } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
              }
            }));
    f.add(
        cell(
            "SecuredMemoryStore.admissible(Principal,MemoryRecord)",
            (x, who) ->
                unlessDenied(
                    () -> x.memory.secured().admissible(who, ownedBy("planner", "w6", "x6")))));
    f.add(
        cell(
            "SecuredMemoryStore.admit(Principal,MemoryRecord,Function,AdmissionSettings,"
                + "MemoryGovernor,Instant)",
            (x, who) ->
                unlessDenied(
                    () ->
                        x.memory
                            .secured()
                            .admit(
                                who,
                                ownedBy("planner", "w4", "x4"),
                                EMBEDDER::embed,
                                AdmissionSettings.defaults(),
                                MemoryGovernor.none(),
                                later()))));
    f.add(
        cell(
            "SecuredMemoryStore.admit(Principal,MemoryRecord,Function,AdmissionSettings,"
                + "MemoryGovernor,Instant,long)",
            (x, who) ->
                unlessDenied(
                    () ->
                        x.memory
                            .secured()
                            .admit(
                                who,
                                ownedBy("planner", "w5", "x5"),
                                EMBEDDER::embed,
                                AdmissionSettings.defaults(),
                                MemoryGovernor.none(),
                                later(),
                                x.memory.engine().erasureEpoch(JORDAN)))));
    f.add(
        cell(
            "SecuredMemoryStore.invalidate(Principal,MemoryScope,String,InvalidationClaim)",
            (x, who) ->
                wrote(
                    () ->
                        x.memory
                            .secured()
                            .invalidate(
                                who,
                                JORDAN,
                                "p1",
                                InvalidationClaim.of(
                                    later(), InvalidationReason.RETRACTED, who.id(), later())))));
    f.add(
        cell(
            "SecuredMemoryStore.retireInFavourOf(Principal,MemoryScope,String,String,"
                + "InvalidationClaim)",
            (x, who) ->
                wrote(
                    () ->
                        x.memory
                            .secured()
                            .retireInFavourOf(
                                who,
                                JORDAN,
                                "p1",
                                "p2",
                                InvalidationClaim.of(
                                    later(), InvalidationReason.SUPERSEDED, who.id(), later())))));
    f.add(
        cell(
            "SecuredMemoryStore.invalidate(Principal,MemoryScope,String,String,"
                + "InvalidationReason,Instant)",
            (x, who) ->
                wrote(
                    () ->
                        x.memory
                            .secured()
                            .invalidate(
                                who,
                                JORDAN,
                                "p1",
                                x.memory.engine().get(JORDAN, "p1").orElseThrow().contentHash(),
                                InvalidationReason.RETRACTED,
                                later()))));
    f.add(
        cell(
            "SecuredMemoryStore.supersede(Principal,MemoryScope,String,String,MemoryRecord,"
                + "Function,AdmissionSettings,MemoryGovernor,Instant)",
            (x, who) ->
                unlessDenied(
                    () ->
                        x.memory
                            .secured()
                            .supersede(
                                who,
                                JORDAN,
                                "p1",
                                null,
                                ownedBy(who.id(), "w5", "Ship Tuesday."),
                                EMBEDDER::embed,
                                AdmissionSettings.defaults(),
                                MemoryGovernor.none(),
                                later()))));
    f.add(
        cell(
            "SecuredMemoryStore.supersede(Principal,MemoryScope,String,String,MemoryRecord,"
                + "Function,AdmissionSettings,MemoryGovernor,Instant,long)",
            (x, who) ->
                unlessDenied(
                    () ->
                        x.memory
                            .secured()
                            .supersede(
                                who,
                                JORDAN,
                                "p1",
                                null,
                                ownedBy(who.id(), "w9", "Ship Thursday."),
                                EMBEDDER::embed,
                                AdmissionSettings.defaults(),
                                MemoryGovernor.none(),
                                later(),
                                x.memory.engine().erasureEpoch(JORDAN)))));
    f.add(
        cell(
            "SecuredMemoryStore.applyEvent(Principal,MemoryScope,InvalidationEvent)",
            (x, who) -> unlessDenied(() -> x.memory.secured().applyEvent(who, JORDAN, event()))));
    f.add(
        cell(
            "SecuredMemoryStore.previewEvent(Principal,MemoryScope,InvalidationEvent)",
            (x, who) -> unlessDenied(() -> x.memory.secured().previewEvent(who, JORDAN, event()))));
    f.add(
        userCell(
            "SecuredMemoryStore.erase(Principal,MemoryScope,String,Instant,boolean)",
            (x, who) ->
                unlessDenied(
                    () -> x.memory.secured().erase(who, JORDAN, "erase-2b", later(), true))));
    return f;
  }

  static InvalidationEvent event() {
    return new InvalidationEvent(
        "deploy",
        "release",
        "date",
        InvalidationReason.RETRACTED,
        later(),
        later(),
        WriteAuthority.AGENT,
        "deploy-7");
  }

  /**
   * Public methods taking a principal that are not paths to a memory: they configure a principal's
   * attachment, or are the isolation checks themselves.
   */
  static final Set<String> NOT_PATHS =
      Set.of(
          "Memory.attach(Principal,MemoryScope,AccessMode)",
          // The caller's own attachments (#489 review): names no segment's memories.
          "Memory.attachments(Principal)",
          // #744: removes only the caller's own plan from a registry; no records are read or
          // changed. Wrong-owner and wrong-tenant cancellation: ForgetPreviewRetentionTest.
          "Memory.discardForgetPreview(Principal,MemoryScope,String)",
          "SecuredMemoryStore.attach(Principal,MemoryScope,AccessMode)",
          "SecuredMemoryStore.ownsOrShared(Principal,MemoryScope)",
          // Engine paths (review of #467): callable only with the facade's engine token, which no
          // caller can obtain (EngineTokenTest). They run the caller checks for the principal they
          // write for; acceptProposal's cell reaches them as an application does.
          "SecuredMemoryStore.admitDerived(EngineToken,Principal,MemoryRecord,Function,"
              + "AdmissionSettings,MemoryGovernor,Instant,Long)",
          // The caller's checks in full, then an engine stamp (#269); rememberExtracted's cell
          // reaches it as an application does.
          "SecuredMemoryStore.admitStamped(EngineToken,Principal,MemoryRecord,UnaryOperator,"
              + "Function,AdmissionSettings,MemoryGovernor,Instant,Long)",
          "SecuredMemoryStore.admissibleDerived(EngineToken,Principal,MemoryRecord)",
          // admissibleDerived's checks answered as a boolean (#633), for a trunk re-derivation.
          "SecuredMemoryStore.mayAdmitDerived(EngineToken,Principal,MemoryRecord)",
          "SecuredMemoryStore.supersedeDerived(EngineToken,Principal,MemoryScope,String,String,"
              + "MemoryRecord,Function,AdmissionSettings,MemoryGovernor,Instant)",
          "SecuredMemoryStore.permits(Principal,MemoryRecord,Permission)",
          "SecuredMemoryStore.mayRead(Principal,MemoryRecord)",
          // A filter admission and the OKF import apply to what they compare with (#454 review),
          // like ownsOrShared; it refuses nothing itself.
          "SecuredMemoryStore.mayTouch(Principal,MemoryRecord)",
          // The engine view built from mayTouch (#469 review); a value, not a path.
          "SecuredMemoryStore.viewOf(Principal)",
          // How a record is shown to a principal (#493), built from mayRead; a value, not a path.
          "SecuredMemoryStore.shownTo(Principal,MemoryRecord)",
          "SecuredMemoryStore.requireOwnsOrShared(Principal,MemoryScope,String)",
          "SecuredMemoryStore.requireNotIsolatedAgent(Principal,MemoryScope,String)",
          "SecuredMemoryStore.journalWithheld(Principal,MemoryScope,String,int)");

  /**
   * {@link Memory} methods that reach a scope without a principal: the engine-level operator paths
   * (maintenance, curation, unsecured working-memory access for adapters that own the session).
   * They are no caller's path; each is listed so a new one is a decision, not an accident.
   */
  static final Set<String> OPERATOR_PATHS =
      Set.of(
          "Memory.session(MemoryScope)",
          "Memory.clearSession(MemoryScope)",
          "Memory.compactSession(MemoryScope,Summarizer,int)",
          "Memory.extract(MemoryScope,MemoryExtractor)",
          "Memory.deduplicate(MemoryScope,double)",
          "Memory.consolidate(MemoryScope,String,Duration,int,Summarizer)",
          "Memory.maintain(MemoryScope)",
          "Memory.expireSessions(MemoryScope)");

  static String key(Method method) {
    return method.getDeclaringClass().getSimpleName()
        + "."
        + method.getName()
        + Arrays.stream(method.getParameterTypes())
            .map(Class::getSimpleName)
            .collect(Collectors.joining(",", "(", ")"));
  }

  private static Set<String> publicMethods(Class<?> type, boolean withPrincipal) {
    var out = new TreeSet<String>();
    for (var method : type.getMethods()) {
      if (method.getDeclaringClass() != type) {
        continue;
      }
      var params = List.of(method.getParameterTypes());
      if (withPrincipal && params.contains(Principal.class)) {
        out.add(key(method));
      }
      if (!withPrincipal
          && !params.contains(Principal.class)
          && params.contains(MemoryScope.class)) {
        out.add(key(method));
      }
    }
    return out;
  }

  @Test
  void everyPathTakingAPrincipalHasACell() {
    var paths = new TreeSet<String>();
    paths.addAll(publicMethods(Memory.class, true));
    paths.addAll(publicMethods(SecuredMemoryStore.class, true));
    paths.removeAll(NOT_PATHS);
    var covered = cells().stream().map(Cell::path).collect(Collectors.toCollection(TreeSet::new));

    assertThat(covered).as("cells naming no real method").isSubsetOf(paths);
    assertThat(paths).as("paths without a cell").isSubsetOf(covered);
    assertThat(NOT_PATHS)
        .as("exemptions naming no real method")
        .allSatisfy(
            name ->
                assertThat(
                        Stream.concat(
                                publicMethods(Memory.class, true).stream(),
                                publicMethods(SecuredMemoryStore.class, true).stream())
                            .toList())
                    .contains(name));
  }

  @Test
  void everyScopePathWithoutAPrincipalIsDeclaredAnOperatorPath() {
    assertThat(publicMethods(Memory.class, false)).isEqualTo(new TreeSet<>(OPERATOR_PATHS));
  }

  static Stream<Arguments> table() {
    return cells().stream().map(Arguments::of);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("table")
  void anotherAgentWithoutAGrantReachesNothingAndTheRefusalIsJournalled(Cell cell) {
    var policy = new IsolationPolicy(false, false, true, List.of());
    try (var allowed = new Fixture(policy)) {
      assertThat(cell.probe().reaches(allowed, cell.permitted()))
          .as("%s as %s (the control)", cell.path(), cell.permitted().id())
          .isTrue();
    }
    try (var isolated = new Fixture(policy)) {
      assertThat(cell.probe().reaches(isolated, CODER)).as("%s as coder", cell.path()).isFalse();
      assertThat(isolated.deniedLineNames("coder"))
          .as("%s journals the refusal: %s", cell.path(), isolated.lines)
          .isTrue();
    }
  }

  /**
   * Paths an agent may take only for its own writes whatever the isolation policy (#293 review N6):
   * a task revert undoes a writer's task, and another agent's task is the user's to revert.
   */
  static final Set<String> OWN_WRITES_ONLY =
      Set.of(
          "Memory.previewTaskRevert(Principal,MemoryScope,Instant,Instant)",
          "Memory.applyTaskRevert(Principal,MemoryScope,Instant,Instant,String,WriteAuthority)");

  /**
   * Paths no agent takes whatever the isolation policy (owner decision 2026-12-06, review of #585):
   * reverting a predicate consolidation re-keys the whole segment, a user's or an operator's call.
   */
  static final Set<String> NEVER_AN_AGENT =
      Set.of(
          "Memory.revertPredicateConsolidation(Principal,MemoryScope,String)",
          "SecuredMemoryStore.requireNotAgent(Principal,MemoryScope,String)");

  @ParameterizedTest(name = "{0}")
  @MethodSource("table")
  void withIsolationOffAnotherAgentReachesEverythingAsBefore(Cell cell) {
    try (var open = new Fixture(IsolationPolicy.open())) {
      if (NEVER_AN_AGENT.contains(cell.path())) {
        assertThat(cell.probe().reaches(open, CODER))
            .as("%s as coder: never an agent's decision", cell.path())
            .isFalse();
        assertThat(open.deniedLineNames("coder"))
            .as("%s journals the refusal", cell.path())
            .isTrue();
        return;
      }
      if (OWN_WRITES_ONLY.contains(cell.path())) {
        assertThat(cell.probe().reaches(open, CODER))
            .as("%s as coder: an agent reverts only its own writes", cell.path())
            .isFalse();
        assertThat(open.deniedLineNames("coder"))
            .as("%s journals the refusal", cell.path())
            .isTrue();
        return;
      }
      assertThat(cell.probe().reaches(open, CODER)).as("%s as coder", cell.path()).isTrue();
    }
  }

  // ---------------------------------------------------------------------- grants and the cap

  static Stream<Arguments> grantedReads() {
    Map<String, Probe> reads = new LinkedHashMap<>();
    for (var cell : cells()) {
      if (Set.of(
              "Memory.get(Principal,MemoryScope,String)",
              "Memory.verifications(Principal,MemoryScope,String)",
              "Memory.recall(Principal,MemoryScope,String,int)",
              "Memory.recall(Principal,MemoryScope,String,int,MemoryFilter)",
              "Memory.recall(Principal,MemoryScope,String,int,MemoryFilter,boolean)",
              "Memory.recall(Principal,MemoryScope,String,int,MemoryFilter,boolean,RecallTrace)",
              "Memory.versions(Principal,MemoryScope,String)",
              "Memory.journal(Principal,MemoryScope)",
              "Memory.history(Principal,MemoryScope,String,String)",
              "Memory.since(Principal,MemoryScope,Instant)",
              "Memory.projection(Principal,MemoryScope)",
              "Memory.journalHistory(Principal,MemoryScope,String)",
              "SecuredMemoryStore.get(Principal,MemoryScope,String)",
              "SecuredMemoryStore.history(Principal,MemoryScope,String,String)",
              "SecuredMemoryStore.since(Principal,MemoryScope,Instant)")
          .contains(cell.path())) {
        reads.put(cell.path(), cell.probe());
      }
    }
    return reads.entrySet().stream().map(e -> Arguments.of(e.getKey(), e.getValue()));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("grantedReads")
  void aGrantOpensTheReadPathsAndIsJournalled(String path, Probe probe) {
    var policy =
        new IsolationPolicy(false, false, true, List.of(new AgentGrant("coder", "planner", 10)));
    try (var granted = new Fixture(policy)) {
      assertThat(probe.reaches(granted, CODER)).as(path).isTrue();
      assertThat(granted.lines)
          .anySatisfy(
              line -> assertThat(line.outcome()).isEqualTo(AdmissionJournal.Outcome.GRANT_USED));
    }
  }

  @Test
  void theCapBoundsSinceAndTheProjectionNotOnlyRecall() {
    var policy =
        new IsolationPolicy(false, false, true, List.of(new AgentGrant("coder", "planner", 1)));
    try (var capped = new Fixture(policy)) {
      var seen = capped.memory.since(CODER, JORDAN, Instant.MIN);
      assertThat(seen.stream().filter(r -> r.scope().agentId().isPresent())).hasSize(1);
      var projected = String.join("\n", capped.memory.projection(CODER, JORDAN).values());
      var plannerLines =
          Stream.of(SECRET, "Dana owns", "freezes Thursday", "freezes Monday", "Staged by")
              .filter(projected::contains)
              .count();
      assertThat(plannerLines).isLessThanOrEqualTo(1);
    }
  }

  @Test
  void aGrantNeverOpensAnotherAgentsWorkingMemory() {
    var policy =
        new IsolationPolicy(false, false, true, List.of(new AgentGrant("coder", "planner", 10)));
    try (var granted = new Fixture(policy)) {
      assertThatExceptionOfType(SecuredMemoryStore.AccessDeniedException.class)
          .isThrownBy(() -> granted.memory.session(CODER, JORDAN.withSession("plan-1")));
    }
  }

  // ---------------------------------------------------------------------- required components

  @Test
  void requiredComponentsHoldOnWorkingMemoryAndPromotionToo() {
    var policy = new IsolationPolicy(true, false, false, List.of());
    try (var f = new Fixture(policy)) {
      var noAgent = JORDAN.withSession("user-session");
      assertThatExceptionOfType(SecuredMemoryStore.MissingScopeComponentException.class)
          .isThrownBy(() -> f.memory.append(USER, noAgent, MemoryMessage.user("hi", later())));

      // A session staged before the policy changed promotes nothing without its agent component.
      f.memory.secured().isolation(IsolationPolicy.open());
      f.memory.append(USER, noAgent, MemoryMessage.user("Jordan likes tea.", later()));
      f.memory.extract(
          noAgent, (messages, now) -> List.of(ExtractedMemory.semantic("Jordan likes tea.")));
      f.memory.secured().isolation(policy);
      assertThatExceptionOfType(SecuredMemoryStore.MissingScopeComponentException.class)
          .isThrownBy(() -> f.memory.promote(USER, noAgent));

      f.memory.promote(PLANNER, PLANNER_SESSION);
      assertThat(f.memory.engine().records(JORDAN))
          .anySatisfy(record -> assertThat(record.content()).isEqualTo("Staged by planner."));
    }
  }

  @Test
  void anAgentWritesOnlyAsItself() {
    var policy = new IsolationPolicy(false, false, true, List.of());
    try (var f = new Fixture(policy)) {
      assertThatExceptionOfType(SecuredMemoryStore.AccessDeniedException.class)
          .isThrownBy(() -> f.memory.remember(CODER, ownedBy("planner", "forged", "Forged.")));
      var own = f.memory.remember(CODER, ownedBy("coder", "mine", "Mine."));
      assertThat(own).isNotInstanceOf(AdmissionDecision.Refused.class);
      assertThat(f.memory.engine().get(JORDAN, "mine")).isPresent();
      assertThat(f.memory.engine().get(JORDAN, "forged")).isEmpty();
    }
  }
}
