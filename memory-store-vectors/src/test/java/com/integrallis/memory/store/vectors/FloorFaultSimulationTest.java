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
package com.integrallis.memory.store.vectors;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.erasure.ErasureCertificate;
import com.integrallis.memory.api.erasure.ErasureMethod;
import com.integrallis.memory.api.erasure.PurgeStatus;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.store.DocumentStore;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.vectors.storage.backend.HeapStorageBackend;
import com.integrallis.vectors.storage.backend.StorageBackend;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The object-store floor under randomized faults (#455 reviews): the acceptance test for the commit
 * protocol, the local-copy rules and writer fencing, rather than one test per defect found.
 *
 * <p><b>Processes.</b> One writer (a floor with a real {@link Memory} over it), crashed and
 * restarted at random; a failover writer on another directory that takes over, after which the old
 * directory comes back (sometimes holding a compaction it never shipped); a second process sharing
 * the writer's id through a copied directory or a restored marker; and stale writers.
 *
 * <p><b>Backend faults</b> (one-shot, armed before a commit or a purge): a put that fails before
 * applying; a conditional put that fails before applying, applies and then throws, applies and then
 * answers 412, or applies late (before the read-back, or before the next conditional put, even in a
 * later process); a listing that misses a key. Fire counts per kind are printed after the run, and
 * every kind must fire at least once.
 *
 * <p><b>Operations</b>: raw writes and deletes on the record, session and attachment logs; memories
 * remembered and erased through the real {@code Memory}, with and without an immediate purge;
 * erasures of raw segments (deletion, ledger entry, compaction); compactions of any log; commits;
 * crashes; power cuts that drop any log's unsynced tail (the ledger forces every write, so it has
 * none; a torn final ledger record is refused by {@code FileErasureLedger} by design and is not
 * simulated); restores into empty directories.
 *
 * <p><b>Invariants</b>, checked at every reopen and restore: (1) a write the floor committed (a
 * {@code commit()} that returned) is never lost; (2) an erased subject is never readable: through
 * the real restore guard of a {@code Memory} opened over the reopened or restored directory, and on
 * disk, where a log compacted after an erasure never holds the erased bytes again and, after a
 * purge, neither does any object in the bucket; (3) the writer never fences itself, while a process
 * sharing its id, a stale writer, and an old directory coming back over a newer writer are fenced
 * or refused; (4) after a commit that shipped everything the lag is zero; (5) the bucket always
 * opens and restores.
 *
 * <p><b>Runs.</b> CI: {@code floor.sim.seeds} seeds (default 12) of {@code floor.sim.steps} steps
 * (default 45), plus {@link #REGRESSION_SEEDS}. Longer: {@code -Pfloor.sim.seeds=300
 * -Pfloor.sim.steps=80}. {@code tools/floor-mutations/mutate.sh} reintroduces each defect the
 * reviews found (E1, E3, F1, F2) and checks that at least one CI seed fails.
 */
class FloorFaultSimulationTest {

  @TempDir Path dir;

  /**
   * Seeds (at 80 steps) that failed during this round's own 300-seed run before its last two fixes:
   * a commit in flight against an empty bucket landing after the restart fenced the writer (129),
   * and a dead process's late commit landing during a failover fenced the new writer (127, 337,
   * 348).
   */
  static final long[] REGRESSION_SEEDS = {127, 129, 337, 348};

  static final Map<Faulty.Fault, AtomicInteger> FIRED = new EnumMap<>(Faulty.Fault.class);

  static {
    for (var fault : Faulty.Fault.values()) {
      FIRED.put(fault, new AtomicInteger());
    }
  }

  static Stream<Arguments> seeds() {
    var count = Integer.getInteger("floor.sim.seeds", 12);
    var first = Long.getLong("floor.sim.firstSeed", 1L);
    var steps = Integer.getInteger("floor.sim.steps", 45);
    return Stream.concat(
        LongStream.of(REGRESSION_SEEDS).mapToObj(seed -> Arguments.of(seed, 80)),
        LongStream.range(first, first + count).mapToObj(seed -> Arguments.of(seed, steps)));
  }

