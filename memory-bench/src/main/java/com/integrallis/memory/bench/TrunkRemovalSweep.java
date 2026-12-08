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

/**
 * E127 part B (#267): what each way of handling trunks costs and leaves behind when the claims they
 * compacted are deleted or forgotten. Protocol: {@code
 * benchmark-results/2026-11-08-removal-reaches-tier/README.md}.
 *
 * <p>Each segment of C10's datasets ({@link StaleTierSweep}'s loaders, embedder and admission) is
 * written, compacted into trunks with the server's defaults and stored as {@code TrunkService}
 * stores them. A seeded 10 % of the current claims is then removed, and every option is evaluated
 * from that one state: {@code none} and the two rebuilds are read without writing (a rebuild's
 * output is the list {@link ClaimTrunk#compact} returns), then {@code retire} is applied through
 * {@link TrunkRetirement#retireCiting}, the retirement memory-core performed when E127 ran, and
 * measured. Compaction reads claims only, so a rebuild after {@code retire} returns the same trunks
 * as one without it; the {@code retire-then-*} rows are measured from a compaction run after the
 * retirement.
 *
 * <p>Deterministic: no model, no network, no clock read; the wall time of each compaction is
 * recorded as indicative only. Arguments: output JSON, LongMemEval-S file, the MemoryAgentBench
 * claims export. System property {@code trunk.removal}: {@code delete} or {@code forget}.
 */
public final class TrunkRemovalSweep {

  static final long SEED = 20261108L;
  static final double SAMPLE = 0.10;
  static final int MAX_HOPS = 3;
  static final int MAX_CLAIMS = 40;
  private static final String WRITER = "trunk-removal";

  /**
   * Optional JSON-lines sink for every narrated match (E128's diagnosis of E127's {@code narrated}
   * check): system property {@code trunk.dumpNarrated} names the file. Off by default; when off,
   * nothing about the measurement changes. Only the options whose leak can be 0 are dumped ({@link
   * #DUMPED_OPTIONS}); the others narrate the removed claim by citation, and dumping their matches
   * ran to gigabytes. One line per (option, removed claim, current trunk) whose text matched,
   * carrying the removed claim, the trunk's anchor, the trunk lines containing the object string,
   * whether the object is the name of an entity the trunk cites as a subject, and the cited claims
   * that share the removed claim's subject or object.
   */
  private static java.io.BufferedWriter dump;

  private static String dumpContext = "";

  static final Set<String> DUMPED_OPTIONS =
      Set.of("retire", "rebuild-excluding-removed", "retire-then-rebuild-excluding-removed");

  private TrunkRemovalSweep() {}

  /**
   * Runs both datasets and writes the result JSON.
   *
   * @param args output JSON, LongMemEval-S file, MemoryAgentBench claims export
   * @throws IOException when a file cannot be read or written
   */
  public static void main(String[] args) throws IOException {
    if (args.length != 3) {
      throw new IllegalArgumentException(
          "usage: TrunkRemovalSweep <out.json> <longmemeval-s.json> <mab-cr-claims.json>");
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
    result.put("protocol", "benchmark-results/2026-11-08-removal-reaches-tier/README.md");
    result.put("removal", removal);
    result.put("seed", SEED);
    result.put("sample", SAMPLE);
    result.put("trunks", "strategy=fixed maxHops=" + MAX_HOPS + " maxClaims=" + MAX_CLAIMS);
    result.put("storePolicy", "off");
    result.put("embedder", "feature hashing, " + StaleTierSweep.DIMENSION + " dimensions");
    result.put("admission", "AdmissionSettings.defaults()");
    var dumpPath = System.getProperty("trunk.dumpNarrated", "");
    if (!dumpPath.isBlank()) {
      Files.createDirectories(Path.of(dumpPath).toAbsolutePath().getParent());
      dump = Files.newBufferedWriter(Path.of(dumpPath));
    }
    var data = new LinkedHashMap<String, Object>();
    for (var dataset : datasets) {
      var row = new LinkedHashMap<String, Object>(dataset.notes());
      var started = System.nanoTime();
      row.put("options", measure(dataset, removal));
      System.out.printf(
          Locale.ROOT,
          "%-20s done (%.1f s)%n",
          dataset.name(),
          (System.nanoTime() - started) / 1e9);
      data.put(dataset.name(), row);
    }
    result.put("datasets", data);
    if (dump != null) {
      dump.close();
      dump = null;
    }
    Files.createDirectories(out.toAbsolutePath().getParent());
    Files.writeString(
        out,
        new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT).writeValueAsString(result)
            + "\n");
  }

  /** Per option, summed over segments. */
  static final class Tally {
    long leak;
    long narrated;
    long trunksWritten;
    long trunksRetired;
    long claimRecordsRead;
    long claimsNarrated;
    long coverageLost;
    long compactNanos;

