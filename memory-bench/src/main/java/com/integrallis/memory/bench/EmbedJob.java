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

import com.integrallis.memory.bench.dataset.LongMemEvalEvalSet;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * One embedding job for the two LongMemEval-S legs that need texts nobody has embedded yet, run on
 * a bench box and merged back into the laptop's digest-keyed caches.
 *
 * <ul>
 *   <li><b>{@code 289}</b>: #289's confirmation run, LongMemEval-S questions 125–499, every query
 *       and document text exactly as {@link DatasetSweep#embeddingInputs} builds it with prefixes
 *       {@code none} (E130's route).
 *   <li><b>{@code c5}</b>: C5 (#266), the LongMemEval-S fact leg: every query and record key of the
 *       arms {@code raw}, {@code only|fused|expand|merge:userfact} exactly as {@link
 *       DerivativeKeySweep#entries} builds them from the derived haystack file.
 * </ul>
 *
 * <p>Texts are rebuilt from the dataset files by the same code the sweeps run, never shipped: a
 * manifest carries digests ({@link EmbeddingCache#digest}) and where each text comes from, and the
 * box refuses a manifest digest it cannot rebuild.
 *
 * <pre>
 *   manifest &lt;longmemeval-s.json&gt; &lt;derived longmemeval-s.jsonl&gt; &lt;out dir&gt; [held.vec ...]
 *   embed    &lt;longmemeval-s.json&gt; &lt;derived longmemeval-s.jsonl&gt; &lt;manifest.tsv&gt; &lt;cache dir&gt;
 *            &lt;timing.tsv&gt;   (-Dembedjob.workers, .chunk, .seed, .skip, .count, .minutes)
 *   compare  &lt;a.vec&gt; &lt;b.vec&gt;
 *   keys     &lt;a.vec&gt; &lt;out.tsv&gt;
 * </pre>
 */
public final class EmbedJob {

  static final String MODEL = DatasetSweep.shortNames().get("gemma-300m");
  static final int DIMENSION = 768;
  static final List<String> C5_ARMS =
      List.of("raw", "only:userfact", "fused:userfact", "expand:userfact", "merge:userfact");

  private EmbedJob() {}

  /** One text a job needs, and where it was first found. */
  record Need(String digest, String text, Set<String> jobs, String locator) {}

  public static void main(String[] args) throws IOException {
    switch (args.length == 0 ? "" : args[0]) {
      case "manifest" -> manifest(args);
      case "embed" -> embed(args);
      case "compare" -> compare(Path.of(args[1]), Path.of(args[2]));
      case "keys" -> keys(Path.of(args[1]), Path.of(args[2]));
      default -> throw new IllegalArgumentException("usage: manifest|embed|compare|keys ...");
    }
  }

  /** Every text both jobs embed, deduplicated by digest, in a fixed order. */
  static Map<String, Need> needs(Path longMemEval, Path derived) throws IOException {
    var out = new LinkedHashMap<String, Need>();
    var evalSet = LongMemEvalEvalSet.load(longMemEval, 125, 375, null);
    var keys = new ArrayList<String>();
    var texts =
        DatasetSweep.embeddingInputs(
            evalSet.queries(), new DatasetSweep.EmbeddingPrefixes("none", "", ""), keys);
    for (var i = 0; i < texts.size(); i++) {
      add(out, texts.get(i), "289", "lme-s@125:" + keys.get(i));
    }
    System.out.printf(
        "289: %s, %d queries, %d texts before dedup%n",
        evalSet.name(), evalSet.queries().size(), texts.size());
    var haystacks = DerivativeKeySweep.read(derived);
    var c5 = 0;
    for (var haystack : haystacks) {
      for (var query : haystack.queries()) {
        add(out, query.text(), "c5", "c5:" + haystack.id() + ":query:" + query.id());
        c5++;
      }
      for (var arm : C5_ARMS) {
        for (var entry : DerivativeKeySweep.entries(arm, haystack)) {
          add(out, entry.key(), "c5", "c5:" + haystack.id() + ":" + arm + ":" + entry.id());
          c5++;
        }
      }
    }
    System.out.printf("c5: %d haystacks, %d texts before dedup%n", haystacks.size(), c5);
    return out;
  }

  private static void add(Map<String, Need> out, String text, String job, String locator) {
    var digest = EmbeddingCache.digest(text);
    var need = out.get(digest);
    if (need == null) {
      var jobs = new LinkedHashSet<String>();
      jobs.add(job);
      out.put(digest, new Need(digest, text, jobs, locator));
    } else {
      need.jobs().add(job);
    }
  }

  private static void manifest(String[] args) throws IOException {
    var needs = needs(Path.of(args[1]), Path.of(args[2]));
    var outDir = Files.createDirectories(Path.of(args[3]));
    var held = new HashSet<String>();
    for (var i = 4; i < args.length; i++) {
      var records = EmbeddingCache.readRecords(Path.of(args[i])).keySet();
      held.addAll(records);
      System.out.printf(
          "held: %s, %d records%n", DisplayPaths.of(Path.of(args[i])), records.size());
    }
    var lines = new ArrayList<String>();
    lines.add("digest\tjobs\tchars\tlocator");
    var check = new ArrayList<String>();
    check.add("digest\tjobs\tchars\tlocator");
    var counts = new LinkedHashMap<String, long[]>(); // job -> {distinct, held, todo, todoChars}
    for (var job : List.of("289", "c5", "both", "union")) {
      counts.put(job, new long[4]);
    }
    for (var need : needs.values()) {
      var isHeld = held.contains(need.digest());
      var chars = need.text().length();
      var buckets = new ArrayList<String>(need.jobs());
      if (need.jobs().size() > 1) {
        buckets.add("both");
      }
      buckets.add("union");
      for (var bucket : buckets) {
        var c = counts.get(bucket);
        c[0]++;
        if (isHeld) {
          c[1]++;
        } else {
          c[2]++;
          c[3] += chars;
        }
      }
      var row =
          need.digest()
              + "\t"
              + String.join(",", need.jobs())
              + "\t"
              + chars
              + "\t"
              + need.locator();
      if (isHeld) {
        check.add(row);
      } else {
        lines.add(row);
      }
    }
    Files.write(outDir.resolve("manifest.tsv"), lines, StandardCharsets.UTF_8);
    // A fixed sample of texts the laptop caches already hold, for the box to re-embed: the
    // cross-check that the box produces the vectors those caches carry.
    var heldRows = new ArrayList<>(check.subList(1, check.size()));
    Collections.shuffle(heldRows, new Random(20261109L));
    var sample = new ArrayList<String>();
    sample.add(check.getFirst());
    sample.addAll(heldRows.subList(0, Math.min(64, heldRows.size())));
    Files.write(outDir.resolve("check-held.tsv"), sample, StandardCharsets.UTF_8);
    var summary = new ArrayList<String>();
    summary.add("job\tdistinct\theld\tto_embed\tto_embed_chars");
    counts.forEach(
        (job, c) -> summary.add(job + "\t" + c[0] + "\t" + c[1] + "\t" + c[2] + "\t" + c[3]));
    Files.write(outDir.resolve("summary.tsv"), summary, StandardCharsets.UTF_8);
    summary.forEach(System.out::println);
  }

  static List<String[]> rows(Path manifest) throws IOException {
    var rows = new ArrayList<String[]>();
    for (var line : Files.readAllLines(manifest, StandardCharsets.UTF_8)) {
      if (!line.isBlank() && !line.startsWith("digest")) {
        rows.add(line.split("\t", -1));
      }
    }
    return rows;
  }

  private static void embed(String[] args) throws IOException {
    var needs = needs(Path.of(args[1]), Path.of(args[2]));
    var rows = rows(Path.of(args[3]));
    var cacheDir = Path.of(args[4]).toAbsolutePath();
    var timing = Path.of(args[5]);
    var workers = Integer.getInteger("embedjob.workers", 1);
    var chunk = Integer.getInteger("embedjob.chunk", 16 * workers);
    var seed = Long.getLong("embedjob.seed", 0L);
    var skip = Integer.getInteger("embedjob.skip", 0);
    var count = Integer.getInteger("embedjob.count", Integer.MAX_VALUE);
    var minutes = Double.parseDouble(System.getProperty("embedjob.minutes", "0"));
    var missing = 0;
    for (var row : rows) {
      if (!needs.containsKey(row[0])) {
        missing++;
      }
    }
    if (missing > 0) {
      throw new IllegalStateException(
          missing + " manifest digests are not rebuilt from these dataset files; refusing");
    }
    if (seed != 0L) {
      Collections.shuffle(rows, new Random(seed));
    }
    var selected = rows.subList(Math.min(skip, rows.size()), Math.min(rows.size(), skip + count));
    var texts = selected.stream().map(r -> needs.get(r[0]).text()).toList();
    System.setProperty("memory.bench.embeddingCache", cacheDir.toString());
    System.out.printf(
        "embed: %d of %d manifest rows selected (seed %d, skip %d), workers %d, chunk %d, %s min%n",
        texts.size(), rows.size(), seed, skip, workers, chunk, minutes > 0 ? minutes : "no limit");
    var opened = Instant.now();
    try (var embedder = ParallelEmbedder.open(MODEL, workers)) {
      System.out.printf(
          "opened %d workers of %s in %ds, %d-d%n",
          embedder.workerCount(),
          MODEL,
          Duration.between(opened, Instant.now()).toSeconds(),
          embedder.dimension());
      if (embedder.dimension() != DIMENSION) {
        throw new IllegalStateException(
            "expected " + DIMENSION + "-d, got " + embedder.dimension());
      }
      var cache = EmbeddingCache.open(MODEL, DIMENSION);
      var heldAtStart = cache.cachedCount(texts);
      System.out.printf(
          "cache %s: %d held, %d of the selection held%n",
          cache.file(), cache.loadedCount(), heldAtStart);
      // A resumed run appends to the timing it found, so a restart never erases earlier evidence.
      if (!Files.exists(timing)) {
        Files.writeString(
            timing,
            "chunk\ttexts\tchars\tseconds\tcum_texts\tcum_seconds\tstarted_utc\n",
            StandardCharsets.UTF_8);
      }
      var status = System.getProperty("embedjob.status");
      var started = Instant.now();
      var cumTexts = 0;
      var embeddedNow = 0;
      writeStatus(status, "RUNNING", heldAtStart, 0, texts.size(), started);
      for (var from = 0; from < texts.size(); from += chunk) {
        if (minutes > 0
            && Duration.between(started, Instant.now()).toMillis() > (long) (minutes * 60_000)) {
          System.out.println("time limit reached");
          break;
        }
        var part = texts.subList(from, Math.min(texts.size(), from + chunk));
        var chars = part.stream().mapToLong(String::length).sum();
        var heldInPart = cache.cachedCount(part);
        var t0 = Instant.now();
        cache.embedAll(part, embedder);
        var seconds = Duration.between(t0, Instant.now()).toMillis() / 1000.0;
        cumTexts += part.size();
        embeddedNow += part.size() - heldInPart;
        var line =
            String.format(
                "%d\t%d\t%d\t%.3f\t%d\t%.3f\t%s",
                from / chunk,
                part.size(),
                chars,
                seconds,
                cumTexts,
                Duration.between(started, Instant.now()).toMillis() / 1000.0,
                t0);
        Files.writeString(
            timing, line + "\n", StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.APPEND);
        writeStatus(status, "RUNNING", heldAtStart, embeddedNow, texts.size(), started);
      }
      writeStatus(
          status,
          cumTexts == texts.size() ? "DONE" : "STOPPED",
          heldAtStart,
          embeddedNow,
          texts.size(),
          started);
      System.out.printf(
          "done: %d texts in %.1fs, %d shortened to fit the window%n",
          cumTexts,
          Duration.between(started, Instant.now()).toMillis() / 1000.0,
          embedder.truncatedCount());
    }
  }

  /**
   * The job's state for a poller, rewritten atomically after every chunk: texts held when this run
   * started, texts embedded by it, the rate over this run, and the time left at that rate.
   */
  private static void writeStatus(
      String path, String state, int held, int embedded, int total, Instant started)
      throws IOException {
    if (path == null) {
      return;
    }
    var seconds = Math.max(1e-3, Duration.between(started, Instant.now()).toMillis() / 1000.0);
    var rate = embedded / seconds;
    var left = Math.max(0, total - held - embedded);
    var etaHours = rate > 0 ? left / rate / 3600.0 : -1;
    var body =
        String.format(
            "state=%s%ntotal=%d%nheld_at_start=%d%nembedded_this_run=%d%ndone=%d%nleft=%d%n"
                + "rate_texts_per_s=%.4f%neta_hours=%.2f%nrun_started=%s%nupdated=%s%n",
            state,
            total,
            held,
            embedded,
            held + embedded,
            left,
            rate,
            etaHours,
            started,
            Instant.now());
    var target = Path.of(path);
    var tmp = target.resolveSibling(target.getFileName() + ".tmp");
    Files.writeString(tmp, body, StandardCharsets.UTF_8);
    Files.move(
        tmp,
        target,
        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
  }

  /** What {@code compare} found: byte identity first, numeric closeness only where it fails. */
  record Comparison(
      int left, int right, int shared, int identical, double maxAbsDiff, double minCosine) {
    int differing() {
      return shared - identical;
    }

    String describe() {
      return String.format(
          "compare: %d records in a, %d in b, %d shared, %d byte-identical, %d differ"
              + " (max |diff| %.3g, min cosine %.9f)",
          left, right, shared, identical, differing(), maxAbsDiff, minCosine);
    }
  }

  private static void compare(Path a, Path b) {
    System.out.println(
        compare(EmbeddingCache.readRecords(a), EmbeddingCache.readRecords(b)).describe());
  }

  /** Compares two digest-keyed caches on their shared digests. */
  static Comparison compare(Map<String, float[]> left, Map<String, float[]> right) {
    var overlap = 0;
    var identical = 0;
    var maxAbs = 0.0;
    var minCos = 1.0;
    for (var entry : left.entrySet()) {
      var other = right.get(entry.getKey());
      if (other == null) {
        continue;
      }
      overlap++;
      var x = entry.getValue();
      // Float.floatToRawIntBits equality: byte identity, not numeric closeness.
      var same = x.length == other.length;
      for (var i = 0; same && i < x.length; i++) {
        same = Float.floatToRawIntBits(x[i]) == Float.floatToRawIntBits(other[i]);
      }
      if (same) {
        identical++;
        continue;
      }
      double dot = 0;
      double nx = 0;
      double ny = 0;
      for (var i = 0; i < Math.min(x.length, other.length); i++) {
        maxAbs = Math.max(maxAbs, Math.abs(x[i] - other[i]));
        dot += x[i] * other[i];
        nx += x[i] * x[i];
        ny += other[i] * other[i];
      }
      minCos = Math.min(minCos, dot / Math.sqrt(nx * ny));
    }
    return new Comparison(left.size(), right.size(), overlap, identical, maxAbs, minCos);
  }

  /** Writes the cache's digests, one per line under a header, and returns how many. */
  static int keys(Path cache, Path out) throws IOException {
    var lines = new ArrayList<String>();
    lines.add("digest");
    lines.addAll(EmbeddingCache.readRecords(cache).keySet());
    Files.write(out, lines, StandardCharsets.UTF_8);
    System.out.printf("%d keys -> %s%n", lines.size() - 1, out);
    return lines.size() - 1;
  }
}