  @AfterAll
  static void everyFaultFired() {
    var report = new StringBuilder("[FloorFaultSimulationTest] faults fired:");
    FIRED.forEach((fault, count) -> report.append(' ').append(fault).append('=').append(count));
    System.out.println(report);
    var chosen = System.getProperty("floor.sim.seeds") != null;
    for (var entry : FIRED.entrySet()) {
      if (entry.getKey() == Faulty.Fault.NONE) {
        continue;
      }
      if (chosen) {
        if (entry.getValue().get() == 0) {
          System.out.println(
              "[FloorFaultSimulationTest] WARNING: " + entry.getKey() + " never fired in this run");
        }
      } else {
        assertThat(entry.getValue().get()).as("times " + entry.getKey() + " fired").isPositive();
      }
    }
  }

  @ParameterizedTest(name = "seed {0}, {1} steps")
  @MethodSource("seeds")
  void theInvariantsHoldUnderRandomFaults(long seed, int steps) throws Exception {
    var sim = new Sim(seed, dir.resolve("seed-" + seed));
    try {
      for (var step = 0; step < steps; step++) {
        sim.step(step);
      }
      sim.restoreCheck("final");
    } catch (AssertionError | RuntimeException e) {
      throw new AssertionError(
          "seed " + seed + " failed; operations so far:\n  " + String.join("\n  ", sim.log), e);
    } finally {
      sim.shutdown();
    }
  }

  // ------------------------------------------------------------------ the simulation

  static final List<String> LOGS = List.of("memories", "sessions", "attachments");
  static final int SEGMENTS = 6;
  static final int SUBJECTS = 3;

