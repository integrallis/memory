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

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.provenance.Verification;
import com.integrallis.memory.api.security.IsolationPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.security.SecuredMemoryStore;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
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
 * Review of #469: no write path closes, deduplicates against, re-verifies or names another agent's
 * private memory as a side effect of writing its own. {@link AgentIsolationConformanceTest} proves
 * each path refuses a direct reach for another agent's memory; this proves the indirect one, which
 * is how the bypasses were built: a write of the caller's own record whose admission compared it
 * with the whole segment (a remember, a supersede's replacement, a promotion, a task's success, an
 * OKF import).
 *
 * <p>Every public method of {@link Memory} and {@link SecuredMemoryStore} taking a {@link
 * Principal} is classified: either it writes through admission and has a probe in {@link #WRITES},
 * or it is listed in {@link #NOT_ADMISSION_WRITES} (a read, a write addressed to a named record or
 * a segment-wide operation, each covered by a direct cell). A new method in neither fails {@link
 * #everyPrincipalMethodIsClassified}.
 */
class AdmissionIsolationConformanceTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final MemoryScope CODER_SCOPE = JORDAN.withAgent("coder");
  private static final Principal PLANNER = Principal.agent("planner", "acme", "jordan");
  private static final Principal CODER = Principal.agent("coder", "acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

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

  /**
   * One write through admission: {@code setup} writes the planner's memory and answers its id;
   * {@code act} writes the coder's own memory through the method under test and answers what the
   * method answered.
   */
  record Probe(
      java.util.function.Function<Memory, String> setup,
      java.util.function.BiFunction<Memory, Principal, Object> act) {}

  static MemoryRecord claim(String id, MemoryScope scope, String text) {
    return MemoryRecord.create(
        id,
        scope,
        "semantic",
        text,
        Map.of("authority", "AGENT", "subject", "release", "predicate", "date"),
        T0);
  }

  static String plannerClaim(Memory m) {
    m.remember(PLANNER, claim("p1", JORDAN.withAgent("planner"), "Release is Friday."));
    return "p1";
  }

  static MemoryRecord coderClaim() {
    return claim("c1", CODER_SCOPE, "Release is Monday.");
  }

  static void coderScratch(Memory m) {
    m.remember(
        CODER,
        MemoryRecord.create(
            "c0", CODER_SCOPE, "semantic", "Scratch.", Map.of("authority", "AGENT"), T0));
  }

  static Path bundle(String body) {
    try {
      var dir = Files.createTempDirectory("okf-conformance-");
      Files.writeString(
          dir.resolve("note.md"), "---\ntype: Note\ntitle: Note\n---\n\n" + body + "\n");
      return dir;
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  static String plannerImport(Memory m) {
    return m.importOkf(PLANNER, JORDAN.withAgent("planner"), bundle("Planner: release is Friday."))
        .items()
        .getFirst()
        .recordId();
  }

  static final Map<String, Probe> WRITES = writes();

  private static Map<String, Probe> writes() {
    var w = new LinkedHashMap<String, Probe>();
    w.put(
        "Memory.remember(Principal,MemoryRecord)",
        new Probe(
            AdmissionIsolationConformanceTest::plannerClaim,
            (m, who) -> m.remember(who, coderClaim())));
    w.put(
        "Memory.remember(Principal,MemoryRecord,AdmissionSettings)",
        new Probe(
            AdmissionIsolationConformanceTest::plannerClaim,
            (m, who) -> m.remember(who, coderClaim(), AdmissionSettings.defaults())));
    w.put(
        "Memory.remember(Principal,MemoryRecord,long)",
        new Probe(
            AdmissionIsolationConformanceTest::plannerClaim,
            (m, who) -> m.remember(who, coderClaim(), m.engine().erasureEpoch(JORDAN))));
    // #269: a document-path fact, checked as the caller's write, then stamped by the engine.
    w.put(
        "Memory.rememberExtracted(Principal,MemoryRecord)",
        new Probe(
            AdmissionIsolationConformanceTest::plannerClaim,
            (m, who) -> m.rememberExtracted(who, coderClaim())));
    w.put(
        "Memory.rememberExtracted(Principal,MemoryRecord,long)",
        new Probe(
            AdmissionIsolationConformanceTest::plannerClaim,
            (m, who) -> m.rememberExtracted(who, coderClaim(), m.engine().erasureEpoch(JORDAN))));
    w.put(
        "Memory.supersede(Principal,MemoryScope,String,String,MemoryRecord)",
        new Probe(
            AdmissionIsolationConformanceTest::plannerClaim,
            (m, who) -> {
              coderScratch(m);
              return m.supersede(who, CODER_SCOPE, "c0", null, coderClaim());
            }));
    w.put(
        "Memory.importOkf(Principal,MemoryScope,Path)",
        new Probe(
            AdmissionIsolationConformanceTest::plannerImport,
            (m, who) ->
                m.importOkf(who, CODER_SCOPE, bundle("Coder: release is Monday.")).fields()));
    w.put(
        "Memory.importOkf(Principal,MemoryScope,Path,Trust)",
        new Probe(
            AdmissionIsolationConformanceTest::plannerImport,
            (m, who) ->
                m.importOkf(who, CODER_SCOPE, bundle("Coder: release is Tuesday."), Trust.REPORTED)
                    .fields()));
    w.put(
        "Memory.syncProjection(Principal,MemoryScope,Path)",
        new Probe(
            AdmissionIsolationConformanceTest::plannerClaim,
            (m, who) -> {
              try {
                var dir = Files.createTempDirectory("sync-conformance-").resolve("p");
                m.syncProjection(who, CODER_SCOPE, dir);
                // Whatever the coder was shown it may edit: under agent privacy the planner's claim
                // is never rendered, so there is nothing of it to edit; with isolation off its file
                // is there and the edit supersedes it.
                var file = dir.resolve("p1.md");
                if (Files.exists(file)) {
                  Files.writeString(
                      file,
                      Files.readString(file).replace("Release is Friday.", "Release is Monday."));
                }
                Files.writeString(dir.resolve("coder-release.md"), "Release is Monday.\n");
                return m.syncProjection(who, CODER_SCOPE, dir).changes();
              } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
              }
            }));
    w.put(
        "Memory.syncProjection(Principal,MemoryScope,Path,DeletionEvidence)",
        new Probe(
            AdmissionIsolationConformanceTest::plannerClaim,
            (m, who) -> {
              try {
                var dir = Files.createTempDirectory("sync-conformance-").resolve("p");
                m.syncProjection(
                    who,
                    CODER_SCOPE,
                    dir,
                    com.integrallis.memory.core.projection.ProjectionWriteBack.DeletionEvidence
                        .INDEX);
                // Whatever the coder was shown it may edit: under agent privacy the planner's claim
                // is never rendered, so there is nothing of it to edit; with isolation off its file
                // is there and the edit supersedes it.
                var file = dir.resolve("p1.md");
                if (Files.exists(file)) {
                  Files.writeString(
                      file,
                      Files.readString(file).replace("Release is Friday.", "Release is Monday."));
                }
                Files.writeString(dir.resolve("coder-release.md"), "Release is Monday.\n");
                return m.syncProjection(
                        who,
                        CODER_SCOPE,
                        dir,
                        com.integrallis.memory.core.projection.ProjectionWriteBack.DeletionEvidence
                            .INDEX)
                    .changes();
              } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
              }
            }));
    w.put(
        "Memory.promote(Principal,MemoryScope)",
        new Probe(
            AdmissionIsolationConformanceTest::plannerClaim,
            (m, who) -> {
              var task = m.openTask(who, CODER_SCOPE, TaskOptions.defaults());
              task.note(coderClaim());
              return m.promote(who, task.scope());
            }));
    w.put(
        "Memory.openTask(Principal,MemoryScope,TaskOptions)",
        new Probe(
            AdmissionIsolationConformanceTest::plannerClaim,
            (m, who) -> {
              var task = m.openTask(who, CODER_SCOPE, TaskOptions.defaults());
              task.note(coderClaim());
              task.succeed();
              task.close();
              return task.result().orElseThrow();
            }));
    w.put(
        "SecuredMemoryStore.admit(Principal,MemoryRecord,Function,AdmissionSettings,MemoryGovernor,Instant)",
        new Probe(
            AdmissionIsolationConformanceTest::plannerClaim,
            (m, who) ->
                m.secured()
                    .admit(
                        who,
                        coderClaim(),
                        EMBEDDER::embed,
                        AdmissionSettings.defaults(),
                        MemoryGovernor.none(),
                        T0)));
    w.put(
        "SecuredMemoryStore.admit(Principal,MemoryRecord,Function,AdmissionSettings,MemoryGovernor,Instant,long)",
        new Probe(
            AdmissionIsolationConformanceTest::plannerClaim,
            (m, who) ->
                m.secured()
                    .admit(
                        who,
                        coderClaim(),
                        EMBEDDER::embed,
                        AdmissionSettings.defaults(),
                        MemoryGovernor.none(),
                        T0,
                        m.engine().erasureEpoch(JORDAN))));
    w.put(
        "SecuredMemoryStore.supersede(Principal,MemoryScope,String,String,MemoryRecord,Function,AdmissionSettings,MemoryGovernor,Instant)",
        new Probe(
            AdmissionIsolationConformanceTest::plannerClaim,
            (m, who) -> {
              coderScratch(m);
              return m.secured()
                  .supersede(
                      who,
                      CODER_SCOPE,
                      "c0",
                      null,
                      coderClaim(),
                      EMBEDDER::embed,
                      AdmissionSettings.defaults(),
                      MemoryGovernor.none(),
                      T0);
            }));
    w.put(
        "SecuredMemoryStore.supersede(Principal,MemoryScope,String,String,MemoryRecord,Function,AdmissionSettings,MemoryGovernor,Instant,long)",
        new Probe(
            AdmissionIsolationConformanceTest::plannerClaim,
            (m, who) -> {
              coderScratch(m);
              return m.secured()
                  .supersede(
                      who,
                      CODER_SCOPE,
                      "c0",
                      null,
                      coderClaim(),
                      EMBEDDER::embed,
                      AdmissionSettings.defaults(),
                      MemoryGovernor.none(),
                      T0,
                      m.engine().erasureEpoch(JORDAN));
            }));
    w.put(
        "Memory.remember(Principal,MemoryRecord,AdmissionSettings,long)",
        new Probe(
            AdmissionIsolationConformanceTest::plannerClaim,
            (m, who) ->
                m.remember(
                    who,
                    coderClaim(),
                    AdmissionSettings.defaults(),
                    m.engine().erasureEpoch(JORDAN))));
    w.put(
        "Memory.supersede(Principal,MemoryScope,String,String,MemoryRecord,long)",
        new Probe(
            AdmissionIsolationConformanceTest::plannerClaim,
            (m, who) -> {
              coderScratch(m);
              return m.supersede(
                  who, CODER_SCOPE, "c0", null, coderClaim(), m.engine().erasureEpoch(JORDAN));
            }));
    // The engine-only paths (#467) take a token only a facade can claim, once per wrapper; the
    // probe claims one from a second wrapper over the same engine, under the same isolation, so the
    // view these paths pass is the one under test.
    w.put(
        "SecuredMemoryStore.admitDerived(EngineToken,Principal,MemoryRecord,Function,AdmissionSettings,MemoryGovernor,Instant,Long)",
        new Probe(
            AdmissionIsolationConformanceTest::plannerClaim,
            (m, who) -> {
              var wrapper = engineWrapper(m);
              return wrapper.admitDerived(
                  wrapper.claimEngineToken(),
                  who,
                  coderClaim(),
                  EMBEDDER::embed,
                  AdmissionSettings.defaults(),
                  MemoryGovernor.none(),
                  T0,
                  null);
            }));
    // #269: a caller's write the engine stamps (rememberExtracted's single pass).
    w.put(
        "SecuredMemoryStore.admitStamped(EngineToken,Principal,MemoryRecord,UnaryOperator,Function,AdmissionSettings,MemoryGovernor,Instant,Long)",
        new Probe(
            AdmissionIsolationConformanceTest::plannerClaim,
            (m, who) -> {
              var wrapper = engineWrapper(m);
              return wrapper.admitStamped(
                  wrapper.claimEngineToken(),
                  who,
                  coderClaim(),
                  r -> r,
                  EMBEDDER::embed,
                  AdmissionSettings.defaults(),
                  MemoryGovernor.none(),
                  T0,
                  null);
            }));
    w.put(
        "SecuredMemoryStore.supersedeDerived(EngineToken,Principal,MemoryScope,String,String,MemoryRecord,Function,AdmissionSettings,MemoryGovernor,Instant)",
        new Probe(
            AdmissionIsolationConformanceTest::plannerClaim,
            (m, who) -> {
              coderScratch(m);
              var wrapper = engineWrapper(m);
              return wrapper.supersedeDerived(
                  wrapper.claimEngineToken(),
                  who,
                  CODER_SCOPE,
                  "c0",
                  null,
                  coderClaim(),
                  EMBEDDER::embed,
                  AdmissionSettings.defaults(),
                  MemoryGovernor.none(),
                  T0);
            }));
    return w;
  }

  private static SecuredMemoryStore engineWrapper(Memory m) {
    var wrapper = SecuredMemoryStore.withDefaults(m.engine());
    wrapper.isolation(m.secured().isolation());
    return wrapper;
  }

  /**
   * Every other public method taking a principal: reads, writes addressed to a named record
   * (refused for another agent's record by a direct cell in AgentIsolationConformanceTest), and
   * segment-wide operations (refused to an agent while agent memories are private). None compares a
   * new record of the caller's with the segment.
   */
  static final Set<String> NOT_ADMISSION_WRITES =
      Set.of(
          "Memory.acceptProposal(Principal,MemoryScope,String)",
          "Memory.append(Principal,MemoryScope,MemoryMessage)",
          "Memory.append(Principal,MemoryScope,MemoryMessage,Map)",
          "Memory.applyEvent(Principal,MemoryScope,InvalidationEvent)",
          // #293: retires and reinstates records the named writer's task touched, by id; refused
          // for another agent's task by a direct cell in AgentIsolationConformanceTest.
          "Memory.applyTaskRevert(Principal,MemoryScope,Instant,Instant,String,WriteAuthority)",
          "Memory.attach(Principal,MemoryScope,AccessMode)",
          "Memory.attachments(Principal)",
          "Memory.knownPredicates(Principal,MemoryScope,int)",
          "SecuredMemoryStore.knownPredicates(Principal,MemoryScope,int)",
          "Memory.clearSession(Principal,MemoryScope)",
          // #278: forgets a session turn and retires or flags what was promoted from it; refused
          // as clearSession is (a direct cell in AgentIsolationConformanceTest).
          "Memory.forgetTurn(Principal,MemoryScope,String)",
          "Memory.compactSession(Principal,MemoryScope,Summarizer,int)",
          "Memory.consolidate(Principal,MemoryScope,String,Duration,int,Summarizer)",
          "Memory.consolidation(Principal,MemoryScope,Summarizer,int,int)",
          "Memory.deduplicate(Principal,MemoryScope,double)",
          "Memory.dream(Principal,MemoryScope)",
          // #488: retires legacy segment summaries and has the owners' tiers re-derive them, as
          // consolidation does; refused for an agent by a cell in AgentIsolationConformanceTest.
          "Memory.rebuildLegacySummaries(Principal,MemoryScope,Function)",
          "Memory.erase(Principal,MemoryScope,String)",
          "Memory.erase(Principal,MemoryScope,String,Consumer)",
          // Selected erasure admits no record; direct isolation cells cover preview and deletion.
          "Memory.eraseRecords(Principal,MemoryScope,String,Optional,String)",
          "Memory.previewRecordErasure(Principal,MemoryScope,String,Optional)",
          "Memory.expireSessions(Principal,MemoryScope)",
          "Memory.exportOkf(Principal,MemoryScope)",
          "Memory.extract(Principal,MemoryScope,MemoryExtractor)",
          "Memory.forgetApply(Principal,MemoryScope,String,List,WriteAuthority,String)",
          "Memory.forgetPreview(Principal,MemoryScope,ForgetSelector)",
          // #744: drops only an owned pending plan; admits and retires no record.
          "Memory.discardForgetPreview(Principal,MemoryScope,String)",
          "Memory.get(Principal,MemoryScope,String)",
          "Memory.history(Principal,MemoryScope,String,String)",
          "Memory.invalidate(Principal,MemoryScope,String,InvalidationReason)",
          "Memory.invalidate(Principal,MemoryScope,String,InvalidationReason,String)",
          "Memory.invalidate(Principal,MemoryScope,String,InvalidationReason,String,String)",
          "Memory.journal(Principal,MemoryScope)",
          "Memory.journalHistory(Principal,MemoryScope,String)",
          "Memory.maintain(Principal,MemoryScope)",
          // Packs records the caller already recalled; reads only, writes nothing (#73).
          "Memory.packContext(Principal,List)",
          // The intent allocation still only filters and packs; it writes no memory.
          "Memory.packContext(Principal,List,String)",
          // Ephemeral issued-window grants; no durable admission or retirement.
          "Memory.tieredContext(Principal,MemoryScope,List,Set)",
          "Memory.expandContext(Principal,MemoryScope,String,String)",
          "Memory.previewPredicateConsolidation(Principal,MemoryScope)",
          // #53: the same dry run under the object-domain signal; writes nothing.
          "Memory.previewPredicateConsolidationByDomainAgreement(Principal,MemoryScope,double)",
          // #54: opens a review item and writes no record; segment-wide, refused to an agent.
          "Memory.queuePredicateConsolidation(Principal,MemoryScope,PredicateConsolidationPlan)",
          // #54: re-keys the plan's own versions back, by id; segment-wide, refused to an agent.
          "Memory.revertPredicateConsolidation(Principal,MemoryScope,String)",
          // A check only: refuses any agent, journalled; writes nothing.
          "SecuredMemoryStore.requireNotAgent(Principal,MemoryScope,String)",
          // #40: typed views, reads assembled through since().
          "Memory.taskGraph(Principal,MemoryScope,Instant)",
          "Memory.skillIndex(Principal,MemoryScope,Instant)",
          "Memory.decisionLog(Principal,MemoryScope,Instant)",
          "Memory.identityProfile(Principal,MemoryScope,Instant)",
          "Memory.previewTaskRevert(Principal,MemoryScope,Instant,Instant)",
          "Memory.projection(Principal,MemoryScope)",
          "Memory.proposal(Principal,MemoryScope,String)",
          "Memory.proposalDiff(Principal,MemoryScope,String)",
          "Memory.proposals(Principal,MemoryScope)",
          "Memory.rebuildTrunks(Principal,MemoryScope,TrunkStrategy,int,int,Instant)",
          "Memory.recall(Principal,MemoryScope,String,int)",
          "Memory.recall(Principal,MemoryScope,String,int,MemoryFilter)",
          "Memory.recall(Principal,MemoryScope,String,int,MemoryFilter,boolean)",
          // #519: the recall above, with its manifest; reads only.
          "Memory.recallWithManifest(Principal,MemoryScope,String,int,MemoryFilter,boolean,String)",
          // The same recall, recording each signal's contribution (#71): a read.
          "Memory.recall(Principal,MemoryScope,String,int,MemoryFilter,boolean,RecallTrace)",
          // #519 with #71's trace, which then also holds each signal's contribution: a read.
          "Memory.recallWithManifest(Principal,MemoryScope,String,int,MemoryFilter,boolean,String,RecallTrace)",
          // #523: a recorded recall replayed without touching, and compared; reads only.
          "Memory.replayRecall(Principal,MemoryScope,String,int,MemoryFilter,String,RecallManifest)",
          // The same replay, recording each signal's contribution (#71): a read.
          "Memory.replayRecall(Principal,MemoryScope,String,int,MemoryFilter,String,RecallManifest,RecallTrace)",
          "Memory.compareReplay(Principal,MemoryScope,RecallManifest,RecallManifest)",
          "Memory.rejectProposal(Principal,MemoryScope,String)",
          // A check only: refuses a caller who may not curate the segment, and writes nothing.
          "Memory.requireMayConsolidate(Principal,MemoryScope)",
          "Memory.resolve(Principal,MemoryScope,String,Action,WriteAuthority,Trust,String)",
          "Memory.reviewItems(Principal,MemoryScope,Status)",
          "Memory.reviewItems(Principal,MemoryScope,Status,Duration)",
          "Memory.session(Principal,MemoryScope)",
          "Memory.since(Principal,MemoryScope,Instant)",
          "Memory.task(Principal,MemoryScope,String)",
          "Memory.taskStatus(Principal,MemoryScope,String)",
          "Memory.verifications(Principal,MemoryScope,String)",
          "Memory.verify(Principal,MemoryScope,String,Verification)",
          "Memory.versions(Principal,MemoryScope,String)",
          "SecuredMemoryStore.admissible(Principal,MemoryRecord)",
          // Checks a record as admission would and answers it as it would be stored, comparing it
          // with nothing in the segment (#467).
          "SecuredMemoryStore.admissibleDerived(EngineToken,Principal,MemoryRecord)",
          // The same checks answered as a boolean (#633); writes and compares nothing.
          "SecuredMemoryStore.mayAdmitDerived(EngineToken,Principal,MemoryRecord)",
          "SecuredMemoryStore.applyEvent(Principal,MemoryScope,InvalidationEvent)",
          // Event dry run checks permissions without comparing or admitting any candidate (#461).
          "SecuredMemoryStore.previewEvent(Principal,MemoryScope,InvalidationEvent)",
          "SecuredMemoryStore.attach(Principal,MemoryScope,AccessMode)",
          "SecuredMemoryStore.erase(Principal,MemoryScope,String,Instant,boolean)",
          "SecuredMemoryStore.get(Principal,MemoryScope,String)",
          "SecuredMemoryStore.history(Principal,MemoryScope,String,String)",
          "SecuredMemoryStore.invalidate(Principal,MemoryScope,String,InvalidationClaim)",
          "SecuredMemoryStore.invalidate(Principal,MemoryScope,String,String,InvalidationReason,Instant)",
          "SecuredMemoryStore.journalWithheld(Principal,MemoryScope,String,int)",
          // A predicate (#451): whether the principal may read a record; writes nothing.
          "SecuredMemoryStore.mayRead(Principal,MemoryRecord)",
          "SecuredMemoryStore.mayTouch(Principal,MemoryRecord)",
          "SecuredMemoryStore.ownsOrShared(Principal,MemoryScope)",
          "SecuredMemoryStore.permits(Principal,MemoryRecord,Permission)",
          "SecuredMemoryStore.recall(Principal,MemoryScope,String,float[],int,MemoryFilter,Instant)",
          "SecuredMemoryStore.recall(Principal,MemoryScope,String,float[],int,MemoryFilter,Instant,boolean)",
          "SecuredMemoryStore.recall(Principal,MemoryScope,String,float[],int,MemoryFilter,Instant,boolean,RecallTrace)",
          "SecuredMemoryStore.recall(Principal,MemoryScope,String,float[],int,MemoryFilter,Instant,boolean,RecallTrace,Instant,boolean)",
          "SecuredMemoryStore.recall(Principal,MemoryScope,float[],int,MemoryFilter,Instant)",
          "SecuredMemoryStore.requireNotIsolatedAgent(Principal,MemoryScope,String)",
          "SecuredMemoryStore.requireOwnsOrShared(Principal,MemoryScope,String)",
          "SecuredMemoryStore.retireInFavourOf(Principal,MemoryScope,String,String,InvalidationClaim)",
          // A rendering (#493): the record without ids of records the principal may not read.
          "SecuredMemoryStore.shownTo(Principal,MemoryRecord)",
          "SecuredMemoryStore.since(Principal,MemoryScope,Instant)",
          "SecuredMemoryStore.verify(Principal,MemoryScope,String,Verification)",
          "SecuredMemoryStore.viewOf(Principal)");

  private static Memory memory(boolean agentPrivate) {
    var m = Memory.builder().embedder(EMBEDDER).clock(Clock.fixed(T0, ZoneOffset.UTC)).build();
    if (agentPrivate) {
      m.secured().isolation(new IsolationPolicy(false, false, true, List.of()));
    }
    return m;
  }

  static Stream<Arguments> writeProbes() {
    return WRITES.entrySet().stream().map(e -> Arguments.of(e.getKey(), e.getValue()));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("writeProbes")
  void underAgentPrivacyAWriteNeitherClosesNorVerifiesNorNamesAnotherAgentsMemory(
      String path, Probe probe) {
    try (var m = memory(true)) {
      var target = probe.setup().apply(m);
      var answered = String.valueOf(probe.act().apply(m, CODER));
      var after = m.engine().get(JORDAN, target).orElseThrow();
      assertThat(after.validity().isOpenValidity()).as(path + " closed " + target).isTrue();
      assertThat(Verification.allOf(after.metadata())).as(path + " verified " + target).isEmpty();
      assertThat(answered).as(path + " named " + target).doesNotContain(target);
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("writeProbes")
  void withIsolationOffTheSameWriteStillSupersedesAcrossAgents(String path, Probe probe) {
    try (var m = memory(false)) {
      var target = probe.setup().apply(m);
      probe.act().apply(m, CODER);
      assertThat(m.engine().get(JORDAN, target).orElseThrow().validity().isOpenValidity())
          .as(path + " with isolation off")
          .isFalse();
    }
  }

  /**
   * Review of #475: the typed decision gate is a model; whatever it is shown leaves the store. It
   * is never shown another agent's private claim, on any admission write.
   */
  @ParameterizedTest(name = "{0}")
  @MethodSource("writeProbes")
  void theGateIsNeverShownAnotherAgentsPrivateClaim(String path, Probe probe) {
    try (var m = memory(true)) {
      var target = probe.setup().apply(m);
      var shown = new java.util.concurrent.CopyOnWriteArrayList<MemoryRecord>();
      m.engine()
          .typedDecisionGate(
              (candidate, incumbent) -> {
                shown.add(incumbent);
                return new com.integrallis.memory.api.admission.TypedDecisionGate.Result(
                    com.integrallis.memory.api.admission.TypedDecisionGate.Decision.CONTRADICTS,
                    0.99);
              });
      probe.act().apply(m, CODER);
      var secret = m.engine().get(JORDAN, target).orElseThrow();
      assertThat(shown)
          .as(path + " showed the gate " + target)
          .noneMatch(r -> r.id().equals(target) || r.content().equals(secret.content()));
    }
  }

  /**
   * Review of #475: a writer over its admission quota may still store a duplicate of what is
   * already there (it adds nothing). That must not let it write, or confirm, another agent's
   * private text: the duplicate check sees only what the writer may see.
   */
  @Test
  void aWriterOverItsQuotaCannotWriteAnotherAgentsPrivateText() {
    try (var m = memory(true)) {
      m.engine().admissionQuota(new com.integrallis.memory.core.InMemoryAdmissionQuota(1));
      m.remember(PLANNER, claim("p1", JORDAN.withAgent("planner"), "The vault code is 4417."));
      m.remember(CODER, coderClaim());
      var decision =
          m.remember(
              CODER,
              MemoryRecord.create(
                  "c2",
                  CODER_SCOPE,
                  "semantic",
                  "The vault code is 4417.",
                  Map.of("authority", "AGENT", "subject", "release", "predicate", "date"),
                  T0));
      assertThat(decision)
          .isInstanceOf(com.integrallis.memory.api.admission.AdmissionDecision.Refused.class);
      assertThat(decision.toString()).doesNotContain("p1");
      assertThat(m.engine().get(JORDAN, "c2")).isEmpty();
    }
  }

  @Test
  void everyPrincipalMethodIsClassified() {
    var methods = new TreeSet<String>();
    methods.addAll(principalMethods(Memory.class));
    methods.addAll(principalMethods(SecuredMemoryStore.class));
    var classified = new TreeSet<String>(WRITES.keySet());
    classified.addAll(NOT_ADMISSION_WRITES);
    assertThat(WRITES.keySet())
        .as("a method both probed and exempt")
        .doesNotContainAnyElementsOf(NOT_ADMISSION_WRITES);
    assertThat(classified).as("classified names that are no method").isSubsetOf(methods);
    assertThat(methods)
        .as("public methods taking a Principal, unclassified")
        .isSubsetOf(classified);
  }

  private static Set<String> principalMethods(Class<?> type) {
    return Arrays.stream(type.getMethods())
        .filter(m -> m.getDeclaringClass() == type && Modifier.isPublic(m.getModifiers()))
        .filter(m -> Arrays.asList(m.getParameterTypes()).contains(Principal.class))
        .map(
            m ->
                type.getSimpleName()
                    + "."
                    + m.getName()
                    + "("
                    + Arrays.stream(m.getParameterTypes())
                        .map(Class::getSimpleName)
                        .collect(Collectors.joining(","))
                    + ")")
        .collect(Collectors.toCollection(TreeSet::new));
  }
}
