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

import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.store.DocumentStore;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.FileDocumentStore;
import com.integrallis.memory.store.vectors.VectorCollectionIndex;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

/**
 * #325 erasure cost: what a segment erasure costs, and what it does to concurrent writers and
 * readers, when erasure rewrites {@code memories.log}, {@code sessions.log} and the vector
 * collection under the store's write lock. Protocol: {@code
 * benchmark-results/2026-11-09-erasure-cost/README.md}.
 *
 * <p>Two commands. {@code fixture} builds a file-backed store of N records in N/R segments, one
 * working-memory session of T turns per segment, and a persistent vector collection over every
 * record, and writes {@code fixture.json} beside it. {@code run} opens a copy of a fixture through
 * the {@link Memory} facade exactly as the server composes it with a data directory ({@code
 * persistentIn} plus {@code VectorCollectionIndex.persistentIn}), runs three open-loop load threads
 * (a memory writer through admission, a session writer, a recall reader with the server's default
 * {@code touch=true}), and erases E segments one after another while they run.
 *
 * <p>The runner uses only API present on both {@code main} and the #325 branch, so the same source
 * compiles against both; which arm a jar is, is read from the jar itself ({@code
 * DocumentStore#compact} exists or not), never from a label.
 *
 * <p>Record text is user turns from LongMemEval-S (published, MIT), cycled, each suffixed with a
 * unique marker so that the residue scan at the end of a run can tell, from the bytes on disk,
 * whether an erased record's text is still there. Vectors are synthetic: a seeded Gaussian unit
 * vector per text, 768 dimensions. No model is opened.
 */
public final class ErasureCost {

  static final String TENANT = "bench";
  static final String SESSION = "s1";

  /**
   * The write authority the secured store requires on every admitted record, as the server sets.
   */
  static final Map<String, String> AUTHORITY = Map.of("authority", "HUMAN");

  static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

  private ErasureCost() {}

