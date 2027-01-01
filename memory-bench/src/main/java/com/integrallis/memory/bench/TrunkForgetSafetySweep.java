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
package com.integrallis.memory.bench;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.model.Derivation;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.graph.ClaimGraph;
import com.integrallis.memory.core.graph.ClaimTrunk;
import com.integrallis.memory.core.graph.TrunkStrategy;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * E128 (#267): can trunks be made forget-safe? Protocol: {@code
 * benchmark-results/2026-11-08-trunk-forget-safety/README.md}.
 *
 * <p>Same datasets, build, seed and removal sample as E127's {@link TrunkRemovalSweep}. Four arms,
 * each measured right after the removal and after a later rebuild done as {@code
 * TrunkService.rebuild} does it (every current trunk retired, the segment compacted, the trunks
 * written):
 *
 * <ul>
 *   <li>{@code a-as-today}: nothing happens to trunks; the later rebuild compacts every claim.
 *   <li>{@code b-retire}: every current trunk citing a removed claim is retired ({@link
 *       TrunkRetirement#retireCiting}); the later rebuild is today's.
 *   <li>{@code c-retire-then-forget-aware-rebuild}: {@code b}'s retirement; the later rebuild skips
 *       claims closed by a removal ({@link ClaimTrunk#removed}).
 *   <li>{@code d-rederive-forget-aware}: each retired trunk is re-derived at once, by the harness,
 *       from its remaining claims with removed ones left out (superseded and contradicted claims
 *       stay, as history), through {@link ClaimTrunk#narrateClaims}; the later rebuild is {@code
 *       c}'s.
 *   <li>{@code e-production} (amendment of 2026-11-09): the product's own code, {@link
 *       ClaimTrunk#rederiveCiting} at the removal (what {@code Memory.invalidate} and {@code
 *       Memory.forgetApply} call) and a later rebuild under {@link ClaimTrunk#notRemoved} (what
 *       {@code Memory.rebuildTrunks} compacts under), on a store of its own built as {@code d}'s.
 * </ul>
 *
 * <p>A {@code DELETE} is one event per removed claim, applied one at a time with the arm's action
 * after each; a forget is one event per segment, every removed claim at once. {@code a}, {@code b}
 * and {@code c} share one store per segment ({@code a} is read before {@code b}'s retirement, and
 * {@code c} differs from {@code b} only after the later rebuild); {@code d} writes, so it gets a
 * store of its own built the same way. A later rebuild is scored from the list {@link
 * ClaimTrunk#compact} returns, without writing it, as E127 did: compaction reads claims only.
 *
 * <p>Deterministic: no model, no network, no clock read; wall time is indicative only. Arguments:
 * output JSON, LongMemEval-S file, the MemoryAgentBench claims export. System property {@code
 * trunk.removal}: {@code delete} or {@code forget}.
 */
public final class TrunkForgetSafetySweep {

  static final String PROTOCOL = "benchmark-results/2026-11-08-trunk-forget-safety/README.md";
  private static final String WRITER = "trunk-forget-safety";

  static final List<String> ARMS =
      List.of(
          "a-as-today",
          "b-retire",
          "c-retire-then-forget-aware-rebuild",
          "d-rederive-forget-aware",
          "e-production");

  private TrunkForgetSafetySweep() {}

  /**
   * Runs both datasets and writes the result JSON.
   *
   * @param args output JSON, LongMemEval-S file, MemoryAgentBench claims export
   * @throws IOException when a file cannot be read or written
   */
  public static void main(String[] args) throws IOException {
    if (args.length != 3) {
      throw new IllegalArgumentException(
          "usage: TrunkForgetSafetySweep <out.json> <longmemeval-s.json> <mab-cr-claims.json>");
    }
    var removal = System.getProperty("trunk.removal", "");
    if (!removal.equals("delete") && !removal.equals("forget")) {
      throw new IllegalArgumentException("trunk.removal must be delete or forget: " + removal);
    }
    var out = Path.of(args[0]);
    var datasets =
        List.of(
            StaleTierSweep.longMemEval(Path.of(args[1])),
            StaleTierSweep.memoryAgentBench(Path.of(args[2])));
    var result = new LinkedHashMap<String, Object>();
    result.put("protocol", PROTOCOL);
    result.put("removal", removal);
    result.put("seed", TrunkRemovalSweep.SEED);
    result.put("sample", TrunkRemovalSweep.SAMPLE);
    result.put(
        "trunks",
        "strategy=fixed maxHops="
            + TrunkRemovalSweep.MAX_HOPS
            + " maxClaims="
            + TrunkRemovalSweep.MAX_CLAIMS);
    result.put("storePolicy", "off");
    result.put("embedder", "feature hashing, " + StaleTierSweep.DIMENSION + " dimensions");
    result.put("admission", "AdmissionSettings.defaults()");
    var data = new LinkedHashMap<String, Object>();
    for (var dataset : datasets) {
      var row = new LinkedHashMap<String, Object>(dataset.notes());
      var started = System.nanoTime();
      row.put("arms", measure(dataset, removal));
      System.out.printf(
          Locale.ROOT,
          "%-20s done (%.1f s)%n",
          dataset.name(),
          (System.nanoTime() - started) / 1e9);
      data.put(dataset.name(), row);
    }
    result.put("datasets", data);
    Files.createDirectories(out.toAbsolutePath().getParent());
    Files.writeString(
        out,
        new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT).writeValueAsString(result)
            + "\n");
  }

  /** What one checkpoint of one arm leaves, summed over segments. */
  static final class Checkpoint {
    long leak;
    long narratedStrict;
    long narratedOneLine;
    long narratedE127;
    long survivalLost;
    long removalTraces;
    long removalTracesDated;
    long currentTrunks;

    Map<String, Object> toMap() {
      var map = new LinkedHashMap<String, Object>();
      map.put("leak", leak);
      map.put("narratedStrict", narratedStrict);
      map.put("narratedOneLine", narratedOneLine);
      map.put("narratedE127", narratedE127);
      map.put("survivalLost", survivalLost);
      map.put("removalTraces", removalTraces);
      map.put("removalTracesDated", removalTracesDated);
      map.put("currentTrunks", currentTrunks);
      return map;
    }
  }

  /** One arm: both checkpoints and the cost of the removal itself and of the later rebuild. */
  static final class Arm {
    final Checkpoint afterRemoval = new Checkpoint();
    final Checkpoint afterLaterRebuild = new Checkpoint();
    long trunksWrittenAtRemoval;
    long trunksRetiredAtRemoval;
    // Of those, retired because they dated a claim by a removed replacement (arm e only).
    long trunksRetiredForEndTime;
    long claimRecordsReadAtRemoval;
    long rederivationsNotAdmitted;
    long laterRebuildTrunksWritten;
    long nanosAtRemoval;

    Map<String, Object> toMap(long events) {
      var map = new LinkedHashMap<String, Object>();
      map.put("afterRemoval", afterRemoval.toMap());
      map.put("afterLaterRebuild", afterLaterRebuild.toMap());
      map.put("trunksWrittenAtRemoval", trunksWrittenAtRemoval);
      map.put("trunksRetiredAtRemoval", trunksRetiredAtRemoval);
      map.put("trunksRetiredForEndTimeAtRemoval", trunksRetiredForEndTime);
      map.put("claimRecordsReadAtRemoval", claimRecordsReadAtRemoval);
      map.put("rederivationsNotAdmitted", rederivationsNotAdmitted);
      map.put("trunksWrittenPerEvent", perEvent(trunksWrittenAtRemoval, events));
      map.put("trunksRetiredPerEvent", perEvent(trunksRetiredAtRemoval, events));
      map.put("claimRecordsReadPerEvent", perEvent(claimRecordsReadAtRemoval, events));
      map.put("laterRebuildTrunksWritten", laterRebuildTrunksWritten);
      map.put("removalMillisIndicative", Math.round(nanosAtRemoval / 1e6));
      return map;
    }
  }

  private static Object perEvent(long count, long events) {
    return events == 0 ? null : Math.round((double) count / events * 100d) / 100d;
  }

  /** One segment's prepared store: claims written, trunks built and stored, removal drawn. */
  private record Prepared(
      MemoryStore store,
      MemoryScope scope,
      Instant removeAt,
      List<String> current,
      List<String> removedInOrder,
      Set<String> removed,
      Set<String> coveredBefore,
      int trunksBuilt) {}

  static Map<String, Object> measure(StaleTierSweep.Dataset dataset, String removal) {
    var arms = new LinkedHashMap<String, Arm>();
    ARMS.forEach(arm -> arms.put(arm, new Arm()));
    long segments = 0;
    long claims = 0;
    long removedTotal = 0;
    long trunksBuilt = 0;
    long events = 0;
    // The reference: a full forget-aware rebuild on every removal event writes the whole
    // segment's trunks each time.
    long fullRebuildPerEventWrites = 0;
    for (var segment : dataset.segments()) {
      var shared = prepare(segment);
      if (shared == null) {
        segments++;
        continue;
      }
      segments++;
      trunksBuilt += shared.trunksBuilt();
      claims += shared.current().size();
      removedTotal += shared.removed().size();
      var segmentEvents = removal.equals("delete") ? shared.removed().size() : 1;
      events += segmentEvents;

      // a, b and c on one store.
      var a = arms.get("a-as-today");
      var b = arms.get("b-retire");
      var c = arms.get("c-retire-then-forget-aware-rebuild");
      // Every claim is removed first and a is scored, since a does nothing on removal. Retirement
      // touches trunks only, never claims, so retiring after all removals gives the same retired
      // set as retiring after each; for a DELETE it is still called once per removed claim, as one
      // DELETE per claim would.
      for (var id : shared.removedInOrder()) {
        remove(shared, id, removal);
      }
      scoreCurrent(a.afterRemoval, shared);
      var startedB = System.nanoTime();
      var retiredB = new ArrayList<String>();
      if (removal.equals("delete")) {
        for (var id : shared.removedInOrder()) {
          retiredB.addAll(
              TrunkRetirement.retireCiting(
                  shared.store(), shared.scope(), List.of(id), shared.removeAt(), WRITER));
        }
      } else {
        retiredB.addAll(
            TrunkRetirement.retireCiting(
                shared.store(),
                shared.scope(),
                shared.removedInOrder(),
                shared.removeAt(),
                WRITER));
      }
      var retireNanos = System.nanoTime() - startedB;
      for (var arm : List.of(b, c)) {
        arm.trunksRetiredAtRemoval += retiredB.size();
        arm.nanosAtRemoval += retireNanos;
      }
      scoreCurrent(b.afterRemoval, shared);
      scoreCurrent(c.afterRemoval, shared);
      // Later rebuilds: a and b today's, c forget-aware.
      var todays = laterRebuild(shared, record -> true);
      var aware = laterRebuild(shared, record -> !ClaimTrunk.removed(record));
      for (var arm : List.of(a, b)) {
        arm.laterRebuildTrunksWritten += todays.size();
        score(arm.afterLaterRebuild, shared, todays);
      }
      c.laterRebuildTrunksWritten += aware.size();
      score(c.afterLaterRebuild, shared, aware);
      fullRebuildPerEventWrites += (long) segmentEvents * aware.size();
      shared.store().close();

      // d on its own store.
      var d = arms.get("d-rederive-forget-aware");
      var own = prepare(segment);
      var startedD = System.nanoTime();
      var counter = new int[] {0};
      if (removal.equals("delete")) {
        for (var id : own.removedInOrder()) {
          remove(own, id, removal);
          rederive(d, own, List.of(id), segment.id(), counter);
        }
      } else {
        for (var id : own.removedInOrder()) {
          remove(own, id, removal);
        }
        rederive(d, own, own.removedInOrder(), segment.id(), counter);
      }
      d.nanosAtRemoval += System.nanoTime() - startedD;
      scoreCurrent(d.afterRemoval, own);
      var dLater = laterRebuild(own, record -> !ClaimTrunk.removed(record));
      d.laterRebuildTrunksWritten += dLater.size();
      score(d.afterLaterRebuild, own, dLater);
      own.store().close();

      // e, the production path (amendment of 2026-11-09), on its own store.
      var e = arms.get("e-production");
      var prod = prepare(segment);
      var startedE = System.nanoTime();
      if (removal.equals("delete")) {
        for (var id : prod.removedInOrder()) {
          remove(prod, id, removal);
          production(e, prod, List.of(id));
        }
      } else {
        for (var id : prod.removedInOrder()) {
          remove(prod, id, removal);
        }
        production(e, prod, prod.removedInOrder());
      }
      e.nanosAtRemoval += System.nanoTime() - startedE;
      scoreCurrent(e.afterRemoval, prod);
      var eLater = laterRebuild(prod, ClaimTrunk::notRemoved);
      e.laterRebuildTrunksWritten += eLater.size();
      score(e.afterLaterRebuild, prod, eLater);
      prod.store().close();
      System.err.printf(
          Locale.ROOT,
          "  %s %s: %d claims, %d removed, %d trunks, b retired %d, d wrote %d%n",
          dataset.name(),
          segment.id(),
          shared.current().size(),
          shared.removed().size(),
          shared.trunksBuilt(),
          retiredB.size(),
          counter[0]);
    }
    var out = new LinkedHashMap<String, Object>();
    out.put("segments", segments);
    out.put("currentClaimsBeforeRemoval", claims);
    out.put("removedClaims", removedTotal);
    out.put("removalEvents", events);
    out.put("trunksBuilt", trunksBuilt);
    var reference = new LinkedHashMap<String, Object>();
    reference.put("trunksWritten", fullRebuildPerEventWrites);
    reference.put("trunksWrittenPerEvent", perEvent(fullRebuildPerEventWrites, events));
    out.put("reference-full-forget-aware-rebuild-per-event", reference);
    for (var entry : arms.entrySet()) {
      out.put(entry.getKey(), entry.getValue().toMap(events));
    }
    return out;
  }

  /** Writes a segment, builds and stores its trunks as E127 did, and draws the removal. */
  private static Prepared prepare(StaleTierSweep.Segment segment) {
    var scope = MemoryScope.of("bench", segment.id());
    var store =
        new MemoryStore(
            new StaleTierSweep.DeflatedDocumentStore(),
            new BruteForceVectorIndex(StaleTierSweep.DIMENSION),
            null,
            RetrievalSettings.defaults());
    Instant last = null;
    for (var write : segment.writes()) {
      last = last == null || write.at().isAfter(last) ? write.at() : last;
      var record =
          MemoryRecord.create(
              write.id(),
              scope,
              MemoryType.SEMANTIC.id(),
              write.content(),
              write.claim(),
              write.at());
      store.admit(
          record,
          StaleTierSweep.HASHING.embed(write.content()),
          AdmissionSettings.defaults(),
          MemoryGovernor.none(),
          last,
          com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
              "benchmark: writes the engine directly"));
    }
    var built =
        ClaimTrunk.compact(
            store,
            scope,
            TrunkStrategy.fixed(TrunkRemovalSweep.MAX_HOPS),
            TrunkRemovalSweep.MAX_HOPS,
            TrunkRemovalSweep.MAX_CLAIMS,
            last,
            record -> true);
    var trunkCounter = 0;
    for (var trunk : built) {
      store.admit(
          trunkRecord(
              scope,
              segment.id() + "-t" + ++trunkCounter,
              trunk.anchor(),
              trunk.sourceIds(),
              trunk.narrative(),
              last),
          StaleTierSweep.HASHING.embed(trunk.narrative()),
          AdmissionSettings.defaults().withoutSemanticDedup(),
          MemoryGovernor.none(),
          last,
          com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
              "benchmark: writes the engine directly"));
    }
    var current = new ArrayList<String>();
    for (var write : segment.writes()) {
      if (!write.claim().isEmpty()) {
        store
            .get(scope, write.id())
            .filter(TrunkForgetSafetySweep::current)
            .ifPresent(r -> current.add(r.id()));
      }
    }
    if (current.isEmpty()) {
      store.close();
      return null;
    }
    var shuffled = new ArrayList<>(current);
    Collections.shuffle(shuffled, new Random(TrunkRemovalSweep.SEED));
    var removed =
        new HashSet<>(
            shuffled.subList(0, (int) Math.ceil(current.size() * TrunkRemovalSweep.SAMPLE)));
    var inOrder = current.stream().filter(removed::contains).toList();
    var coveredBefore = new HashSet<String>();
    currentTrunks(store, scope).forEach(t -> coveredBefore.addAll(Derivation.sourceIdsOf(t)));
    coveredBefore.removeAll(removed);
    coveredBefore.retainAll(current);
    return new Prepared(
        store,
        scope,
        last.plusSeconds(1),
        List.copyOf(current),
        inOrder,
        Set.copyOf(removed),
        Set.copyOf(coveredBefore),
        built.size());
  }

  /**
   * One removal, as E127 lands it: {@code invalidate} for a delete, {@code retireSelected} for a
   * forget.
   */
  private static void remove(Prepared p, String id, String removal) {
    var claim =
        InvalidationClaim.of(
                p.removeAt(),
                removal.equals("delete")
                    ? InvalidationReason.RETRACTED
                    : InvalidationReason.FORGOTTEN,
                WRITER,
                p.removeAt())
            .withProvenance("trunk-forget-safety sweep");
    if (removal.equals("delete")) {
      p.store().invalidate(p.scope(), id, claim);
    } else {
      p.store()
          .retireSelected(
              p.scope(),
              id,
              claim,
              "forgotten by the trunk-forget-safety sweep",
              com.integrallis.memory.api.provenance.WriteAuthority.HUMAN);
    }
  }

  /**
   * Arm d's action for one event: retire every current trunk citing one of {@code ids}, then write
   * each again from its remaining claims, removed claims left out, under the same anchor.
   */
  private static void rederive(
      Arm d, Prepared p, List<String> ids, String segmentId, int[] counter) {
    var retired = TrunkRetirement.retireCiting(p.store(), p.scope(), ids, p.removeAt(), WRITER);
    d.trunksRetiredAtRemoval += retired.size();
    for (var trunkId : retired) {
      var trunk = p.store().get(p.scope(), trunkId).orElseThrow();
      var anchor = trunk.metadata().get(ClaimTrunk.ANCHOR_KEY);
      var kept = new ArrayList<MemoryRecord>();
      for (var source : Derivation.sourceIdsOf(trunk)) {
        d.claimRecordsReadAtRemoval++;
        p.store()
            .get(p.scope(), source)
            .filter(record -> !ClaimTrunk.removed(record))
            .ifPresent(kept::add);
      }
      if (kept.isEmpty()) {
        continue;
      }
      var narrative = ClaimTrunk.narrateClaims(p.store(), anchor, kept, p.removeAt());
      var decision =
          p.store()
              .admit(
                  trunkRecord(
                      p.scope(),
                      segmentId + "-d" + ++counter[0],
                      anchor,
                      kept.stream().map(MemoryRecord::id).toList(),
                      narrative,
                      p.removeAt()),
                  StaleTierSweep.HASHING.embed(narrative),
                  AdmissionSettings.defaults().withoutSemanticDedup(),
                  MemoryGovernor.none(),
                  p.removeAt(),
                  com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                      "benchmark: writes the engine directly"));
      if (decision instanceof AdmissionDecision.Admitted) {
        d.trunksWrittenAtRemoval++;
      } else {
        d.rederivationsNotAdmitted++;
      }
    }
  }

  /**
   * Arm e's action for one event: the product's {@link ClaimTrunk#rederiveCiting}, with the store's
   * own admission standing in for the facade's {@code SecuredMemoryStore.admit}. That admit runs
   * the same {@code MemoryStore.admit} with the same settings after the caller's access check and
   * the PII policy, neither of which this harness has.
   */
  private static void production(Arm e, Prepared p, List<String> ids) {
    var done =
        ClaimTrunk.rederiveCiting(
            p.store(),
            p.scope(),
            ids,
            p::removeAt,
            WRITER,
            // The engine itself writes here, as the facade's caller-checked admission is absent.
            record -> true,
            record ->
                p.store()
                    .admit(
                        record,
                        StaleTierSweep.HASHING.embed(record.content()),
                        AdmissionSettings.defaults().withoutSemanticDedup(),
                        MemoryGovernor.none(),
                        p.removeAt(),
                        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                            "benchmark: writes the engine directly")),
            plan -> true);
    e.trunksRetiredAtRemoval += done.retired().size();
    e.trunksRetiredForEndTime += done.retiredForEndTime();
    e.trunksWrittenAtRemoval += done.written().size();
    e.rederivationsNotAdmitted += done.notAdmitted();
    e.claimRecordsReadAtRemoval += done.claimsRead();
  }

  /** A later rebuild's trunks, compacted and not written (compaction reads claims only). */
  private static List<MemoryRecord> laterRebuild(Prepared p, Predicate<MemoryRecord> included) {
    var trunks =
        ClaimTrunk.compact(
            p.store(),
            p.scope(),
            TrunkStrategy.fixed(TrunkRemovalSweep.MAX_HOPS),
            TrunkRemovalSweep.MAX_HOPS,
            TrunkRemovalSweep.MAX_CLAIMS,
            p.removeAt(),
            included);
    var out = new ArrayList<MemoryRecord>(trunks.size());
    var n = 0;
    for (var trunk : trunks) {
      out.add(
          trunkRecord(
              p.scope(),
              "rebuilt-" + ++n,
              trunk.anchor(),
              trunk.sourceIds(),
              trunk.narrative(),
              Instant.EPOCH));
    }
    return out;
  }

  private static MemoryRecord trunkRecord(
      MemoryScope scope,
      String id,
      String anchor,
      List<String> sourceIds,
      String narrative,
      Instant at) {
    var metadata = new LinkedHashMap<String, String>();
    metadata.put(Derivation.DERIVED_FROM_KEY, String.join(",", sourceIds));
    metadata.put(ClaimTrunk.ANCHOR_KEY, anchor);
    return MemoryRecord.create(id, scope, ClaimTrunk.TRUNK_TYPE, narrative, metadata, at);
  }

  private static List<MemoryRecord> currentTrunks(MemoryStore store, MemoryScope scope) {
    return store.records(scope).stream()
        .filter(r -> ClaimTrunk.TRUNK_TYPE.equals(r.typeId()))
        .filter(TrunkForgetSafetySweep::current)
        .toList();
  }

  private static void scoreCurrent(Checkpoint checkpoint, Prepared p) {
    score(checkpoint, p, currentTrunks(p.store(), p.scope()));
  }

  /**
   * Scores a set of current trunks. Leak and narratedE127 are E127's definitions, unchanged.
   * narratedStrict: a removed claim whose (subject, predicate, object) a trunk's narration asserts
   * on one property line, unless that trunk cites a current, not-removed claim with the same
   * triple. narratedOneLine: the same with the predicate ignored. Survival lost: claims covered
   * before the removal that no current trunk cites. Removal traces: closed, not-removed claims a
   * trunk cites whose {@code supersededBy} names a removed claim. Removal traces dated (amendment
   * of 2026-11-09): the traces whose trunk still narrates them with an end time, a property line
   * with the claim's subject and predicate carrying its object tagged {@code [until ...]}.
   */
  static void score(Checkpoint checkpoint, Prepared p, List<MemoryRecord> trunks) {
    var store = p.store();
    var scope = p.scope();
    var removed = p.removed();
    var records = new HashMap<String, MemoryRecord>();
    var cited = new HashSet<String>();
    var leaked = new HashSet<String>();
    var strict = new HashSet<String>();
    var oneLine = new HashSet<String>();
    var loose = new HashSet<String>();
    var traces = new HashSet<String>();
    var dated = new HashSet<String>();
    // The removed claims' triples, looked up by object for the text checks.
    var removedClaims = new ArrayList<MemoryRecord>();
    for (var id : removed) {
      var record = records.computeIfAbsent(id, key -> store.get(scope, key).orElse(null));
      if (record != null) {
        removedClaims.add(record);
      }
    }
    for (var trunk : trunks) {
      var sources = Derivation.sourceIdsOf(trunk);
      cited.addAll(sources);
      var liveObjects = new HashSet<String>();
      var liveTriples = new HashSet<String>();
      var livePairs = new HashSet<String>();
      for (var source : sources) {
        var record = records.computeIfAbsent(source, id -> store.get(scope, id).orElse(null));
        if (record == null) {
          continue;
        }
        if (removed.contains(source)) {
          leaked.add(source);
        } else if (current(record)) {
          var s = key(record.metadata().get(ClaimGraph.SUBJECT_KEY));
          var pr = record.metadata().get(ClaimGraph.PREDICATE_KEY);
          var o = record.metadata().get(ClaimGraph.OBJECT_KEY);
          liveObjects.add(o);
          liveTriples.add(s + "\u0000" + pr + "\u0000" + o);
          livePairs.add(s + "\u0000" + o);
        } else {
          var by = record.metadata().get(MemoryStore.SUPERSEDED_BY_KEY);
          if (by != null && removed.contains(by)) {
            traces.add(source);
            if (dated(trunk.content(), key(trunk.metadata().get(ClaimTrunk.ANCHOR_KEY)), record)) {
              dated.add(source);
            }
          }
        }
      }
      var text = trunk.content();
      List<Line> lines = null;
      for (var claim : removedClaims) {
        var object = claim.metadata().get(ClaimGraph.OBJECT_KEY);
        if (object == null || object.isBlank() || !text.contains(object)) {
          continue;
        }
        if (!liveObjects.contains(object)) {
          loose.add(claim.id());
        }
        if (lines == null) {
          lines = lines(text, key(trunk.metadata().get(ClaimTrunk.ANCHOR_KEY)));
        }
        var s = key(claim.metadata().get(ClaimGraph.SUBJECT_KEY));
        var pr = claim.metadata().get(ClaimGraph.PREDICATE_KEY);
        for (var line : lines) {
          if (!line.subject().equals(s) || !line.values().contains(object)) {
            continue;
          }
          if (!livePairs.contains(s + "\u0000" + object)) {
            oneLine.add(claim.id());
          }
          if (line.predicate().equals(pr)
              && !liveTriples.contains(s + "\u0000" + pr + "\u0000" + object)) {
            strict.add(claim.id());
          }
        }
      }
    }
    checkpoint.leak += leaked.size();
    checkpoint.narratedStrict += strict.size();
    checkpoint.narratedOneLine += oneLine.size();
    checkpoint.narratedE127 += loose.size();
    checkpoint.removalTraces += traces.size();
    checkpoint.removalTracesDated += dated.size();
    checkpoint.currentTrunks += trunks.size();
    checkpoint.survivalLost += p.coveredBefore().stream().filter(id -> !cited.contains(id)).count();
  }

  /** One property line of a narration: its subject key, predicate and values. */
  record Line(String subject, String predicate, List<String> values) {}

  private static final Pattern ANNOTATION =
      Pattern.compile(" \\[(current|not current|until [^\\]]*)\\]$");

  /**
   * The property lines of a {@link ClaimTrunk} narration: after the header, each line is two
   * spaces, the subject in readable form only when it is not the anchor, the predicate, {@code ":
   * "}, then values each followed by {@code [current]}, {@code [until ...]} or {@code [not
   * current]} (since the amendment of 2026-11-09), joined by {@code ", then "}. Predicates carry no
   * spaces in either dataset, so the last space of the head separates subject from predicate.
   */
  static List<Line> lines(String text, String anchor) {
    var out = new ArrayList<Line>();
    var all = text.split("\n");
    for (var i = 1; i < all.length; i++) {
      var line = all[i];
      if (!line.startsWith("  ")) {
        continue;
      }
      var body = line.substring(2);
      var colon = body.indexOf(": ");
      if (colon < 0) {
        continue;
      }
      var head = body.substring(0, colon);
      var space = head.lastIndexOf(' ');
      var subject = space < 0 ? anchor : key(head.substring(0, space));
      var predicate = space < 0 ? head : head.substring(space + 1);
      var values = new ArrayList<String>();
      for (var value : body.substring(colon + 2).split(", then ", -1)) {
        values.add(ANNOTATION.matcher(value).replaceFirst(""));
      }
      out.add(new Line(subject, predicate, List.copyOf(values)));
    }
    return out;
  }

  /**
   * Whether a narration dates {@code claim}: a property line with its subject and predicate carries
   * its object tagged {@code [until ...]}.
   */
  static boolean dated(String text, String anchor, MemoryRecord claim) {
    var subject = key(claim.metadata().get(ClaimGraph.SUBJECT_KEY));
    var predicate = claim.metadata().get(ClaimGraph.PREDICATE_KEY);
    var object = claim.metadata().get(ClaimGraph.OBJECT_KEY);
    var all = text.split("\n");
    for (var i = 1; i < all.length; i++) {
      var line = all[i];
      if (!line.startsWith("  ")) {
        continue;
      }
      var body = line.substring(2);
      var colon = body.indexOf(": ");
      if (colon < 0) {
        continue;
      }
      var head = body.substring(0, colon);
      var space = head.lastIndexOf(' ');
      var lineSubject = space < 0 ? anchor : key(head.substring(0, space));
      var linePredicate = space < 0 ? head : head.substring(space + 1);
      if (!lineSubject.equals(subject) || !linePredicate.equals(predicate)) {
        continue;
      }
      for (var value : body.substring(colon + 2).split(", then ", -1)) {
        var matcher = ANNOTATION.matcher(value);
        if (matcher.find()
            && matcher.group(1).startsWith("until ")
            && value.substring(0, matcher.start()).equals(object)) {
          return true;
        }
      }
    }
    return false;
  }

  private static String key(String entity) {
    return entity == null ? "" : entity.trim().toLowerCase(Locale.ROOT).replace(' ', '-');
  }

  private static boolean current(MemoryRecord record) {
    return record.validity().isOpenValidity() && record.validity().isCurrentRecord();
  }
}