  static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[8];
          vector[Math.floorMod(text.hashCode(), 8)] = 1;
          vector[Math.floorMod(text.length(), 8)] += 0.5f;
          return vector;
        }

        @Override
        public int dimension() {
          return 8;
        }
      };

  static final class Sim {
    final Random random;
    final Path root;
    final HeapStorageBackend heap = new HeapStorageBackend();
    final Faulty faulty;
    final List<String> log = new ArrayList<>();
    int dirs;
    long sequence;
    Path writerDir;
    ObjectStoreFloor floor;
    Memory memory;

    /** Every value each raw key ("log|key") has had, in order; null for a deletion. */
    final Map<String, List<String>> history = new TreeMap<>();

    /** The history index each raw key had when a commit last returned. */
    final Map<String, Integer> committed = new HashMap<>();

    final Set<Integer> erased = new HashSet<>();
    final Set<Integer> purged = new HashSet<>();
    final Set<Integer> erasureShipped = new HashSet<>();
    final Map<Integer, Set<String>> erasedValues = new HashMap<>();

    /** Per directory and log: erased values a compaction there removed from the file. */
    final Map<Path, Map<String, Set<String>>> scrubbed = new HashMap<>();

    /** Per directory and log: the length known to be on the device. */
    final Map<Path, Map<String, Long>> synced = new HashMap<>();

    /** Memory subjects: erased ones, and those whose erasure is known to be in the bucket. */
    final Set<Integer> subjectsErased = new HashSet<>();

    final Set<Integer> subjectsErasureShipped = new HashSet<>();

    Sim(long seed, Path root) throws IOException {
      this.random = new Random(seed);
      this.root = root;
      this.faulty = new Faulty(heap, random);
      this.writerDir = newDir();
      openWriter();
    }

    Path newDir() {
      return root.resolve("d" + (dirs++));
    }

    ObjectStoreFloor.Builder builder(StorageBackend backend, Path directory) {
      return ObjectStoreFloor.builder(backend, "sim/", directory)
          .commitInterval(Duration.ZERO)
          .retryWithBackoff(false)
          .ledgerCommitWait(Duration.ofSeconds(5));
    }

    void openWriter() {
      floor = builder(faulty, writerDir).open();
      memory = memoryOver(floor);
      noteSynced(writerDir);
    }

    static Memory memoryOver(ObjectStoreFloor storage) {
      return Memory.builder()
          .embedder(EMBEDDER)
          .vectorIndex(new BruteForceVectorIndex(EMBEDDER.dimension()))
          .persistentIn(storage)
          .purgeScheduling(false)
          .build();
    }

    void noteSynced(Path directory) {
      var lengths = synced.computeIfAbsent(directory, d -> new HashMap<>());
      for (var name : LOGS) {
        lengths.put(name, size(directory.resolve(name + ".log")));
      }
    }

    DocumentStore store(ObjectStoreFloor of, String name) {
      return switch (name) {
        case "memories" -> of.documentStore();
        case "sessions" -> of.sessionStore();
        default -> of.attachmentStore();
      };
    }

    void step(int step) throws Exception {
      var roll = random.nextInt(100);
      if (roll < 30) {
        write();
      } else if (roll < 48) {
        commit();
      } else if (roll < 54) {
        eraseRaw();
      } else if (roll < 60) {
        subject();
      } else if (roll < 65) {
        compact();
      } else if (roll < 75) {
        crash();
      } else if (roll < 82) {
        restoreCheck("step " + step);
      } else if (roll < 84) {
        if (random.nextBoolean()) {
          lateApplyAcrossARestart();
        } else {
          eraseTailThenCrash();
        }
      } else if (roll < 88) {
        failover();
      } else if (roll < 93) {
        shareWriterId();
      } else {
        zombie();
      }
    }

    void write() {
      var segment = random.nextInt(SEGMENTS);
      if (erased.contains(segment)) {
        return; // an erased segment is never written again
      }
      var name = LOGS.get(random.nextInt(LOGS.size()));
      var key = "raw:seg" + segment + ":k" + random.nextInt(4);
      var values = history.computeIfAbsent(name + "|" + key, k -> new ArrayList<>());
      if (!values.isEmpty() && random.nextInt(8) == 0) {
        store(floor, name).delete(key);
        values.add(null);
        log.add("delete " + name + "|" + key);
      } else {
        var value = "v" + (++sequence) + "-" + key;
        store(floor, name).put(key, value);
        values.add(value);
        log.add("put " + name + "|" + key + "=" + value);
      }
    }

    void commit() {
      var fault = faulty.arm();
      log.add("commit with fault " + fault);
      try {
        floor.commit();
        faulty.disarm();
        markCommitted();
        assertThat(floor.lag()).as("lag after a commit that shipped everything").isZero();
        assertThat(floor.lagBytes()).as("bytes behind after a full commit").isZero();
      } catch (RuntimeException e) {
        faulty.disarm();
        assertThat(String.valueOf(e.getMessage()))
            .as("the writer fenced itself")
            .doesNotContain("another writer");
        log.add("  commit threw: " + e.getMessage());
      }
    }

    /**
     * E1: a commit whose conditional put is still in flight when the process dies, and lands after
     * the restart, just before the new process's first conditional put. It is this directory's own
     * commit and must not fence the restarted writer.
     */
    void lateApplyAcrossARestart() throws IOException {
      floor.documentStore().put("live:" + (++sequence), "in flight when the process dies");
      faulty.armLate();
      try {
        floor.commit();
      } catch (RuntimeException expected) {
        log.add("  in-flight commit threw: " + expected.getMessage());
      }
      // G1: more attempts before the crash, refused before sending or left in flight too; any
      // one of the requests still in flight may be the one that lands later.
      for (var extra = random.nextInt(3); extra > 0; extra--) {
        floor.documentStore().put("live:" + (++sequence), "another attempt before the crash");
        if (random.nextBoolean()) {
          faulty.armRefused();
        } else {
          faulty.armLate();
        }
        try {
          floor.commit();
        } catch (RuntimeException expected) {
          log.add("  extra attempt threw: " + expected.getMessage());
        }
      }
      faulty.disarm();
      log.add("crash with a commit in flight");
      floor.abandon();
      if (random.nextBoolean()) {
        faulty.landLateNow(); // a request in flight lands while the process is down
        log.add("  a request in flight landed while the process was down");
      }
      openWriter();
      reconcile();
      floor.documentStore().put("live:" + (++sequence), "after the restart");
      try {
        floor.commit(); // the old process's put lands just before this one's
        markCommitted();
      } catch (RuntimeException e) {
        assertThat(String.valueOf(e.getMessage()))
            .as("the restarted writer fenced itself on its own late commit")
            .doesNotContain("another writer");
        log.add("  commit after restart threw: " + e.getMessage());
      }
    }

    int tails;

    /**
     * E3: an erasure whose compaction drops the log's tail, a crash before that compaction is
     * shipped, and a reopen. The log is compacted first and the erased record is the last one
     * written under a key that sorts last, so the compaction's output is byte for byte the start of
     * what the bucket holds (without the incarnation record, a lost tail): the erased bytes must
     * not come back to the disk.
     */
    void eraseTailThenCrash() throws IOException {
      var memories = floor.documentStore();
      memories.compact();
      var index = 100 + (++tails);
      var key = "~tail:" + index;
      var value = "secret-" + (++sequence) + "-" + key;
      memories.put(key, value);
      try {
        floor.commit();
        markCommitted();
      } catch (RuntimeException e) {
        assertThat(String.valueOf(e.getMessage())).doesNotContain("another writer");
        log.add("  tail commit threw: " + e.getMessage());
        return;
      }
      memories.delete(key);
      floor.erasureLedger().record(certificate(index));
      memories.compact();
      scrubbed
          .computeIfAbsent(writerDir, d -> new HashMap<>())
          .computeIfAbsent("memories", n -> new HashSet<>())
          .add(value);
      noteSynced(writerDir);
      log.add("erase tail " + key + ", compact, crash before shipping");
      floor.abandon();
      openWriter();
      checkWriter("reopen after a tail-dropping erasure compaction");
      reconcile();
    }

    void markCommitted() {
      for (var entry : history.entrySet()) {
        committed.put(entry.getKey(), entry.getValue().size() - 1);
      }
      erasureShipped.addAll(erased);
      subjectsErasureShipped.addAll(subjectsErased);
    }

    /** A raw segment erased: deleted in every log, recorded in the ledger, logs compacted. */
    void eraseRaw() {
      var candidates = new ArrayList<Integer>();
      for (var segment = 0; segment < SEGMENTS; segment++) {
        if (!erased.contains(segment)) {
          candidates.add(segment);
        }
      }
      if (candidates.isEmpty()) {
        return;
      }
      var segment = candidates.get(random.nextInt(candidates.size()));
      var values = erasedValues.computeIfAbsent(segment, s -> new HashSet<>());
      for (var entry : history.entrySet()) {
        var name = entry.getKey().substring(0, entry.getKey().indexOf('|'));
        var key = entry.getKey().substring(name.length() + 1);
        if (key.startsWith("raw:seg" + segment + ":")) {
          for (var value : entry.getValue()) {
            if (value != null) {
              values.add(value);
            }
          }
          if (store(floor, name).contains(key)) {
            store(floor, name).delete(key);
            entry.getValue().add(null);
          }
        }
      }
      erased.add(segment);
      floor.erasureLedger().record(certificate(segment));
      if ("committed".equals(floor.describe().get("erasureLedger"))) {
        erasureShipped.add(segment);
      }
      log.add("erase raw seg" + segment);
      // The erasure's compaction; a purge follows only sometimes, so an unshipped, tail-dropping
      // compaction followed by a crash is generated too.
      for (var name : LOGS) {
        store(floor, name).compact();
        scrubbed
            .computeIfAbsent(writerDir, d -> new HashMap<>())
            .computeIfAbsent(name, n -> new HashSet<>())
            .addAll(values);
      }
      noteSynced(writerDir);
      if (random.nextBoolean()) {
        purge(segment);
      }
    }

    void purge(int segment) {
      var fault = random.nextInt(3) == 0 ? faulty.arm() : "NONE";
      try {
        floor.purgeHistory();
        faulty.disarm();
        purged.add(segment);
        markCommitted();
        log.add("  purged (fault " + fault + ")");
      } catch (RuntimeException e) {
        faulty.disarm();
        assertThat(String.valueOf(e.getMessage())).doesNotContain("another writer");
        log.add("  purge threw (fault " + fault + "): " + e.getMessage());
      }
    }

    /** A memory remembered, or erased (sometimes purged), through the real Memory. */
    void subject() {
      var subject = random.nextInt(SUBJECTS);
      var scope = MemoryScope.of("t", "subj" + subject);
      var who = Principal.user("subj" + subject, "t");
      if (subjectsErased.contains(subject)) {
        return;
      }
      if (random.nextInt(3) > 0) {
        var id = "m" + (++sequence);
        memory.remember(
            who,
            MemoryRecord.create(
                id,
                scope,
                "semantic",
                "subject " + subject + " fact " + sequence,
                Map.of("subject", "subj" + subject, "predicate", "note", "authority", "HUMAN"),
                Instant.now()));
        log.add("remember subj" + subject + " " + id);
        return;
      }
      memory.erase(who, scope, "DSAR-" + subject);
      subjectsErased.add(subject);
      if ("committed".equals(floor.describe().get("erasureLedger"))) {
        subjectsErasureShipped.add(subject);
      }
      log.add("erase subj" + subject);
      if (random.nextBoolean()) {
        try {
          memory.purgePending();
          markCommitted();
          log.add("  purged pending");
        } catch (RuntimeException e) {
          assertThat(String.valueOf(e.getMessage())).doesNotContain("another writer");
          log.add("  purgePending threw: " + e.getMessage());
        }
      }
    }

    void compact() {
      var name = LOGS.get(random.nextInt(LOGS.size()));
      store(floor, name).compact();
      noteSynced(writerDir);
      log.add("compact " + name);
    }

    /** The writer process dies; sometimes a power cut drops a log's unsynced tail. */
    void crash() throws IOException {
      log.add("crash (bucket " + bucketHead() + ")");
      floor.abandon();
      powerCut(writerDir);
      openWriter();
      checkWriter("reopen");
      reconcile();
    }

    void powerCut(Path directory) throws IOException {
      if (random.nextInt(3) != 1) {
        return;
      }
      var lengths = synced.getOrDefault(directory, Map.of());
      for (var name : LOGS) {
        var file = directory.resolve(name + ".log");
        var keep = lengths.getOrDefault(name, 0L);
        if (random.nextBoolean() && size(file) > keep) {
          try (var channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
            channel.truncate(keep);
          }
          log.add("  power cut: " + name + ".log back to " + keep + " bytes");
        }
      }
    }

    /** Invariants over the live writer after it was reopened. */
    void checkWriter(String when) throws IOException {
      check(floor, when);
      for (var subject : subjectsErased) {
        assertThat(memory.engine().records(MemoryScope.of("t", "subj" + subject)))
            .as("erased subj" + subject + " readable through the restore guard (" + when + ")")
            .isEmpty();
      }
      scanDisk(writerDir, when);
    }

    /** Invariant 2 on disk: a log compacted after an erasure never holds the erased bytes again. */
    void scanDisk(Path directory, String when) throws IOException {
      var byLog = scrubbed.getOrDefault(directory, Map.of());
      for (var entry : byLog.entrySet()) {
        var file = directory.resolve(entry.getKey() + ".log");
        if (!Files.exists(file)) {
          continue;
        }
        var text = Files.readString(file, StandardCharsets.UTF_8);
        for (var value : entry.getValue()) {
          assertThat(text)
              .as(
                  "erased "
                      + value
                      + " readable on disk in "
                      + entry.getKey()
                      + ".log ("
                      + when
                      + ")")
              .doesNotContain(value);
        }
      }
    }

    /** After a reopen, writes a crash took (never committed) leave the history. */
    void reconcile() {
      for (var entry : history.entrySet()) {
        var name = entry.getKey().substring(0, entry.getKey().indexOf('|'));
        var key = entry.getKey().substring(name.length() + 1);
        var values = entry.getValue();
        var value = store(floor, name).get(key).orElse(null);
        var keep = -1;
        for (var i = values.size() - 1; i >= 0; i--) {
          if (java.util.Objects.equals(values.get(i), value)) {
            keep = i;
            break;
          }
        }
        if (keep < 0) {
          values.clear();
          if (value != null) {
            values.add(value);
          }
          committed.remove(entry.getKey());
        } else {
          values.subList(keep + 1, values.size()).clear();
          if (committed.getOrDefault(entry.getKey(), -1) > keep) {
            committed.put(entry.getKey(), keep);
          }
        }
      }
    }

    /** Invariant 1 (raw logs) and the raw half of invariant 2 over an opened floor. */
    void check(ObjectStoreFloor opened, String when) {
      var ledgerSegments = new HashSet<Integer>();
      for (var certificate : opened.erasureLedger().entries()) {
        var scope = certificate.segment().scopeId();
        if (scope.startsWith("seg")) {
          ledgerSegments.add(Integer.parseInt(scope.substring(3)));
        }
      }
      for (var entry : history.entrySet()) {
        var name = entry.getKey().substring(0, entry.getKey().indexOf('|'));
        var key = entry.getKey().substring(name.length() + 1);
        var segment = Integer.parseInt(key.substring(7, key.indexOf(':', 7)));
        var value = store(opened, name).get(key);
        if (erased.contains(segment)) {
          if (purged.contains(segment) || !ledgerSegments.contains(segment)) {
            // Purged, or the ledger that would re-erase it is absent: it must simply be gone,
            // unless
            // the erasure never reached the bucket (a restore then legitimately predates it).
            if (purged.contains(segment) || erasureShipped.contains(segment)) {
              assertThat(value)
                  .as("erased " + name + "|" + key + " readable (" + when + ")")
                  .isEmpty();
            }
          }
          continue;
        }
        var values = entry.getValue();
        var floorIndex = committed.getOrDefault(entry.getKey(), -1);
        var ok = floorIndex < 0 && value.isEmpty();
        for (var i = Math.max(0, floorIndex); i < values.size() && !ok; i++) {
          ok = value.isEmpty() ? values.get(i) == null : value.get().equals(values.get(i));
        }
        assertThat(ok)
            .as(
                "committed write lost for "
                    + entry.getKey()
                    + " ("
                    + when
                    + "): has "
                    + value
                    + ", committed index "
                    + floorIndex
                    + " of "
                    + values)
            .isTrue();
      }
    }

    /** Invariants 1, 2 and 5 over a restore from the bucket alone. */
    void restoreCheck(String when) throws IOException {
      var target = newDir();
      ObjectStoreFloor restored;
      try {
        restored = builder(heap, target).open();
      } catch (RuntimeException e) {
        throw new AssertionError("the bucket cannot be restored (" + when + ")", e);
      }
      long generation;
      try {
        check(restored, "restore " + when);
        generation = restored.currentGeneration();
      } finally {
        restored.abandon();
      }
      // The memory half: a copy of the bucket's current generation, opened by a real Memory,
      // whose restore guard runs before it serves anything.
      if (generation >= 0) {
        var copy = newDir();
        ObjectStoreFloor.restoreAt(heap, "sim/", generation, copy);
        try (var reader =
            Memory.builder()
                .embedder(EMBEDDER)
                .vectorIndex(new BruteForceVectorIndex(EMBEDDER.dimension()))
                .persistentIn(copy)
                .purgeScheduling(false)
                .build()) {
          for (var subject : subjectsErasureShipped) {
            assertThat(reader.engine().records(MemoryScope.of("t", "subj" + subject)))
                .as("erased subj" + subject + " readable after a restore (" + when + ")")
                .isEmpty();
          }
        }
      }
      // After a purge, no object in the bucket holds the purged segment's bytes.
      for (var segment : purged) {
        for (var key : heap.list("")) {
          var bytes = new String(heap.get(key), StandardCharsets.UTF_8);
          for (var value : erasedValues.getOrDefault(segment, Set.of())) {
            assertThat(bytes)
                .as("purged " + value + " still in the bucket at " + key + " (" + when + ")")
                .doesNotContain(value);
          }
        }
      }
      log.add("restore check " + when + " ok");
    }

    /**
     * F1: the writer's machine fails over to another directory, which commits; then the old
     * directory comes back, sometimes holding a compaction it never shipped. It must be refused or
     * must not lose the new writer's commits.
     */
    void failover() throws IOException {
      var old = writerDir;
      if (random.nextBoolean()) {
        var name = LOGS.get(random.nextInt(LOGS.size()));
        store(floor, name).compact(); // never shipped
        noteSynced(old);
        log.add("compact " + name + " (unshipped)");
      }
      log.add("failover from " + old.getFileName());
      floor.abandon();
      // A request the old process left in flight lands while the failover happens (before the new
      // writer opens), so the new writer is not fenced by a dead process's late commit.
      faulty.landLateNow();
      writerDir = newDir();
      openWriter();
      reconcile();
      for (var i = 0; i < 2; i++) {
        write();
      }
      advance(); // the new writer commits a change of its own: the bucket moves past the old head
      log.add(
          "  new writer " + writerDir.getFileName() + " committed (bucket " + bucketHead() + ")");
      floor.abandon();
      try {
        floor = builder(faulty, old).open();
      } catch (IllegalStateException refused) {
        log.add("  old directory refused: " + refused.getMessage());
        openWriter(); // the new writer carries on
        checkWriter("after the old directory was refused");
        return;
      }
      memory = memoryOver(floor);
      writerDir = old;
      log.add("  old directory " + old.getFileName() + " came back");
      checkWriter("old directory back");
      floor.commit();
      markCommitted();
      restoreCheck("after the old directory came back");
      reconcile();
    }

    /**
     * F2: a second process with this writer's id (a copy of its directory, or of only its marker)
     * that opened before the writer's latest commit must be fenced at its own commit.
     */
    void shareWriterId() throws Exception {
      floor.commit();
      markCommitted();
      var copy = newDir();
      Files.createDirectories(copy);
      var markerOnly = random.nextBoolean();
      try (var files = Files.walk(writerDir)) {
        for (var source : files.toList()) {
          var name = source.getFileName().toString();
          if (Files.isDirectory(source)
              || name.equals("writer.lock")
              || (markerOnly && !name.equals(ObjectStoreFloor.MARKER))) {
            continue;
          }
          var target = copy.resolve(writerDir.relativize(source).toString());
          Files.createDirectories(target.getParent());
          Files.copy(source, target);
        }
      }
      var twin = builder(faulty, copy).open();
      log.add((markerOnly ? "restored marker in " : "copied directory to ") + copy.getFileName());
      if (random.nextBoolean()) {
        twinCommitsFirst(twin, copy);
        return;
      }
      try {
        advance();
        twin.documentStore().put("twin:x", "from the process sharing the writer id");
        try {
          twin.commit();
          throw new AssertionError("a process sharing the writer id committed over the writer");
        } catch (IllegalStateException fenced) {
          assertThat(fenced.getMessage()).contains("another writer");
        }
        log.add("  twin fenced");
      } finally {
        twin.abandon();
      }
    }

    /**
     * The twin commits first: first to commit wins. The writer is then fenced at its next commit
     * and the twin carries on as the writer; every write committed before is in the twin's state.
     */
    void twinCommitsFirst(ObjectStoreFloor twin, Path copy) throws IOException {
      twin.documentStore().put("twin:" + (++sequence), "the twin commits first");
      twin.commit(); // the twin opened on the current head: it wins
      log.add("  twin committed first");
      floor.documentStore().put("live:" + (++sequence), "the writer, too late");
      try {
        floor.commit();
        throw new AssertionError("the writer committed after a twin with its id had committed");
      } catch (IllegalStateException fenced) {
        assertThat(fenced.getMessage()).contains("another writer");
      }
      log.add("  writer fenced; the twin carries on as the writer");
      floor.abandon();
      twin.abandon();
      writerDir = copy;
      openWriter();
      checkWriter("the twin carries on");
      reconcile();
      restoreCheck("after the twin won");
    }

    void zombie() {
      var zombieDir = newDir();
      var zombie = builder(heap, zombieDir).open();
      try {
        advance();
        zombie.documentStore().put("zombie:x", "from a stale writer");
        try {
          zombie.commit();
          throw new AssertionError("a stale writer committed over the live one");
        } catch (IllegalStateException fenced) {
          assertThat(fenced.getMessage()).contains("another writer");
        }
        log.add("zombie fenced");
      } catch (RuntimeException e) {
        assertThat(String.valueOf(e.getMessage())).doesNotContain("the writer fenced");
        if (String.valueOf(e.getMessage()).contains("another writer")
            && !String.valueOf(e.getMessage()).contains("zombie")) {
          // the live writer's own commit must never be the one fenced
          throw new AssertionError("the writer was fenced during a zombie step", e);
        }
        log.add("zombie step threw " + e.getMessage());
      } finally {
        zombie.abandon();
      }
    }

    /** The writer commits a change of its own, so the manifest moves past what others opened on. */
    void advance() {
      floor.documentStore().put("live:" + (++sequence), "the writer moves on");
      floor.commit();
      markCommitted();
    }

    String bucketHead() {
      try {
        var stored = ((StorageBackend) heap).getWithEtag("sim/MANIFEST");
        if (stored == null) {
          return "empty";
        }
        var manifest =
            com.integrallis.vectors.storage.manifest.StorageManifest.decode(stored.value());
        return "gen " + manifest.generation() + " by " + manifest.writer();
      } catch (IOException e) {
        return "unreadable";
      }
    }

    void shutdown() {
      try {
        floor.abandon();
      } catch (RuntimeException ignored) {
        // best effort
      }
    }

    static long size(Path file) {
      try {
        return Files.exists(file) ? Files.size(file) : 0;
      } catch (IOException e) {
        throw new java.io.UncheckedIOException(e);
      }
    }

    ErasureCertificate certificate(int segment) {
      var at = Instant.now();
      return new ErasureCertificate(
          MemoryScope.of("t", "seg" + segment),
          "req-seg" + segment,
          at,
          1,
          ErasureMethod.PHYSICAL_DELETE,
          "sim",
          OptionalInt.empty(),
          PurgeStatus.PENDING,
          at.plus(Duration.ofHours(24)),
          Optional.empty(),
          1,
          true);
    }
  }

  /** A real heap backend with one-shot faults, counted when they fire. */
  static final class Faulty implements StorageBackend {
    enum Fault {
      NONE,
      PUT_FAILS,
      CAS_FAILS_BEFORE,
      CAS_APPLIES_THEN_THROWS,
      CAS_APPLIES_THEN_412,
      CAS_APPLIES_LATE_BEFORE_READ_BACK,
      CAS_APPLIES_LATE_BEFORE_NEXT_CAS,
      LIST_MISSES_A_KEY
    }

    private final StorageBackend delegate;
    private final Random random;
    private volatile Fault armed = Fault.NONE;

    /** Requests still in flight (a client gave up on them); any one of them may land later. */
    private final List<Object[]> inFlight = new ArrayList<>();

    private boolean lateBeforeReadBack;

    Faulty(StorageBackend delegate, Random random) {
      this.delegate = delegate;
      this.random = random;
    }

    synchronized String arm() {
      var faults = Fault.values();
      var roll = random.nextInt(8);
      // A 412 after an applied put is weighted up: it must fire in every CI run, whatever the order
      // of steps around it.
      armed =
          roll == 0
              ? Fault.NONE
              : roll == 1 ? Fault.CAS_APPLIES_THEN_412 : faults[random.nextInt(faults.length)];
      return armed.name();
    }

    synchronized void landLateNow() throws IOException {
      landLate();
    }

    synchronized void armRefused() {
      armed = Fault.CAS_FAILS_BEFORE;
    }

    synchronized void armLate() {
      armed = Fault.CAS_APPLIES_LATE_BEFORE_NEXT_CAS;
    }

    synchronized void disarm() {
      armed = Fault.NONE;
    }

    private static void fired(Fault fault) {
      FIRED.get(fault).incrementAndGet();
    }

    /**
     * One request still in flight, chosen at random among them, lands (it may fail: etag moved).
     */
    private synchronized void landLate() throws IOException {
      if (!inFlight.isEmpty()) {
        var request = inFlight.remove(random.nextInt(inFlight.size()));
        delegate.conditionalPut((String) request[0], (byte[]) request[1], (String) request[2]);
        if (random.nextInt(3) == 0) {
          inFlight.clear(); // the rest are dropped by the network
        }
      }
    }

    @Override
    public synchronized void put(String key, byte[] value) throws IOException {
      if (armed == Fault.PUT_FAILS && !key.contains("/vectors/")) {
        armed = Fault.NONE;
        fired(Fault.PUT_FAILS);
        throw new IOException("put failed before applying");
      }
      delegate.put(key, value);
    }

    @Override
    public byte[] get(String key) throws IOException {
      return delegate.get(key);
    }

    @Override
    public synchronized StoredValue getWithEtag(String key) throws IOException {
      if (!inFlight.isEmpty() && lateBeforeReadBack && key.endsWith("MANIFEST")) {
        landLate();
      }
      return delegate.getWithEtag(key);
    }

    @Override
    public byte[] getRange(String key, long offset, int length) throws IOException {
      return delegate.getRange(key, offset, length);
    }

    @Override
    public synchronized List<String> list(String prefix) throws IOException {
      var keys = new ArrayList<>(delegate.list(prefix));
      if (armed == Fault.LIST_MISSES_A_KEY && !keys.isEmpty()) {
        armed = Fault.NONE;
        fired(Fault.LIST_MISSES_A_KEY);
        keys.remove(random.nextInt(keys.size()));
      }
      return keys;
    }

    @Override
    public void delete(String key) throws IOException {
      delegate.delete(key);
    }

    @Override
    public synchronized ConditionalPutResult conditionalPut(
        String key, byte[] value, String expectedEtag) throws IOException {
      if (!key.endsWith("MANIFEST")) {
        return delegate.conditionalPut(key, value, expectedEtag);
      }
      if (random.nextBoolean()) {
        landLate(); // a request still in flight may land just before this one, or later still
      }
      var fault = armed;
      switch (fault) {
        case CAS_FAILS_BEFORE -> {
          armed = Fault.NONE;
          fired(fault);
          throw new IOException("connection reset before the put was sent");
        }
        case CAS_APPLIES_THEN_THROWS -> {
          armed = Fault.NONE;
          fired(fault);
          delegate.conditionalPut(key, value, expectedEtag);
          throw new IOException("read timed out (the put was applied)");
        }
        case CAS_APPLIES_THEN_412 -> {
          armed = Fault.NONE;
          fired(fault);
          delegate.conditionalPut(key, value, expectedEtag);
          return new ConditionalPutResult(false, null);
        }
        case CAS_APPLIES_LATE_BEFORE_READ_BACK, CAS_APPLIES_LATE_BEFORE_NEXT_CAS -> {
          armed = Fault.NONE;
          fired(fault);
          inFlight.add(new Object[] {key, value, expectedEtag});
          lateBeforeReadBack = fault == Fault.CAS_APPLIES_LATE_BEFORE_READ_BACK;
          throw new IOException("read timed out (the request is still in flight)");
        }
        default -> {
          return delegate.conditionalPut(key, value, expectedEtag);
        }
      }
    }
  }
}
