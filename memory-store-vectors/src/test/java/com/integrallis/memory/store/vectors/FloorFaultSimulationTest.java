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
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.vectors.storage.backend.HeapStorageBackend;
import com.integrallis.vectors.storage.backend.StorageBackend;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The object-store floor under randomized faults (#455 review): the acceptance test for the commit
 * protocol and the local-copy rules, rather than one test per defect found.
 *
 * <p>One writer process, crashed and restarted at random, and an occasional zombie writer, over a
 * backend whose puts and conditional puts fail before applying, apply and then fail, apply and then
 * answer 412, or apply late (after the caller gave up, before its read-back or its next attempt),
 * and whose listings sometimes miss a key. Operations: writes and deletes, erasures with their
 * purge, compactions, commits, crashes, power cuts that drop a log's unsynced tail (and a
 * compaction's unsynced rename with it), restores into empty directories, and stale writers.
 *
 * <p>Invariants, checked at every reopen and restore: (1) a write the floor committed (a {@code
 * commit()} that returned) is never lost; (2) an erased subject is never readable: never after its
 * purge, and never once the ledger holding its erasure is present (the memory re-applies it before
 * serving, as memory-facade's restore guard does; the simulation applies it the same way); (3) the
 * writer never fences itself, and a stale writer never commits; (4) after a commit that shipped
 * everything, the lag is zero; (5) the bucket can always be opened and restored.
 *
 * <p>CI runs {@code floor.sim.seeds} seeds (default 12) of {@code floor.sim.steps} steps (default
 * 45); {@code -Dfloor.sim.seeds=500 -Dfloor.sim.steps=200} is the long run. Vectors are not
 * simulated: their shipping is vectors' own, asynchronous, and tested in {@code
 * ObjectStoreFloorFaultsTest}.
 */
class FloorFaultSimulationTest {

  @TempDir Path dir;

  /**
   * Seeds (at 60 steps) that failed against the second review's head, 2cefb709, with self-fencing
   * tolerated so the run could go on: an erased subject readable after a restore (4, 21), a
   * committed write lost on reopen (15, 41, 57, 58), the writer's own directory refused (19). With
   * self-fencing an error, seeds 1, 2, 4, 9, 10 and 11 of the default run fail there first.
   */
  static final long[] REGRESSION_SEEDS = {4, 15, 19, 21, 41, 57, 58};

  static Stream<org.junit.jupiter.params.provider.Arguments> seeds() {
    var count = Integer.getInteger("floor.sim.seeds", 12);
    var first = Long.getLong("floor.sim.firstSeed", 1L);
    var steps = Integer.getInteger("floor.sim.steps", 45);
    return Stream.concat(
        LongStream.of(REGRESSION_SEEDS)
            .mapToObj(seed -> org.junit.jupiter.params.provider.Arguments.of(seed, 60)),
        LongStream.range(first, first + count)
            .mapToObj(seed -> org.junit.jupiter.params.provider.Arguments.of(seed, steps)));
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

  static final class Sim {
    final Random random;
    final Path root;
    final HeapStorageBackend heap = new HeapStorageBackend();
    final Faulty faulty;
    final List<String> log = new ArrayList<>();
    int dirs;
    Path writerDir;
    ObjectStoreFloor floor;
    long sequence;

    /** Every value each key has had, in order; null for a deletion. */
    final Map<String, List<String>> history = new TreeMap<>();

    /** The history index each key had when a commit last returned. */
    final Map<String, Integer> committed = new HashMap<>();

    final Set<Integer> purged = new HashSet<>();
    final Set<Integer> erased = new HashSet<>();
    final Set<Integer> erasureShipped = new HashSet<>();
    long syncedMemories;

    Sim(long seed, Path root) throws IOException {
      this.random = new Random(seed);
      this.root = root;
      this.faulty = new Faulty(heap, random);
      this.writerDir = newDir();
      this.floor = openWriter();
    }

    Path newDir() {
      return root.resolve("d" + (dirs++));
    }

    ObjectStoreFloor openWriter() {
      return ObjectStoreFloor.builder(faulty, "sim/", writerDir)
          .commitInterval(Duration.ZERO)
          .retryWithBackoff(false)
          .ledgerCommitWait(Duration.ofSeconds(5))
          .open();
    }

    void step(int step) throws Exception {
      var roll = random.nextInt(100);
      if (roll < 38) {
        write();
      } else if (roll < 60) {
        commit();
      } else if (roll < 68) {
        erase();
      } else if (roll < 73) {
        compact();
      } else if (roll < 85) {
        crash();
      } else if (roll < 93) {
        restoreCheck("step " + step);
      } else {
        zombie();
      }
    }

    void write() {
      var segment = random.nextInt(6);
      if (erased.contains(segment)) {
        return; // an erased segment is never written again in the simulation
      }
      var key = "seg" + segment + ":k" + random.nextInt(5);
      var values = history.computeIfAbsent(key, k -> new ArrayList<>());
      if (!values.isEmpty() && random.nextInt(8) == 0) {
        floor.documentStore().delete(key);
        values.add(null);
        log.add("delete " + key);
      } else {
        var value = "v" + (++sequence) + "-" + key;
        floor.documentStore().put(key, value);
        values.add(value);
        log.add("put " + key + "=" + value);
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

    void markCommitted() {
      for (var entry : history.entrySet()) {
        committed.put(entry.getKey(), entry.getValue().size() - 1);
      }
      for (var segment : erased) {
        erasureShipped.add(segment);
      }
    }

    void erase() {
      var candidates = new ArrayList<Integer>();
      for (var segment = 0; segment < 6; segment++) {
        if (!erased.contains(segment)) {
          candidates.add(segment);
        }
      }
      if (candidates.isEmpty()) {
        return;
      }
      var segment = candidates.get(random.nextInt(candidates.size()));
      for (var entry : history.entrySet()) {
        if (entry.getKey().startsWith("seg" + segment + ":")
            && floor.documentStore().contains(entry.getKey())) {
          floor.documentStore().delete(entry.getKey());
          entry.getValue().add(null);
        }
      }
      erased.add(segment);
      floor.erasureLedger().record(certificate(segment));
      if ("committed".equals(floor.describe().get("erasureLedger"))) {
        erasureShipped.add(segment);
      }
      log.add("erase seg" + segment);
      floor.documentStore().compact();
      syncedMemories = size(writerDir.resolve("memories.log"));
      var fault = random.nextInt(3) == 0 ? faulty.arm() : "none";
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

    void compact() {
      floor.documentStore().compact();
      syncedMemories = size(writerDir.resolve("memories.log"));
      log.add("compact");
    }

    void crash() throws IOException {
      var memoriesLog = writerDir.resolve("memories.log");
      var before = Files.exists(memoriesLog) ? Files.readAllBytes(memoriesLog) : new byte[0];
      floor.abandon();
      var power = random.nextInt(3);
      log.add(
          "  before crash: local memories.log "
              + size(memoriesLog)
              + " bytes, incarnation "
              + com.integrallis.memory.store.embedded.FileDocumentStore.incarnationOf(memoriesLog)
              + "; bucket "
              + bucketMemories());
      if (power == 1 && size(memoriesLog) > syncedMemories) {
        try (var channel = FileChannel.open(memoriesLog, StandardOpenOption.WRITE)) {
          channel.truncate(syncedMemories); // the unsynced tail never reached the disk
        }
        log.add("crash with power loss: memories.log cut to " + syncedMemories);
      } else {
        log.add("crash");
      }
      if (before.length >= 0) {
        // reopen the same directory
      }
      floor = openWriter();
      syncedMemories = size(memoriesLog);
      guard(floor);
      check(floor, "reopen", true);
      reconcile();
    }

    /**
     * After a reopen, writes a power cut took (never committed, so allowed to be lost) leave the
     * history: each key's history ends at the value the reopened store holds.
     */
    void reconcile() {
      for (var entry : history.entrySet()) {
        var key = entry.getKey();
        var values = entry.getValue();
        var value = floor.documentStore().get(key).orElse(null);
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
          committed.remove(key);
        } else {
          values.subList(keep + 1, values.size()).clear();
          if (committed.getOrDefault(key, -1) > keep) {
            committed.put(key, keep);
          }
        }
      }
    }

    /** Re-applies the ledger, as the memory built over the stores does before it serves. */
    void guard(ObjectStoreFloor opened) {
      for (var certificate : opened.erasureLedger().entries()) {
        var segment = Integer.parseInt(certificate.segment().scopeId().substring(3));
        for (var key : opened.documentStore().keysWithPrefix("seg" + segment + ":")) {
          opened.documentStore().delete(key);
          if (opened == floor) {
            history.get(key).add(null);
          }
        }
      }
    }

    void restoreCheck(String when) {
      var target = newDir();
      ObjectStoreFloor restored;
      try {
        restored =
            ObjectStoreFloor.builder(heap, "sim/", target)
                .commitInterval(Duration.ZERO)
                .retryWithBackoff(false)
                .open();
      } catch (RuntimeException e) {
        throw new AssertionError("the bucket cannot be restored (" + when + ")", e);
      }
      try {
        // Purged erasures must be gone before any guard runs.
        for (var segment : purged) {
          assertThat(restored.documentStore().keysWithPrefix("seg" + segment + ":"))
              .as("a purged segment restored (" + when + ")")
              .isEmpty();
        }
        var ledgerSegments = new HashSet<Integer>();
        for (var certificate : restored.erasureLedger().entries()) {
          ledgerSegments.add(Integer.parseInt(certificate.segment().scopeId().substring(3)));
        }
        for (var segment : erasureShipped) {
          assertThat(ledgerSegments)
              .as("a shipped erasure missing from a restored ledger (" + when + ")")
              .contains(segment);
        }
        check(restored, "restore " + when, false);
        log.add("restore check " + when + " ok");
      } finally {
        restored.abandon();
      }
    }

    /** Invariant 1 and 2 over an opened floor. */
    void check(ObjectStoreFloor opened, String when, boolean guarded) {
      var ledgerSegments = new HashSet<Integer>();
      for (var certificate : opened.erasureLedger().entries()) {
        ledgerSegments.add(Integer.parseInt(certificate.segment().scopeId().substring(3)));
      }
      for (var entry : history.entrySet()) {
        var key = entry.getKey();
        var segment = Integer.parseInt(key.substring(3, key.indexOf(':')));
        var value = opened.documentStore().get(key);
        if (erased.contains(segment)) {
          var hiddenByGuard = ledgerSegments.contains(segment);
          if (guarded || !hiddenByGuard) {
            assertThat(value).as("erased " + key + " readable (" + when + ")").isEmpty();
          }
          continue;
        }
        var values = entry.getValue();
        var floorIndex = committed.getOrDefault(key, -1);
        var ok = floorIndex < 0 && value.isEmpty();
        for (var i = Math.max(0, floorIndex); i < values.size() && !ok; i++) {
          ok = value.isEmpty() ? values.get(i) == null : value.get().equals(values.get(i));
        }
        assertThat(ok)
            .as(
                "committed write lost for "
                    + key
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

    void zombie() {
      var zombieDir = newDir();
      ObjectStoreFloor zombie;
      try {
        zombie =
            ObjectStoreFloor.builder(heap, "sim/", zombieDir)
                .commitInterval(Duration.ZERO)
                .retryWithBackoff(false)
                .open();
      } catch (RuntimeException e) {
        throw new AssertionError("a stale writer could not open the bucket", e);
      }
      try {
        // The writer moves on past the generation the zombie read...
        var key = "seg5:zombie-check";
        if (!erased.contains(5)) {
          var value = "v" + (++sequence) + "-" + key;
          floor.documentStore().put(key, value);
          history.computeIfAbsent(key, k -> new ArrayList<>()).add(value);
          floor.commit();
          markCommitted();
        } else {
          return;
        }
        // ...and the zombie, writing, must lose and must not damage the floor.
        zombie.documentStore().put("seg0:zombie", "from a stale writer");
        try {
          zombie.commit();
          throw new AssertionError("a stale writer committed over the live one");
        } catch (IllegalStateException fenced) {
          assertThat(fenced.getMessage()).contains("another writer");
        }
        log.add("zombie fenced");
      } catch (RuntimeException e) {
        assertThat(String.valueOf(e.getMessage())).doesNotContain("another writer");
        log.add("zombie step: writer commit threw " + e.getMessage());
      } finally {
        zombie.abandon();
      }
    }

    void shutdown() {
      try {
        floor.abandon();
      } catch (RuntimeException ignored) {
        // best effort
      }
    }

    String bucketMemories() {
      try {
        var stored = ((StorageBackend) heap).getWithEtag("sim/MANIFEST");
        if (stored == null) {
          return "none";
        }
        var manifest =
            com.integrallis.vectors.storage.manifest.StorageManifest.decode(stored.value());
        return "gen "
            + manifest.generation()
            + " memories.length "
            + manifest.entries().get("memories.length")
            + " by "
            + manifest.writer();
      } catch (IOException e) {
        return "unreadable";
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
      var at = Instant.parse("2026-01-01T00:00:00Z").plusSeconds(++sequence);
      return new ErasureCertificate(
          MemoryScope.of("t", "seg" + segment),
          "req-" + segment,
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

  /** A real heap backend with one-shot faults the simulation arms before a commit. */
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
    private String lateKey;
    private byte[] lateValue;
    private String lateEtag;
    private boolean lateBeforeReadBack;

    Faulty(StorageBackend delegate, Random random) {
      this.delegate = delegate;
      this.random = random;
    }

    synchronized String arm() {
      var faults = Fault.values();
      armed = random.nextInt(3) == 0 ? Fault.NONE : faults[random.nextInt(faults.length)];
      return armed.name();
    }

    synchronized void disarm() {
      armed = Fault.NONE;
    }

    private synchronized void landLate() throws IOException {
      if (lateKey != null) {
        delegate.conditionalPut(lateKey, lateValue, lateEtag); // may fail: the etag moved on
        lateKey = null;
      }
    }

    @Override
    public synchronized void put(String key, byte[] value) throws IOException {
      if (armed == Fault.PUT_FAILS && !key.contains("/vectors/")) {
        armed = Fault.NONE;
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
      if (lateKey != null && lateBeforeReadBack && key.equals(lateKey)) {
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
      landLate();
      var fault = armed;
      armed = Fault.NONE;
      switch (fault) {
        case CAS_FAILS_BEFORE -> throw new IOException("connection reset before the put was sent");
        case CAS_APPLIES_THEN_THROWS -> {
          delegate.conditionalPut(key, value, expectedEtag);
          throw new IOException("read timed out (the put was applied)");
        }
        case CAS_APPLIES_THEN_412 -> {
          delegate.conditionalPut(key, value, expectedEtag);
          return new ConditionalPutResult(false, null);
        }
        case CAS_APPLIES_LATE_BEFORE_READ_BACK, CAS_APPLIES_LATE_BEFORE_NEXT_CAS -> {
          lateKey = key;
          lateValue = value;
          lateEtag = expectedEtag;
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