  public static void main(String[] args) throws Exception {
    if (args.length < 2) {
      throw new IllegalArgumentException(
          "usage: ErasureCost fixture <dir> --records N --per-segment R --turns T --content"
              + " <longmemeval-s.json> [--dim 768] [--seed 1]\n"
              + "       ErasureCost run <workdir> --out <dir> --content <longmemeval-s.json>"
              + " [--erasures 20] [--writer-hz 10] [--session-hz 10] [--reader-hz 10]"
              + " [--quiet-s 10] [--gap-s 1] [--seed 1]");
    }
    var options = Options.parse(Arrays.copyOfRange(args, 2, args.length));
    switch (args[0]) {
      case "fixture" -> fixture(Path.of(args[1]), options);
      case "run" -> run(Path.of(args[1]), options);
      case "purge" -> PurgeCost.run(Path.of(args[1]), options);
      default -> throw new IllegalArgumentException("unknown command " + args[0]);
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Fixture
  // ---------------------------------------------------------------------------------------------

  static void fixture(Path dir, Options options) throws IOException {
    var records = options.integer("records", -1);
    var perSegment = options.integer("per-segment", -1);
    var turns = options.integer("turns", 10);
    var dim = options.integer("dim", 768);
    var seed = options.integer("seed", 1);
    if (records < 1 || perSegment < 1 || records % perSegment != 0) {
      throw new IllegalArgumentException("--records must be a positive multiple of --per-segment");
    }
    if (Files.exists(dir.resolve("fixture.json"))) {
      throw new IllegalStateException(dir + " already holds a fixture; refusing to overwrite it");
    }
    Files.createDirectories(dir);
    var contentPath = Path.of(options.required("content"));
    var pool = ContentPool.load(contentPath);
    var segments = records / perSegment;
    var embedder = new SyntheticEmbedder(dim, seed);
    var at = Instant.parse("2026-01-01T00:00:00Z");
    var timings = new LinkedHashMap<String, Object>();

    // 1. Records, through MemoryStore.remember (a direct write, the bulk path). The vector index
    // here is a throwaway one-dimensional scan: only memories.log is kept from this phase.
    var started = System.nanoTime();
    try (var store =
        new MemoryStore(
            new FileDocumentStore(dir.resolve("memories.log")), new BruteForceVectorIndex(1))) {
      var unit = new float[] {1f};
      for (var i = 0; i < records; i++) {
        var scope = segment(i / perSegment);
        store.remember(
            MemoryRecord.create(
                recordId(i), scope, MemoryType.SEMANTIC, recordText(pool, i), AUTHORITY, at),
            unit);
      }
    }
    timings.put("records_ms", millisSince(started));

    // 2. One working-memory session per segment, appended turn by turn through the facade, so
    // sessions.log holds what the product writes (each append re-encodes the session).
    started = System.nanoTime();
    try (var memory = Memory.builder().embedder(embedder).persistentIn(dir).build()) {
      for (var s = 0; s < segments; s++) {
        var session = segment(s).withSession(SESSION);
        for (var t = 0; t < turns; t++) {
          memory.append(
              sessionOwner(session), session, MemoryMessage.user(turnText(pool, s, t, turns), at));
        }
      }
    }
    timings.put("sessions_ms", millisSince(started));

    // 3. The persistent vector collection, built by the restart path the server takes:
    // reindexAll() embeds every record the index lacks and commits once.
    started = System.nanoTime();
    int embedded;
    try (var memory = open(dir, embedder)) {
      embedded = memory.reindexAll();
    }
    timings.put("vectors_ms", millisSince(started));
    if (embedded != records) {
      throw new IllegalStateException(
          "reindexAll embedded " + embedded + " records, expected " + records);
    }

    var out = new LinkedHashMap<String, Object>();
    out.put("protocol", "benchmark-results/2026-11-09-erasure-cost/README.md");
    out.put("records", records);
    out.put("per_segment", perSegment);
    out.put("segments", segments);
    out.put("turns_per_session", turns);
    out.put("dim", dim);
    out.put("seed", seed);
    out.put("embedder", embedder.describe());
    out.put("content", pool.describe(contentPath));
    out.put("timings", timings);
    out.put("disk", Disk.measure(dir));
    out.put("runtime", runtime());
    JSON.writeValue(dir.resolve("fixture.json").toFile(), out);
    // File names only: committed logs must not name a local account or scratch directory (#197).
    System.out.println("[fixture] " + dir.getFileName() + " " + JSON.writeValueAsString(timings));
  }

  // ---------------------------------------------------------------------------------------------
  // Run
  // ---------------------------------------------------------------------------------------------

  static void run(Path work, Options options) throws Exception {
    var fixture = JSON.readTree(work.resolve("fixture.json").toFile());
    var outDir = Path.of(options.required("out"));
    if (Files.exists(outDir.resolve("run.json"))) {
      throw new IllegalStateException(outDir + " already holds a run; refusing to overwrite it");
    }
    Files.createDirectories(outDir);
    var segments = fixture.get("segments").asInt();
    var perSegment = fixture.get("per_segment").asInt();
    var dim = fixture.get("dim").asInt();
    var seed = options.integer("seed", 1);
    var requested = options.integer("erasures", 20);
    var writerHz = options.decimal("writer-hz", 0.5);
    var sessionHz = options.decimal("session-hz", 5);
    var readerHz = options.decimal("reader-hz", 0.5);
    var probeDelayMs = options.integer("probe-delay-ms", 50);
    var quietProbes = options.integer("quiet-probes", 10);
    var quietSeconds = options.decimal("quiet-s", 10);
    var gapSeconds = options.decimal("gap-s", 1);
    var minFreeBytes = (long) (options.decimal("min-free-gb", 20) * 1e9);
    var pool = ContentPool.load(Path.of(options.required("content")));
    var embedder = new SyntheticEmbedder(dim, fixture.get("seed").asInt());

    // Kept segments are never erased: the load threads write and read there.
    var kept = Math.max(2, segments / 10);
    var erasable = segments - kept;
    var erasures = Math.min(requested, erasable);
    if (erasures < 1) {
      throw new IllegalStateException("fixture has too few segments to erase any: " + segments);
    }
    var random = new SplittableRandom(seed);
    var order = new ArrayList<Integer>();
    for (var s = kept; s < segments; s++) {
      order.add(s);
    }
    for (var i = order.size() - 1; i > 0; i--) {
      var j = random.nextInt(i + 1);
      var swap = order.get(i);
      order.set(i, order.get(j));
      order.set(j, swap);
    }
    var targets = order.subList(0, erasures);

    var result = new LinkedHashMap<String, Object>();
    result.put("protocol", "benchmark-results/2026-11-09-erasure-cost/README.md");
    result.put("arm", armIdentity());
    result.put("fixture", fixture);
    var config = new LinkedHashMap<String, Object>();
    config.put("erasures_requested", requested);
    config.put("erasures", erasures);
    config.put("kept_segments", kept);
    config.put("writer_hz", writerHz);
    config.put("session_hz", sessionHz);
    config.put("reader_hz", readerHz);
    config.put("reader_touch", true);
    config.put("load", "paced closed loop; latency = end - start; a rate of 0 starts no thread");
    config.put("probe_delay_ms", probeDelayMs);
    config.put("quiet_probes", quietProbes);
    config.put("quiet_s", quietSeconds);
    config.put("gap_s", gapSeconds);
    config.put("min_free_bytes", minFreeBytes);
    config.put("seed", seed);
    result.put("config", config);
    result.put("runtime", runtime());

    var origin = System.nanoTime();
    var opened = System.nanoTime();
    var events = new ArrayList<Map<String, Object>>();
    var ops = new ConcurrentLinkedQueue<long[]>();
    try (var memory = open(work, embedder)) {
      var reembedded = memory.reindexAll();
      result.put("open_ms", millisSince(opened));
      // The effect check the whole run rests on: the fixture's vector collection was opened, not
      // silently rebuilt. A non-zero count means the index on disk was not the one measured.
      result.put("open_reembedded", reembedded);
      if (reembedded != 0) {
        throw new IllegalStateException(
            "opening re-embedded " + reembedded + " records: the fixture's vectors were not used");
      }
      result.put("disk_before", Disk.measure(work));

      // The three operations, shared by the background threads and the probes. Probe ids start
      // at 1e9 so they never collide with a background operation's id.
      Load.Op memoryWrite =
          i -> {
            var scope = segment((int) (i % kept));
            var who = Principal.user(scope.scopeId(), TENANT);
            memory.remember(
                who,
                MemoryRecord.create(
                    "w" + String.format(java.util.Locale.ROOT, "%010d", i),
                    scope,
                    MemoryType.SEMANTIC,
                    pool.get(i * 7919L) + " [w" + i + "]",
                    AUTHORITY,
                    Instant.now()));
          };
      // A new session every 20 turns per segment: an append re-encodes the whole session, so one
      // endless session would grow sessions.log quadratically for a reason no deployment has.
      Load.Op sessionWrite =
          i ->
              memory.append(
                  sessionOwner(segment((int) (i % kept)).withSession("load" + i / (20L * kept))),
                  segment((int) (i % kept)).withSession("load" + i / (20L * kept)),
                  MemoryMessage.user(pool.get(i * 104729L) + " [l" + i + "]", Instant.now()));
      Load.Op recall =
          i -> {
            var scope = segment((int) (i % kept));
            var who = Principal.user(scope.scopeId(), TENANT);
            memory.recall(who, scope, pool.get(i * 15485863L), 10, MemoryFilter.any(), true);
          };
      var probeOps = List.of(memoryWrite, sessionWrite, recall);

      var stop = new AtomicBoolean();
      var threads = new ArrayList<Thread>();
      if (writerHz > 0) {
        threads.add(
            Load.start(
                "memory-writer", Load.MEMORY_WRITE, writerHz, origin, stop, ops, memoryWrite));
      }
      if (sessionHz > 0) {
        threads.add(
            Load.start(
                "session-writer", Load.SESSION_WRITE, sessionHz, origin, stop, ops, sessionWrite));
      }
      if (readerHz > 0) {
        threads.add(Load.start("reader", Load.RECALL, readerHz, origin, stop, ops, recall));
      }
      var probeId = new java.util.concurrent.atomic.AtomicLong(1_000_000_000L);

      Load.quietProbes(quietProbes, probeOps, probeId, origin, ops);
      sleepSeconds(quietSeconds);
      var gc = ManagementFactory.getGarbageCollectorMXBeans();
      String aborted = null;
      for (var e = 0; e < erasures; e++) {
        // Every vector commit writes a whole new generation, and the baseline never deletes one,
        // so a large cell can fill the disk. Stop erasing first, and say so, rather than letting a
        // full disk fail operations that would then read as erasure effects.
        var free = Files.getFileStore(work).getUsableSpace();
        if (free < minFreeBytes) {
          aborted = "free space " + free + " below " + minFreeBytes + " before erasure " + (e + 1);
          System.out.println("[run] ABORTED: " + aborted);
          break;
        }
        var target = targets.get(e);
        var scope = segment(target);
        var who = Principal.user(scope.scopeId(), TENANT);
        var diskBefore = Disk.measure(work);
        var gcCountBefore = gc.stream().mapToLong(b -> Math.max(0, b.getCollectionCount())).sum();
        var gcTimeBefore = gc.stream().mapToLong(b -> Math.max(0, b.getCollectionTime())).sum();
        var event = new LinkedHashMap<String, Object>();
        // One write, one session append and one touching recall, issued probe-delay-ms after the
        // erasure starts: each one's latency is the stall an operation arriving then sees.
        var probes = Load.probes(probeOps, probeId, e, probeDelayMs, origin, ops);
        var t0 = System.nanoTime();
        long t1;
        try {
          var certificate = memory.erase(who, scope, "bench-" + e);
          t1 = System.nanoTime();
          event.put("ok", true);
          event.put("records_erased", certificate.recordsErased());
          event.put("method", certificate.method().name());
        } catch (RuntimeException failure) {
          t1 = System.nanoTime();
          event.put("ok", false);
          event.put("error", failure.toString());
        }
        for (var probe : probes) {
          probe.join();
        }
        event.put("t0_ns", t0 - origin);
        event.put("t1_ns", t1 - origin);
        event.put("segment", target);
        event.put(
            "gc_count",
            gc.stream().mapToLong(b -> Math.max(0, b.getCollectionCount())).sum() - gcCountBefore);
        event.put(
            "gc_ms",
            gc.stream().mapToLong(b -> Math.max(0, b.getCollectionTime())).sum() - gcTimeBefore);
        event.put("disk_before", diskBefore);
        event.put("disk_after", Disk.measure(work));
        events.add(event);
        System.out.println(
            "[run] erasure "
                + (e + 1)
                + "/"
                + erasures
                + " segment="
                + target
                + " ms="
                + (t1 - t0) / 1_000_000L);
        sleepSeconds(gapSeconds);
      }
      sleepSeconds(quietSeconds);
      Load.quietProbes(quietProbes, probeOps, probeId, origin, ops);
      stop.set(true);
      for (var thread : threads) {
        thread.join();
      }
      result.put("erasure_events", events);
      result.put("aborted", aborted);
      result.put("disk_after", Disk.measure(work));
      result.put("ops_failed", Load.failures(ops));
    }
    // Residue scan after close, so every byte the store meant to write is on disk.
    var markers = new HashSet<String>();
    for (var target : targets) {
      for (var r = 0; r < perSegment; r++) {
        markers.add("r" + recordId(target * perSegment + r));
      }
    }
    var turns = fixture.get("turns_per_session").asInt();
    for (var target : targets) {
      for (var t = 0; t < turns; t++) {
        markers.add(sessionMarker(target, t));
      }
    }
    result.put("residue", Residue.scan(work, markers));
    // The kept segments' markers, as plaintext: present in a store that writes plaintext (so the
    // erasure did not take more than its segment), absent in one that encrypts values (#328's
    // effect check that encryption is on).
    var keptMarkers = new HashSet<String>();
    for (var s = 0; s < kept; s++) {
      for (var r = 0; r < perSegment; r++) {
        keptMarkers.add("r" + recordId(s * perSegment + r));
      }
      for (var t = 0; t < turns; t++) {
        keptMarkers.add(sessionMarker(s, t));
      }
    }
    result.put("kept_plaintext", Residue.scan(work, keptMarkers));
    result.put("wall_ms", millisSince(origin));
    writeOps(outDir.resolve("ops.csv"), ops);
    JSON.writeValue(outDir.resolve("run.json").toFile(), result);
    System.out.println("[run] wrote run.json and ops.csv in " + outDir.getFileName());
  }

  /** The facade over a data directory, composed as the server composes it. */
  static Memory open(Path dir, Embedder embedder) {
    var index = VectorCollectionIndex.persistentIn(dir.resolve("vectors"), embedder.dimension());
    return Memory.builder().embedder(embedder).persistentIn(dir).vectorIndex(index).build();
  }

  /** What this jar is, read from its own classes rather than from the label it was given. */
  static Map<String, Object> armIdentity() {
    var identity = new LinkedHashMap<String, Object>();
    var compacts =
        Arrays.stream(DocumentStore.class.getMethods())
            .anyMatch(m -> m.getName().equals("compact") && m.getParameterCount() == 0);
    identity.put("document_store_compact_spi", compacts);
    identity.put("kind", compacts ? "rewrite (#325)" : "baseline (no compaction on erasure)");
    // #328's prototype is named in docs/proposals/per-segment-keys.md (4.2); present only there.
    var encrypting = true;
    try {
      Class.forName("com.integrallis.memory.store.embedded.EncryptingDocumentStore");
    } catch (ClassNotFoundException absent) {
      encrypting = false;
    }
    identity.put("encrypting_document_store", encrypting);
    var source = MemoryStore.class.getProtectionDomain().getCodeSource();
    identity.put(
        "memory_core",
        source == null
            ? "unknown"
            : Path.of(source.getLocation().getPath()).getFileName().toString());
    return identity;
  }

  // ---------------------------------------------------------------------------------------------
  // Naming and content
  // ---------------------------------------------------------------------------------------------

  static MemoryScope segment(int s) {
    return MemoryScope.of(TENANT, "u" + String.format(java.util.Locale.ROOT, "%07d", s));
  }

  static String recordId(int i) {
    return String.format(java.util.Locale.ROOT, "%08d", i);
  }

  /** A user turn, made unique by a marker the residue scan looks for: {@code [r<id>]}. */
  static String recordText(ContentPool pool, int i) {
    return pool.get(i) + " [r" + recordId(i) + "]";
  }

  static String sessionMarker(int segment, int turn) {
    return "t" + String.format(java.util.Locale.ROOT, "%07d", segment) + "_" + turn;
  }

  static String turnText(ContentPool pool, int segment, int turn, int turns) {
    return pool.get((long) segment * turns + turn + 500_000L)
        + " ["
        + sessionMarker(segment, turn)
        + "]";
  }

  /** Unique LongMemEval-S user turns, in file order. */
  record ContentPool(List<String> turns, String sha256, double meanBytes) {

    static ContentPool load(Path path) throws IOException {
      var unique = new LinkedHashSet<String>();
      var digest = ErasureCost.sha256();
      try (InputStream raw = Files.newInputStream(path);
          var in = new java.security.DigestInputStream(raw, digest);
          var parser = JSON.getFactory().createParser(in)) {
        if (parser.nextToken() != JsonToken.START_ARRAY) {
          throw new IOException(path + " is not a JSON array");
        }
        while (parser.nextToken() == JsonToken.START_OBJECT) {
          JsonNode question = JSON.readTree(parser);
          for (var session : question.path("haystack_sessions")) {
            for (var turn : session) {
              if ("user".equals(turn.path("role").asText())) {
                unique.add(turn.path("content").asText());
              }
            }
          }
        }
        // Drain so the digest covers the whole file.
        in.transferTo(java.io.OutputStream.nullOutputStream());
      }
      if (unique.isEmpty()) {
        throw new IOException("no user turns in " + path);
      }
      var turns = List.copyOf(unique);
      var mean = turns.stream().mapToLong(t -> t.getBytes(StandardCharsets.UTF_8).length).average();
      return new ContentPool(turns, HexFormat.of().formatHex(digest.digest()), mean.orElse(0));
    }

    String get(long i) {
      return turns.get((int) Math.floorMod(i, (long) turns.size()));
    }

    Map<String, Object> describe(Path path) {
      var out = new LinkedHashMap<String, Object>();
      out.put("source", "LongMemEval-S user turns, unique, file order, cycled");
      out.put("file", path.getFileName().toString());
      out.put("sha256", sha256);
      out.put("unique_turns", turns.size());
      out.put("mean_bytes", meanBytes);
      return out;
    }
  }

  /** A seeded Gaussian unit vector per text: deterministic, no model, no structure. */
  record SyntheticEmbedder(int dimension, long seed) implements Embedder {

    @Override
    public float[] embed(String text) {
      var digest = sha256().digest(text.getBytes(StandardCharsets.UTF_8));
      var bits = seed;
      for (var b = 0; b < 8; b++) {
        bits = (bits << 8) ^ (digest[b] & 0xff);
      }
      var random = new SplittableRandom(bits);
      var vector = new float[dimension];
      var norm = 0.0;
      for (var i = 0; i < dimension; i++) {
        // Box-Muller from two uniforms: SplittableRandom has no nextGaussian on every JDK.
        var u = Math.max(Double.MIN_NORMAL, random.nextDouble());
        var v = random.nextDouble();
        var g = Math.sqrt(-2 * Math.log(u)) * Math.cos(2 * Math.PI * v);
        vector[i] = (float) g;
        norm += g * g;
      }
      var scale = (float) (1 / Math.sqrt(norm));
      for (var i = 0; i < dimension; i++) {
        vector[i] *= scale;
      }
      return vector;
    }

    String describe() {
      return "synthetic: sha256(text)-seeded Gaussian unit vector, " + dimension + " dims";
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Load threads
  // ---------------------------------------------------------------------------------------------

  /**
   * A paced closed-loop load thread: the next operation is due one period after the previous one
   * was due, or as soon as the previous one ends if that is later. A slow operation therefore does
   * not build a backlog that would be charged to whatever came next; an operation held behind the
   * erasure's lock is charged its own wait, which is the stall. The pilot showed why: the product's
   * write and recall paths each commit a vector generation, and an open-loop schedule at 10 Hz fell
   * behind on a laptop before any erasure ran. Each row records when the operation was due, when it
   * began and when it ended, so falling behind is visible in the data.
   */
  static final class Load {
    static final int MEMORY_WRITE = 0;
    static final int SESSION_WRITE = 1;
    static final int RECALL = 2;
    static final int PROBE_MEMORY_WRITE = 3;
    static final int PROBE_SESSION_WRITE = 4;
    static final int PROBE_RECALL = 5;
    static final int PROBE_ERASE = 6;
    static final List<String> NAMES =
        List.of(
            "memory_write",
            "session_write",
            "recall",
            "probe_memory_write",
            "probe_session_write",
            "probe_recall",
            "probe_erase");

    /** Row tag for a background operation or a quiet probe; an erasure's probes carry its index. */
    static final long UNTAGGED = -1L;

    interface Op {
      void run(long i);
    }

    static Thread start(
        String name,
        int kind,
        double hz,
        long origin,
        AtomicBoolean stop,
        ConcurrentLinkedQueue<long[]> sink,
        Op op) {
      var thread =
          new Thread(
              () -> {
                var period = (long) (1_000_000_000L / hz);
                var due = System.nanoTime();
                for (long i = 0; !stop.get(); i++) {
                  var wait = due - System.nanoTime();
                  if (wait > 0) {
                    java.util.concurrent.locks.LockSupport.parkNanos(wait);
                  }
                  var began = System.nanoTime();
                  var ok = 1L;
                  try {
                    op.run(i);
                  } catch (RuntimeException failure) {
                    ok = 0L;
                    System.err.println("[run] " + name + " op " + i + " failed: " + failure);
                  }
                  var ended = System.nanoTime();
                  sink.add(
                      new long[] {
                        kind, due - origin, began - origin, ended - origin, ok, UNTAGGED
                      });
                  due = Math.max(due + period, ended);
                }
              },
              name);
      thread.setDaemon(true);
      thread.start();
      return thread;
    }

    /**
     * Starts one thread per operation; each waits {@code delayMs} and then runs its operation once,
     * recording it with {@code tag}. The caller joins them.
     */
    static List<Thread> probes(
        List<Op> operations,
        java.util.concurrent.atomic.AtomicLong ids,
        long tag,
        long delayMs,
        long origin,
        ConcurrentLinkedQueue<long[]> sink) {
      var started = new ArrayList<Thread>();
      for (var k = 0; k < operations.size(); k++) {
        var kind = PROBE_MEMORY_WRITE + k;
        var operation = operations.get(k);
        var id = ids.getAndIncrement();
        var thread =
            new Thread(
                () -> {
                  var due = System.nanoTime() + delayMs * 1_000_000L;
                  java.util.concurrent.locks.LockSupport.parkNanos(due - System.nanoTime());
                  var began = System.nanoTime();
                  var ok = 1L;
                  try {
                    operation.run(id);
                  } catch (RuntimeException failure) {
                    ok = 0L;
                    System.err.println(
                        "[run] " + NAMES.get(kind) + " " + id + " failed: " + failure);
                  }
                  var ended = System.nanoTime();
                  sink.add(
                      new long[] {kind, due - origin, began - origin, ended - origin, ok, tag});
                },
                NAMES.get(kind));
        thread.setDaemon(true);
        thread.start();
        started.add(thread);
      }
      return started;
    }

    /** {@code rounds} probe rounds one second apart, outside any erasure: the quiet reference. */
    static void quietProbes(
        int rounds,
        List<Op> operations,
        java.util.concurrent.atomic.AtomicLong ids,
        long origin,
        ConcurrentLinkedQueue<long[]> sink)
        throws InterruptedException {
      for (var r = 0; r < rounds; r++) {
        var began = System.nanoTime();
        for (var probe : probes(operations, ids, UNTAGGED, 0, origin, sink)) {
          probe.join();
        }
        var rest = 1_000_000_000L - (System.nanoTime() - began);
        if (rest > 0) {
          Thread.sleep(rest / 1_000_000L);
        }
      }
    }

    static Map<String, Long> failures(ConcurrentLinkedQueue<long[]> ops) {
      var out = new LinkedHashMap<String, Long>();
      for (var name : NAMES) {
        out.put(name, 0L);
      }
      for (var op : ops) {
        if (op[4] == 0L) {
          out.merge(NAMES.get((int) op[0]), 1L, Long::sum);
        }
      }
      return out;
    }
  }

  static void writeOps(Path file, ConcurrentLinkedQueue<long[]> ops) throws IOException {
    try (BufferedWriter out = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
      out.write("kind,due_ns,start_ns,end_ns,ok,tag\n");
      for (var op : ops) {
        out.write(
            Load.NAMES.get((int) op[0])
                + ","
                + op[1]
                + ","
                + op[2]
                + ","
                + op[3]
                + ","
                + op[4]
                + ","
                + op[5]
                + "\n");
      }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Disk and residue
  // ---------------------------------------------------------------------------------------------

  /** Bytes on disk by store, and how many vector generation directories exist. */
  static final class Disk {
    static Map<String, Object> measure(Path dir) {
      var out = new LinkedHashMap<String, Object>();
      out.put("memories_log", size(dir.resolve("memories.log")));
      out.put("sessions_log", size(dir.resolve("sessions.log")));
      out.put("vectors", tree(dir.resolve("vectors")));
      out.put("total", tree(dir));
      var generations = 0L;
      var vectors = dir.resolve("vectors");
      if (Files.isDirectory(vectors)) {
        try (Stream<Path> children = Files.list(vectors)) {
          generations =
              children
                  .filter(Files::isDirectory)
                  .filter(p -> p.getFileName().toString().startsWith("gen-"))
                  .count();
        } catch (IOException e) {
          throw new UncheckedIOException(e);
        }
      }
      out.put("vector_generations", generations);
      return out;
    }

    static long size(Path file) {
      try {
        return Files.exists(file) ? Files.size(file) : 0L;
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }

    static long tree(Path root) {
      if (!Files.exists(root)) {
        return 0L;
      }
      try (Stream<Path> files = Files.walk(root)) {
        return files
            .filter(Files::isRegularFile)
            .mapToLong(
                p -> {
                  try {
                    return Files.size(p);
                  } catch (IOException e) {
                    // A generation directory deleted between listing and sizing.
                    return 0L;
                  }
                })
            .sum();
      } catch (IOException | UncheckedIOException e) {
        return -1L;
      }
    }
  }

  /**
   * Counts, per file, how many of the erased segments' markers ({@code [r<id>]}, {@code
   * [t<seg>_<turn>]}) are still present as UTF-8 bytes. One pass per file over every file under the
   * data directory, vector generation files included.
   */
  static final class Residue {
    static Map<String, Object> scan(Path dir, Set<String> markers) throws IOException {
      var perFile = new LinkedHashMap<String, Long>();
      var total = 0L;
      List<Path> files;
      try (Stream<Path> walk = Files.walk(dir)) {
        files = walk.filter(Files::isRegularFile).sorted().toList();
      }
      for (var file : files) {
        var found = count(file, markers);
        if (found > 0) {
          perFile.put(dir.relativize(file).toString(), found);
          total += found;
        }
      }
      var out = new LinkedHashMap<String, Object>();
      out.put("markers", markers.size());
      out.put("occurrences", total);
      out.put("files", perFile);
      return out;
    }

    /** Occurrences of {@code [<marker>]} in the file, read in chunks. */
    static long count(Path file, Set<String> markers) throws IOException {
      var found = 0L;
      var carry = new byte[0];
      try (var in = Files.newInputStream(file)) {
        var buffer = new byte[1 << 20];
        int read;
        while ((read = in.read(buffer)) > 0) {
          var chunk = new byte[carry.length + read];
          System.arraycopy(carry, 0, chunk, 0, carry.length);
          System.arraycopy(buffer, 0, chunk, carry.length, read);
          var lastOpen = -1;
          for (var i = 0; i < chunk.length; i++) {
            if (chunk[i] != '[') {
              continue;
            }
            var close = -1;
            for (var j = i + 1; j < Math.min(chunk.length, i + 24); j++) {
              if (chunk[j] == ']') {
                close = j;
                break;
              }
            }
            if (close < 0) {
              if (chunk.length - i < 24) {
                lastOpen = i;
                break;
              }
              continue;
            }
            if (markers.contains(new String(chunk, i + 1, close - i - 1, StandardCharsets.UTF_8))) {
              found++;
            }
          }
          carry = lastOpen < 0 ? new byte[0] : Arrays.copyOfRange(chunk, lastOpen, chunk.length);
        }
      }
      return found;
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Plumbing
  // ---------------------------------------------------------------------------------------------

  static Map<String, Object> runtime() {
    var out = new LinkedHashMap<String, Object>();
    out.put("java_version", System.getProperty("java.version"));
    out.put("java_vm", System.getProperty("java.vm.name"));
    out.put("os", System.getProperty("os.name") + " " + System.getProperty("os.version"));
    out.put("arch", System.getProperty("os.arch"));
    out.put("available_processors", Runtime.getRuntime().availableProcessors());
    out.put("max_heap_bytes", Runtime.getRuntime().maxMemory());
    out.put("jvm_args", ManagementFactory.getRuntimeMXBean().getInputArguments());
    return out;
  }

  static long millisSince(long startedNanos) {
    return (System.nanoTime() - startedNanos) / 1_000_000L;
  }

  static void sleepSeconds(double seconds) throws InterruptedException {
    Thread.sleep((long) (seconds * 1000));
  }

  static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** {@code --name value} pairs. */
  record Options(Map<String, String> values) {
    static Options parse(String[] args) {
      var values = new LinkedHashMap<String, String>();
      for (var i = 0; i < args.length; i++) {
        if (!args[i].startsWith("--") || i + 1 >= args.length) {
          throw new IllegalArgumentException("expected --name value at " + args[i]);
        }
        values.put(args[i].substring(2), args[++i]);
      }
      return new Options(Map.copyOf(values));
    }

    String required(String name) {
      var value = values.get(name);
      if (value == null) {
        throw new IllegalArgumentException("--" + name + " is required");
      }
      return value;
    }

    int integer(String name, int fallback) {
      return values.containsKey(name) ? Integer.parseInt(values.get(name)) : fallback;
    }

    double decimal(String name, double fallback) {
      return values.containsKey(name) ? Double.parseDouble(values.get(name)) : fallback;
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
