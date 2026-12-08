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

import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Asynchronous erasure (#317, owner decision 2026-11-09): an erase call hides its segment at once,
 * and one background pass later purges every pending segment and writes a completion record.
 * Protocol: {@code benchmark-results/2026-11-09-erasure-cost/README.md}.
 *
 * <p>Each <em>pulse</em> hides P segments through {@link Memory#erase} (each call timed, with one
 * write, session-append and recall probe 50 ms into it), then runs the purge once while probe
 * rounds fire every {@code --probe-period-ms} until it returns. Pulses run for every P in {@code
 * --pending} (for example {@code 1,10,100,1000}), {@code --reps} times each, in a seeded order.
 *
 * <p>The purge entry point is named on the command line ({@code --purge-call Class#method}) and
 * found by reflection, because the branch that adds it did not exist when this runner was written.
 * The method must be public, on the {@link Memory} facade, and take no argument or one {@link
 * Instant}. A missing or mismatched method is a refusal, not a skip. Without {@code --purge-call}
 * the arm has no purge (main), and each pulse records an empty purge.
 */
final class PurgeCost {

  private PurgeCost() {}

  static void run(Path work, ErasureCost.Options options) throws Exception {
    var fixture = ErasureCost.JSON.readTree(work.resolve("fixture.json").toFile());
    var outDir = Path.of(options.required("out"));
    if (Files.exists(outDir.resolve("run.json"))) {
      throw new IllegalStateException(outDir + " already holds a run; refusing to overwrite it");
    }
    Files.createDirectories(outDir);
    var segments = fixture.get("segments").asInt();
    var perSegment = fixture.get("per_segment").asInt();
    var turns = fixture.get("turns_per_session").asInt();
    var seed = options.integer("seed", 1);
    var reps = options.integer("reps", 5);
    // --pending 1:5,10:5,100:2 means five pulses of 1 pending segment, five of 10, two of 100; a
    // bare
    // P takes --reps.
    var items = options.required("pending").split(",");
    var pending = new int[items.length];
    var repsOf = new int[items.length];
    for (var i = 0; i < items.length; i++) {
      var parts = items[i].split(":");
      pending[i] = Integer.parseInt(parts[0]);
      repsOf[i] = parts.length > 1 ? Integer.parseInt(parts[1]) : reps;
    }
    var writerHz = options.decimal("writer-hz", 0.5);
    var sessionHz = options.decimal("session-hz", 5);
    var readerHz = options.decimal("reader-hz", 0.5);
    var probeDelayMs = options.integer("probe-delay-ms", 50);
    var probePeriodMs = options.integer("probe-period-ms", 200);
    var quietProbes = options.integer("quiet-probes", 10);
    // Amendment 2026-11-09: erase calls issued while a pass runs, up to this many per pulse.
    var eraseProbes = options.integer("erase-probes-per-pulse", 5);
    var gapSeconds = options.decimal("gap-s", 1);
    var minFreeBytes = (long) (options.decimal("min-free-gb", 20) * 1e9);
    var purgeCall = options.values().getOrDefault("purge-call", "");
    var pool = ErasureCost.ContentPool.load(Path.of(options.required("content")));
    var embedder =
        new ErasureCost.SyntheticEmbedder(fixture.get("dim").asInt(), fixture.get("seed").asInt());
    var purge = purgeMethod(purgeCall);

    var kept = Math.max(2, segments / 10);
    var needed = 0;
    for (var i = 0; i < pending.length; i++) {
      needed += pending[i] * repsOf[i] + eraseProbes * repsOf[i];
    }
    if (needed > segments - kept) {
      throw new IllegalStateException(
          "pulses need "
              + needed
              + " erasable segments, the fixture has "
              + (segments - kept)
              + "; lower --reps or --pending");
    }
    var random = new SplittableRandom(seed);
    var order = new ArrayList<Integer>();
    for (var s = kept; s < segments; s++) {
      order.add(s);
    }
    shuffle(order, random);
    var plan = new ArrayList<Integer>();
    var maxReps = Arrays.stream(repsOf).max().orElse(0);
    for (var r = 0; r < maxReps; r++) {
      var round = new ArrayList<Integer>();
      for (var i = 0; i < pending.length; i++) {
        if (r < repsOf[i]) {
          round.add(pending[i]);
        }
      }
      shuffle(round, random);
      plan.addAll(round);
    }

    var result = new LinkedHashMap<String, Object>();
    result.put("protocol", "benchmark-results/2026-11-09-erasure-cost/README.md");
    result.put("mode", "async purge pulses");
    var arm = ErasureCost.armIdentity();
    arm.put("purge_call", purgeCall.isEmpty() ? "none (this arm has no purge)" : purgeCall);
    result.put("arm", arm);
    result.put("fixture", fixture);
    var config = new LinkedHashMap<String, Object>();
    config.put("pending", Arrays.stream(pending).boxed().toList());
    config.put("reps", Arrays.stream(repsOf).boxed().toList());
    config.put("pulse_order", plan);
    config.put("kept_segments", kept);
    config.put("writer_hz", writerHz);
    config.put("session_hz", sessionHz);
    config.put("reader_hz", readerHz);
    config.put("probe_delay_ms", probeDelayMs);
    config.put("probe_period_ms", probePeriodMs);
    config.put("quiet_probes", quietProbes);
    config.put("erase_probes_per_pulse", eraseProbes);
    config.put("gap_s", gapSeconds);
    config.put("min_free_bytes", minFreeBytes);
    config.put("seed", seed);
    result.put("config", config);
    result.put("runtime", ErasureCost.runtime());

    var origin = System.nanoTime();
    var opened = System.nanoTime();
    var ops = new ConcurrentLinkedQueue<long[]>();
    var pulses = new ArrayList<Map<String, Object>>();
    var purged = new ArrayList<Integer>();
    String aborted = null;
    try (var memory = ErasureCost.open(work, embedder)) {
      var reembedded = memory.reindexAll();
      result.put("open_ms", ErasureCost.millisSince(opened));
      result.put("open_reembedded", reembedded);
      result.put("erasure_api", erasureApi(memory));
      if (reembedded != 0) {
        throw new IllegalStateException(
            "opening re-embedded " + reembedded + " records: the fixture's vectors were not used");
      }
      result.put("disk_before", ErasureCost.Disk.measure(work));

      ErasureCost.Load.Op memoryWrite =
          i -> {
            var scope = ErasureCost.segment((int) (i % kept));
            memory.remember(
                Principal.user(scope.scopeId(), ErasureCost.TENANT),
                MemoryRecord.create(
                    "w" + String.format(java.util.Locale.ROOT, "%010d", i),
                    scope,
                    MemoryType.SEMANTIC,
                    pool.get(i * 7919L) + " [w" + i + "]",
                    ErasureCost.AUTHORITY,
                    Instant.now()));
          };
      ErasureCost.Load.Op sessionWrite =
          i ->
              memory.append(
                  sessionOwner(
                      ErasureCost.segment((int) (i % kept)).withSession("load" + i / (20L * kept))),
                  ErasureCost.segment((int) (i % kept)).withSession("load" + i / (20L * kept)),
                  MemoryMessage.user(pool.get(i * 104729L) + " [l" + i + "]", Instant.now()));
      ErasureCost.Load.Op recall =
          i -> {
            var scope = ErasureCost.segment((int) (i % kept));
            memory.recall(
                Principal.user(scope.scopeId(), ErasureCost.TENANT),
                scope,
                pool.get(i * 15485863L),
                10,
                MemoryFilter.any(),
                true);
          };
      var probeOps = List.of(memoryWrite, sessionWrite, recall);
      var stop = new AtomicBoolean();
      var threads = new ArrayList<Thread>();
      if (writerHz > 0) {
        threads.add(
            ErasureCost.Load.start(
                "memory-writer",
                ErasureCost.Load.MEMORY_WRITE,
                writerHz,
                origin,
                stop,
                ops,
                memoryWrite));
      }
      if (sessionHz > 0) {
        threads.add(
            ErasureCost.Load.start(
                "session-writer",
                ErasureCost.Load.SESSION_WRITE,
                sessionHz,
                origin,
                stop,
                ops,
                sessionWrite));
      }
      if (readerHz > 0) {
        threads.add(
            ErasureCost.Load.start(
                "reader", ErasureCost.Load.RECALL, readerHz, origin, stop, ops, recall));
      }
      var probeId = new AtomicLong(1_000_000_000L);
      ErasureCost.Load.quietProbes(quietProbes, probeOps, probeId, origin, ops);

      var cursor = new java.util.concurrent.atomic.AtomicInteger();
      var probeErased = java.util.Collections.synchronizedList(new ArrayList<Integer>());
      var probeHidden = new java.util.concurrent.atomic.AtomicInteger();
      var probeEraseFailures = new java.util.concurrent.atomic.AtomicInteger();
      for (var pulse = 0; pulse < plan.size(); pulse++) {
        var free = Files.getFileStore(work).getUsableSpace();
        if (free < minFreeBytes) {
          aborted = "free space " + free + " below " + minFreeBytes + " before pulse " + pulse;
          System.out.println("[purge] ABORTED: " + aborted);
          break;
        }
        var p = plan.get(pulse);
        var event = new LinkedHashMap<String, Object>();
        event.put("pulse", pulse);
        event.put("pending", p);
        event.put("disk_before_hide", ErasureCost.Disk.measure(work));
        var hides = new ArrayList<long[]>();
        var hiddenEmpty = 0;
        var failures = 0;
        var batch = new ArrayList<Integer>();
        for (var k = 0; k < p; k++) {
          // Checked per hide as well: if a hide commits a whole vector generation, a batch of 1,000
          // at 10^5 records is hundreds of GB, and the baseline-style growth is the finding.
          var freeNow = Files.getFileStore(work).getUsableSpace();
          if (freeNow < minFreeBytes) {
            aborted =
                "free space "
                    + freeNow
                    + " below "
                    + minFreeBytes
                    + " at hide "
                    + k
                    + " of pulse "
                    + pulse;
            System.out.println("[purge] ABORTED: " + aborted);
            break;
          }
          var target = order.get(cursor.getAndIncrement());
          batch.add(target);
          var scope = ErasureCost.segment(target);
          // Hide probes carry tag 1e6 + pulse; purge probes carry the pulse index.
          var probes =
              ErasureCost.Load.probes(
                  probeOps, probeId, 1_000_000L + pulse, probeDelayMs, origin, ops);
          var t0 = System.nanoTime();
          try {
            memory.erase(
                Principal.user(scope.scopeId(), ErasureCost.TENANT), scope, "bench-" + target);
          } catch (RuntimeException failure) {
            failures++;
            System.err.println("[purge] erase of segment " + target + " failed: " + failure);
          }
          var t1 = System.nanoTime();
          for (var probe : probes) {
            probe.join();
          }
          hides.add(new long[] {t0 - origin, t1 - origin});
          // Hidden means gone from what the engine returns for the segment, at once.
          if (memory.engine().records(scope).isEmpty()) {
            hiddenEmpty++;
          }
        }
        event.put("hide_ns", hides);
        event.put("hide_failures", failures);
        event.put("hidden_immediately", hiddenEmpty);
        event.put("disk_after_hide", ErasureCost.Disk.measure(work));

        var running = new AtomicBoolean(true);
        var tag = (long) pulse;
        var erasesLeft = new java.util.concurrent.atomic.AtomicInteger(eraseProbes);
        var prober =
            new Thread(
                () -> {
                  // At least one round, so a purge shorter than a round, and an arm with no purge,
                  // still have a probe sample for the pulse.
                  do {
                    var began = System.nanoTime();
                    try {
                      var round =
                          new ArrayList<>(
                              ErasureCost.Load.probes(probeOps, probeId, tag, 0, origin, ops));
                      // Amendment 2026-11-09: an erase call issued while the pass runs, timed
                      // like any probe (kind probe_erase, tag = pulse), on a fresh segment.
                      if (erasesLeft.getAndDecrement() > 0) {
                        var target = order.get(cursor.getAndIncrement());
                        probeErased.add(target);
                        var eraser =
                            new Thread(
                                () -> {
                                  var scope = ErasureCost.segment(target);
                                  var start = System.nanoTime();
                                  var ok = 1L;
                                  try {
                                    memory.erase(
                                        Principal.user(scope.scopeId(), ErasureCost.TENANT),
                                        scope,
                                        "bench-probe-" + target);
                                  } catch (RuntimeException failure) {
                                    ok = 0L;
                                    probeEraseFailures.incrementAndGet();
                                    System.err.println(
                                        "[purge] probe erase of " + target + " failed: " + failure);
                                  }
                                  var end = System.nanoTime();
                                  ops.add(
                                      new long[] {
                                        ErasureCost.Load.PROBE_ERASE,
                                        start - origin,
                                        start - origin,
                                        end - origin,
                                        ok,
                                        tag
                                      });
                                  if (memory.engine().records(scope).isEmpty()) {
                                    probeHidden.incrementAndGet();
                                  }
                                },
                                "probe-erase");
                        eraser.setDaemon(true);
                        eraser.start();
                        round.add(eraser);
                      }
                      for (var probe : round) {
                        probe.join();
                      }
                    } catch (InterruptedException e) {
                      Thread.currentThread().interrupt();
                      return;
                    }
                    var rest = probePeriodMs * 1_000_000L - (System.nanoTime() - began);
                    if (rest > 0 && running.get()) {
                      java.util.concurrent.locks.LockSupport.parkNanos(rest);
                    }
                  } while (running.get());
                },
                "purge-prober");
        prober.setDaemon(true);
        var t0 = System.nanoTime();
        prober.start();
        String completion;
        try {
          completion =
              purge == null ? "no purge on this arm" : String.valueOf(invoke(purge, memory));
          event.put("purge_ok", true);
        } catch (ReflectiveOperationException | RuntimeException failure) {
          completion = failure.toString();
          event.put("purge_ok", false);
        }
        var t1 = System.nanoTime();
        running.set(false);
        prober.join();
        event.put("purge_t0_ns", t0 - origin);
        event.put("purge_t1_ns", t1 - origin);
        event.put("purge_completion", completion);
        event.put("disk_after_purge", ErasureCost.Disk.measure(work));
        pulses.add(event);
        purged.addAll(batch);
        System.out.println(
            "[purge] pulse "
                + (pulse + 1)
                + "/"
                + plan.size()
                + " pending="
                + p
                + " purge_ms="
                + (t1 - t0) / 1_000_000L);
        if (aborted != null) {
          break;
        }
        ErasureCost.sleepSeconds(gapSeconds);
      }
      ErasureCost.Load.quietProbes(quietProbes, probeOps, probeId, origin, ops);
      // The probe erasures issued during the last pass are still pending: one untimed drain pass,
      // so the residue scan covers every erased segment (amendment 2026-11-09).
      if (purge != null) {
        try {
          result.put("drain_completion", String.valueOf(invoke(purge, memory)));
        } catch (ReflectiveOperationException | RuntimeException failure) {
          result.put("drain_completion", "FAILED: " + failure);
        }
      }
      result.put("probe_erases", probeErased.size());
      result.put("probe_erases_hidden_immediately", probeHidden.get());
      result.put("probe_erase_failures", probeEraseFailures.get());
      purged.addAll(probeErased);
      stop.set(true);
      for (var thread : threads) {
        thread.join();
      }
      result.put("pulses", pulses);
      result.put("aborted", aborted);
      result.put("disk_after", ErasureCost.Disk.measure(work));
      result.put("ops_failed", ErasureCost.Load.failures(ops));
    }
    var markers = new HashSet<String>();
    for (var target : purged) {
      for (var r = 0; r < perSegment; r++) {
        markers.add("r" + ErasureCost.recordId(target * perSegment + r));
      }
      for (var t = 0; t < turns; t++) {
        markers.add(ErasureCost.sessionMarker(target, t));
      }
    }
    result.put("residue", ErasureCost.Residue.scan(work, markers));
    var keptMarkers = new HashSet<String>();
    for (var s = 0; s < kept; s++) {
      for (var r = 0; r < perSegment; r++) {
        keptMarkers.add("r" + ErasureCost.recordId(s * perSegment + r));
      }
      for (var t = 0; t < turns; t++) {
        keptMarkers.add(ErasureCost.sessionMarker(s, t));
      }
    }
    result.put("kept_plaintext", ErasureCost.Residue.scan(work, keptMarkers));
    result.put("wall_ms", ErasureCost.millisSince(origin));
    ErasureCost.writeOps(outDir.resolve("ops.csv"), ops);
    ErasureCost.JSON.writeValue(outDir.resolve("run.json").toFile(), result);
    System.out.println("[purge] wrote run.json and ops.csv in " + outDir.getFileName());
  }

  /**
   * What this jar's erasure API is, read from the jar: the certificate's fields, the engine's purge
   * window (r5: {@code MemoryStore.purgeWindow()}), and whether the facade has {@code
   * repairAsWriter()}, which the builder runs by default for the process that writes the store.
   * Read by reflection so the runner still compiles against main, which has none of them.
   */
  static Map<String, Object> erasureApi(Memory memory) {
    var out = new LinkedHashMap<String, Object>();
    var certificate = com.integrallis.memory.api.erasure.ErasureCertificate.class;
    out.put(
        "certificate_fields",
        certificate.isRecord()
            ? Arrays.stream(certificate.getRecordComponents()).map(c -> c.getName()).toList()
            : List.of());
    try {
      out.put(
          "purge_window",
          String.valueOf(
              memory.engine().getClass().getMethod("purgeWindow").invoke(memory.engine())));
    } catch (ReflectiveOperationException absent) {
      out.put("purge_window", "absent (no asynchronous purge in this jar)");
    }
    var repair = false;
    for (var method : Memory.class.getMethods()) {
      repair |= method.getName().equals("repairAsWriter") && method.getParameterCount() == 0;
    }
    out.put("repair_as_writer", repair);
    return out;
  }

  /** The purge entry point named on the command line, or null when the arm has none. */
  static Method purgeMethod(String call) throws ReflectiveOperationException {
    if (call.isEmpty()) {
      return null;
    }
    var hash = call.indexOf('#');
    if (hash < 0) {
      throw new IllegalArgumentException("--purge-call must be Class#method, got " + call);
    }
    var type = Class.forName(call.substring(0, hash));
    if (!type.isAssignableFrom(Memory.class)) {
      throw new IllegalArgumentException(call + " is not on the Memory facade");
    }
    var name = call.substring(hash + 1);
    for (var method : type.getMethods()) {
      if (!method.getName().equals(name)) {
        continue;
      }
      var parameters = method.getParameterTypes();
      if (parameters.length == 0 || (parameters.length == 1 && parameters[0] == Instant.class)) {
        return method;
      }
    }
    throw new NoSuchMethodException(
        call + " with no argument or one Instant does not exist in this jar; refusing");
  }

  static Object invoke(Method method, Memory memory) throws ReflectiveOperationException {
    return method.getParameterCount() == 0
        ? method.invoke(memory)
        : method.invoke(memory, Instant.now());
  }

  private static <T> void shuffle(List<T> list, SplittableRandom random) {
    for (var i = list.size() - 1; i > 0; i--) {
      var j = random.nextInt(i + 1);
      var swap = list.get(i);
      list.set(i, list.get(j));
      list.set(j, swap);
    }
  }

  /** The session's own principal: the facade appends turns only as a principal (#651). */
  private static com.integrallis.memory.api.security.Principal sessionOwner(
      com.integrallis.memory.api.model.MemoryScope session) {
    return session
        .agentId()
        .map(
            agent ->
                com.integrallis.memory.api.security.Principal.agent(
                    agent, session.tenantId(), session.scopeId()))
        .orElseGet(
            () ->
                com.integrallis.memory.api.security.Principal.user(
                    session.scopeId(), session.tenantId()));
  }
}