    Map<String, Object> toMap(long events) {
      var map = new LinkedHashMap<String, Object>();
      map.put("leak", leak);
      map.put("narrated", narrated);
      map.put("trunksWritten", trunksWritten);
      map.put("trunksRetired", trunksRetired);
      map.put("claimRecordsRead", claimRecordsRead);
      map.put("claimsNarrated", claimsNarrated);
      map.put("coverageLost", coverageLost);
      map.put("trunksWrittenPerEvent", perEvent(trunksWritten, events));
      map.put("trunksRetiredPerEvent", perEvent(trunksRetired, events));
      map.put("claimRecordsReadPerEvent", perEvent(claimRecordsRead, events));
      map.put("compactMillisIndicative", Math.round(compactNanos / 1e6));
      return map;
    }
  }

  private static Object perEvent(long count, long events) {
    return events == 0 ? null : Math.round((double) count / events * 100d) / 100d;
  }

  static final List<String> OPTIONS =
      List.of(
          "none",
          "retire",
          "rebuild",
          "rebuild-excluding-removed",
          "retire-then-rebuild",
          "retire-then-rebuild-excluding-removed");

  static Map<String, Object> measure(StaleTierSweep.Dataset dataset, String removal) {
    var tallies = new LinkedHashMap<String, Tally>();
    OPTIONS.forEach(option -> tallies.put(option, new Tally()));
    long segments = 0;
    long claims = 0;
    long removedTotal = 0;
    long trunksBuilt = 0;
    long events = 0;
    for (var segment : dataset.segments()) {
      var scope = MemoryScope.of("bench", segment.id());
      try (var store =
          new MemoryStore(
              new StaleTierSweep.DeflatedDocumentStore(),
              new BruteForceVectorIndex(StaleTierSweep.DIMENSION),
              null,
              RetrievalSettings.defaults())) {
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
        var built = compact(store, scope, last, record -> true, null);
        var trunkCounter = 0;
        for (var trunk : built) {
          store.admit(
              trunkRecord(scope, segment.id() + "-t" + ++trunkCounter, trunk, last),
              StaleTierSweep.HASHING.embed(trunk.narrative()),
              AdmissionSettings.defaults().withoutSemanticDedup(),
              MemoryGovernor.none(),
              last,
              com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                  "benchmark: writes the engine directly"));
        }
        trunksBuilt += built.size();
        segments++;

        // Current claims, in write order; a seeded 10 % (rounded up) is removed.
        var current = new ArrayList<String>();
        for (var write : segment.writes()) {
          if (!write.claim().isEmpty()) {
            store
                .get(scope, write.id())
                .filter(TrunkRemovalSweep::current)
                .ifPresent(r -> current.add(r.id()));
          }
        }
        claims += current.size();
        if (current.isEmpty()) {
          continue;
        }
        var shuffled = new ArrayList<>(current);
        Collections.shuffle(shuffled, new Random(SEED));
        var removed = new HashSet<>(shuffled.subList(0, (int) Math.ceil(current.size() * SAMPLE)));
        removedTotal += removed.size();
        events += removal.equals("delete") ? removed.size() : 1;
        var removeAt = last.plusSeconds(1);
        // Covered before: current claims cited by a current trunk, the removed ones left out.
        var coveredBefore = new HashSet<String>();
        currentTrunks(store, scope).forEach(t -> coveredBefore.addAll(Derivation.sourceIdsOf(t)));
        coveredBefore.removeAll(removed);
        coveredBefore.retainAll(current);
        for (var id : current) {
          if (!removed.contains(id)) {
            continue;
          }
          var claim =
              InvalidationClaim.of(
                      removeAt,
                      removal.equals("delete")
                          ? InvalidationReason.RETRACTED
                          : InvalidationReason.FORGOTTEN,
                      WRITER,
                      removeAt)
                  .withProvenance("trunk-removal sweep");
          if (removal.equals("delete")) {
            store.invalidate(scope, id, claim);
          } else {
            store.retireSelected(
                scope,
                id,
                claim,
                "forgotten by the trunk-removal sweep",
                com.integrallis.memory.api.provenance.WriteAuthority.HUMAN);
          }
        }
        var claimRecords = claimRecords(store, scope);

        // none: what main leaves current.
        var stored = currentTrunks(store, scope);
        dumpContext = dataset.name() + "|" + segment.id() + "|none";
        score(tallies.get("none"), store, scope, stored, removed, coveredBefore);

        // rebuild, and rebuild excluding removed claims: compacted, not written.
        for (var option : List.of("rebuild", "rebuild-excluding-removed")) {
          var tally = tallies.get(option);
          Predicate<MemoryRecord> included =
              option.equals("rebuild") ? record -> true : record -> !ClaimTrunk.removed(record);
          var rebuilt = asRecords(scope, compact(store, scope, removeAt, included, tally));
          dumpContext = dataset.name() + "|" + segment.id() + "|" + option;
          tally.trunksRetired += stored.size();
          tally.trunksWritten += rebuilt.size();
          tally.claimRecordsRead += claimRecords;
          score(tally, store, scope, rebuilt, removed, coveredBefore);
        }

        // retire, through the product's code; then a later rebuild of either kind.
        var retire = tallies.get("retire");
        var retired = TrunkRetirement.retireCiting(store, scope, removed, removeAt, WRITER);
        retire.trunksRetired += retired.size();
        dumpContext = dataset.name() + "|" + segment.id() + "|retire";
        score(retire, store, scope, currentTrunks(store, scope), removed, coveredBefore);
        for (var option : List.of("retire-then-rebuild", "retire-then-rebuild-excluding-removed")) {
          var tally = tallies.get(option);
          Predicate<MemoryRecord> included =
              option.endsWith("excluding-removed")
                  ? record -> !ClaimTrunk.removed(record)
                  : record -> true;
          var survivors = currentTrunks(store, scope);
          var rebuilt = asRecords(scope, compact(store, scope, removeAt, included, tally));
          dumpContext = dataset.name() + "|" + segment.id() + "|" + option;
          tally.trunksRetired += retired.size() + survivors.size();
          tally.trunksWritten += rebuilt.size();
          tally.claimRecordsRead += claimRecords;
          score(tally, store, scope, rebuilt, removed, coveredBefore);
        }
        System.err.printf(
            Locale.ROOT,
            "  %s %s: %d claims, %d removed, %d trunks, %d retired%n",
            dataset.name(),
            segment.id(),
            current.size(),
            removed.size(),
            built.size(),
            retired.size());
      }
    }
    var out = new LinkedHashMap<String, Object>();
    out.put("segments", segments);
    out.put("currentClaimsBeforeRemoval", claims);
    out.put("removedClaims", removedTotal);
    out.put("removalEvents", events);
    out.put("trunksBuilt", trunksBuilt);
    for (var entry : tallies.entrySet()) {
      out.put(entry.getKey(), entry.getValue().toMap(events));
    }
    return out;
  }

  private static List<ClaimTrunk.Trunk> compact(
      MemoryStore store,
      MemoryScope scope,
      Instant asOf,
      Predicate<MemoryRecord> included,
      Tally tally) {
    var started = System.nanoTime();
    var trunks =
        ClaimTrunk.compact(
            store, scope, TrunkStrategy.fixed(MAX_HOPS), MAX_HOPS, MAX_CLAIMS, asOf, included);
    if (tally != null) {
      tally.compactNanos += System.nanoTime() - started;
      tally.claimsNarrated += trunks.stream().mapToLong(t -> t.claims().size()).sum();
    }
    return trunks;
  }

  /** A trunk record as {@code TrunkService.rebuild} writes it: narrative and derivation trail. */
  private static MemoryRecord trunkRecord(
      MemoryScope scope, String id, ClaimTrunk.Trunk trunk, Instant at) {
    var metadata = new LinkedHashMap<String, String>();
    metadata.put(Derivation.DERIVED_FROM_KEY, String.join(",", trunk.sourceIds()));
    metadata.put(ClaimTrunk.ANCHOR_KEY, trunk.anchor());
    return MemoryRecord.create(id, scope, ClaimTrunk.TRUNK_TYPE, trunk.narrative(), metadata, at);
  }

  private static List<MemoryRecord> asRecords(MemoryScope scope, List<ClaimTrunk.Trunk> trunks) {
    var out = new ArrayList<MemoryRecord>(trunks.size());
    var n = 0;
    for (var trunk : trunks) {
      out.add(trunkRecord(scope, "rebuilt-" + ++n, trunk, Instant.EPOCH));
    }
    return out;
  }

  private static List<MemoryRecord> currentTrunks(MemoryStore store, MemoryScope scope) {
    return store.records(scope).stream()
        .filter(r -> ClaimTrunk.TRUNK_TYPE.equals(r.typeId()))
        .filter(TrunkRemovalSweep::current)
        .toList();
  }

  private static long claimRecords(MemoryStore store, MemoryScope scope) {
    return store.records(scope).stream()
        .filter(r -> r.metadata().containsKey(ClaimGraph.SUBJECT_KEY))
        .count();
  }

  /**
   * Leak: removed claims a current trunk cites. Narrated: removed claims whose object a current
   * trunk's text carries while no current claim it cites has that object. Coverage lost: claims
   * covered before that no current trunk cites now.
   */
  private static void score(
      Tally tally,
      MemoryStore store,
      MemoryScope scope,
      List<MemoryRecord> trunks,
      Set<String> removed,
      Set<String> coveredBefore) {
    var cited = new HashSet<String>();
    var leaked = new HashSet<String>();
    var narrated = new HashSet<String>();
    var records = new HashMap<String, MemoryRecord>();
    for (var trunk : trunks) {
      var sources = Derivation.sourceIdsOf(trunk);
      cited.addAll(sources);
      var liveObjects = new HashSet<String>();
      for (var source : sources) {
        var record = records.computeIfAbsent(source, id -> store.get(scope, id).orElse(null));
        if (record == null) {
          continue;
        }
        if (removed.contains(source)) {
          leaked.add(source);
        } else if (current(record)) {
          liveObjects.add(record.metadata().get(ClaimGraph.OBJECT_KEY));
        }
      }
      for (var id : removed) {
        var record = records.computeIfAbsent(id, key -> store.get(scope, key).orElse(null));
        var object = record == null ? null : record.metadata().get(ClaimGraph.OBJECT_KEY);
        if (object != null
            && !object.isBlank()
            && trunk.content().contains(object)
            && !liveObjects.contains(object)) {
          narrated.add(id);
          if (dump != null && DUMPED_OPTIONS.contains(dumpContext.split("\\|", 3)[2])) {
            dumpMatch(store, scope, trunk, sources, record, removed, records);
          }
        }
      }
    }
    tally.leak += leaked.size();
    tally.narrated += narrated.size();
    tally.coverageLost += coveredBefore.stream().filter(id -> !cited.contains(id)).count();
  }

  private static void dumpMatch(
      MemoryStore store,
      MemoryScope scope,
      MemoryRecord trunk,
      List<String> sources,
      MemoryRecord removedClaim,
      Set<String> removed,
      Map<String, MemoryRecord> records) {
    var context = dumpContext.split("\\|", 3);
    var line = new LinkedHashMap<String, Object>();
    line.put("dataset", context[0]);
    line.put("segment", context[1]);
    line.put("option", context[2]);
    line.put("removed", claimOf(removedClaim, removed));
    line.put("trunkId", trunk.id());
    line.put("anchor", trunk.metadata().get(ClaimTrunk.ANCHOR_KEY));
    var object = removedClaim.metadata().get(ClaimGraph.OBJECT_KEY);
    var subjectKey = entityKey(removedClaim.metadata().get(ClaimGraph.SUBJECT_KEY));
    line.put(
        "lines",
        java.util.Arrays.stream(trunk.content().split("\n"))
            .filter(l -> l.contains(object))
            .toList());
    line.put("headerHasObject", trunk.content().split("\n", 2)[0].contains(object));
    var cited = new ArrayList<Map<String, Object>>();
    var objectIsSubject = false;
    for (var source : sources) {
      var record = records.computeIfAbsent(source, id -> store.get(scope, id).orElse(null));
      if (record == null) {
        continue;
      }
      var s = entityKey(record.metadata().get(ClaimGraph.SUBJECT_KEY));
      objectIsSubject |= s.equals(entityKey(object));
      if (s.equals(subjectKey) || object.equals(record.metadata().get(ClaimGraph.OBJECT_KEY))) {
        cited.add(claimOf(record, removed));
      }
    }
    line.put("objectIsCitedSubject", objectIsSubject);
    line.put("cited", cited);
    try {
      dump.write(new ObjectMapper().writeValueAsString(line));
      dump.newLine();
    } catch (IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  private static String entityKey(String entity) {
    return entity == null ? "" : entity.trim().toLowerCase(Locale.ROOT).replace(' ', '-');
  }

  private static Map<String, Object> claimOf(MemoryRecord record, Set<String> removed) {
    var claim = new LinkedHashMap<String, Object>();
    claim.put("id", record.id());
    claim.put("subject", record.metadata().get(ClaimGraph.SUBJECT_KEY));
    claim.put("predicate", record.metadata().get(ClaimGraph.PREDICATE_KEY));
    claim.put("object", record.metadata().get(ClaimGraph.OBJECT_KEY));
    claim.put(
        "status",
        removed.contains(record.id())
            ? "removed"
            : current(record)
                ? "current"
                : "closed:"
                    + record.validity().invalidations().stream()
                        .map(c -> c.reason().name())
                        .distinct()
                        .sorted()
                        .reduce((a, b) -> a + "+" + b)
                        .orElse("NONE"));
    return claim;
  }

  private static boolean current(MemoryRecord record) {
    return record.validity().isOpenValidity() && record.validity().isCurrentRecord();
  }
}
