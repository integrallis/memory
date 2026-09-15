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
package com.integrallis.memory.store.embedded;

import com.integrallis.memory.api.store.DocumentStore;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.function.Supplier;

/**
 * A {@link DocumentStore} that survives restarts: an append-only log on disk, an index in memory.
 *
 * <p>Every mutation appends one line to the log and updates the index; reads never touch disk, so
 * retrieval keeps the in-memory store's characteristics. On open, the log replays into the index —
 * last write wins, deletions are tombstones — which is what makes a partially-written tail
 * harmless: a torn final line is dropped and everything before it stands.
 *
 * <p>Records are length-prefixed exactly like the codecs, so no value — however adversarial,
 * including text containing newlines or mimicking the format — can be mistaken for a record
 * boundary. That property is the reason this is a hand-rolled log rather than a line-per-JSON file.
 *
 * <p><b>Durability contract:</b> writes are flushed to the OS on every mutation and {@code fsync}ed
 * on {@link #close}. A power loss can therefore lose recent writes that the OS had not yet flushed
 * — the honest guarantee is "survives process restart", not "survives power loss". Per-write fsync
 * is available via {@link #syncEveryWrite(boolean)} at roughly an order of magnitude in cost;
 * measure before choosing it.
 *
 * <p>Compaction is manual ({@link #compact()}): the log grows with overwrites and deletions, and a
 * store that silently rewrote itself during a benchmark would perturb what is being measured.
 */
public final class FileDocumentStore implements DocumentStore {

  private static final String PUT = "P";
  private static final String DELETE = "D";

  private final ConcurrentSkipListMap<String, Entry> entries = new ConcurrentSkipListMap<>();
  private final Supplier<Instant> clock;
  private final Path log;
  private final Object writeLock = new Object();
  private BufferedWriter writer;
  private volatile boolean syncEveryWrite;
  private final boolean strictReplay;

  private record Entry(String value, Instant expiresAt) {
    boolean isExpiredAt(Instant now) {
      return expiresAt != null && !now.isBefore(expiresAt);
    }
  }

  /** Opens (creating if absent) a store backed by {@code log}, replaying whatever it holds. */
  public FileDocumentStore(Path log) {
    this(log, Instant::now);
  }

  public FileDocumentStore(Path log, Supplier<Instant> clock) {
    this(log, clock, false);
  }

  /** Opens a log without silently dropping malformed trailing records. */
  public static FileDocumentStore strict(Path log) {
    return new FileDocumentStore(log, Instant::now, true);
  }

  private FileDocumentStore(Path log, Supplier<Instant> clock, boolean strictReplay) {
    this.log = Objects.requireNonNull(log, "log");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.strictReplay = strictReplay;
    try {
      var parent = log.toAbsolutePath().getParent();
      if (parent != null) {
        Files.createDirectories(parent);
      }
      if (Files.exists(log)) {
        replay();
      }
      this.writer =
          Files.newBufferedWriter(
              log, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot open document log at " + log, e);
    }
  }

  /** Whether every mutation forces the write to the device. Off by default; measure before on. */
  public void syncEveryWrite(boolean sync) {
    this.syncEveryWrite = sync;
  }

  @Override
  public void put(String key, String value) {
    write(key, requireValue(value), null);
  }

  @Override
  public void put(String key, String value, Duration ttl) {
    Objects.requireNonNull(ttl, "ttl");
    if (ttl.isZero() || ttl.isNegative()) {
      throw new IllegalArgumentException("ttl must be positive: " + ttl);
    }
    write(key, requireValue(value), now().plus(ttl));
  }

  @Override
  public boolean putIfAbsent(String key, String value) {
    requireValue(value);
    synchronized (writeLock) {
      var existing = entries.get(requireKey(key));
      if (existing != null && !existing.isExpiredAt(now())) {
        return false;
      }
      write(key, value, null);
      return true;
    }
  }

  @Override
  public Optional<String> get(String key) {
    var entry = entries.get(requireKey(key));
    return entry == null || entry.isExpiredAt(now())
        ? Optional.empty()
        : Optional.of(entry.value());
  }

  @Override
  public boolean contains(String key) {
    return get(key).isPresent();
  }

  @Override
  public boolean delete(String key) {
    synchronized (writeLock) {
      var removed = entries.remove(requireKey(key));
      append(DELETE, key, null, null);
      return removed != null && !removed.isExpiredAt(now());
    }
  }

  @Override
  public List<String> keysWithPrefix(String prefix) {
    Objects.requireNonNull(prefix, "prefix");
    var asOf = now();
    return entries.tailMap(prefix).entrySet().stream()
        .takeWhile(e -> e.getKey().startsWith(prefix))
        .filter(e -> !e.getValue().isExpiredAt(asOf))
        .map(Map.Entry::getKey)
        .toList();
  }

  @Override
  public int size() {
    var asOf = now();
    return (int) entries.values().stream().filter(e -> !e.isExpiredAt(asOf)).count();
  }

  @Override
  public void clear() {
    synchronized (writeLock) {
      entries.keySet().forEach(key -> append(DELETE, key, null, null));
      entries.clear();
      flush();
    }
  }

  /**
   * Rewrites the log to hold only what the index currently believes, dropping the history of
   * overwrites, deletions and expiries. The old log is replaced atomically, so a crash mid-compact
   * leaves the previous log intact.
   */
  public void compact() {
    synchronized (writeLock) {
      var asOf = now();
      var temp = log.resolveSibling(log.getFileName() + ".compact");
      try {
        try (var out =
            Files.newBufferedWriter(
                temp,
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
          for (var entry : entries.entrySet()) {
            if (!entry.getValue().isExpiredAt(asOf)) {
              out.write(
                  record(
                      PUT, entry.getKey(), entry.getValue().value(), entry.getValue().expiresAt()));
            }
          }
        }
        writer.close();
        Files.move(
            temp,
            log,
            java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        writer =
            Files.newBufferedWriter(
                log, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
      } catch (IOException e) {
        throw new UncheckedIOException("cannot compact document log at " + log, e);
      }
    }
  }

  @Override
  public void close() {
    synchronized (writeLock) {
      try {
        writer.flush();
        try (var channel = java.nio.channels.FileChannel.open(log, StandardOpenOption.WRITE)) {
          channel.force(true);
        }
        writer.close();
      } catch (IOException e) {
        throw new UncheckedIOException("cannot close document log at " + log, e);
      }
    }
  }

  // ------------------------------------------------------------------

  private void write(String key, String value, Instant expiresAt) {
    synchronized (writeLock) {
      entries.put(requireKey(key), new Entry(value, expiresAt));
      append(PUT, key, value, expiresAt);
    }
  }

  private void append(String kind, String key, String value, Instant expiresAt) {
    try {
      writer.write(record(kind, key, value, expiresAt));
      flush();
    } catch (IOException e) {
      throw new UncheckedIOException("cannot append to document log at " + log, e);
    }
  }

  private void flush() {
    try {
      writer.flush();
      if (syncEveryWrite) {
        try (var channel = java.nio.channels.FileChannel.open(log, StandardOpenOption.WRITE)) {
          channel.force(false);
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException("cannot flush document log at " + log, e);
    }
  }

  /**
   * One log record: kind, key, expiry (empty when none) and value, each written as {@code
   * <length>:<value>} and separated by a space — the same length-prefixed discipline the record
   * codecs use, restated here because that encoder is core-internal and this module deliberately
   * depends only on the API.
   */
  private static String record(String kind, String key, String value, Instant expiresAt) {
    var out = new StringBuilder();
    appendPrefixed(out, kind);
    appendPrefixed(out, key);
    appendPrefixed(out, expiresAt == null ? "" : expiresAt.toString());
    appendPrefixed(out, value == null ? "" : value);
    return out.append('\n').toString();
  }

  /**
   * Length-prefixes an escaped value. A record must occupy exactly one physical line so replay can
   * bound a torn tail, but values legitimately contain newlines (a summary, a transcript) — found
   * by the adversarial test on the first run. Newlines and the escape character itself are escaped;
   * the length is of the ESCAPED text, so the reader still needs no lookahead.
   */
  private static void appendPrefixed(StringBuilder out, String value) {
    if (!out.isEmpty()) {
      out.append(' ');
    }
    var escaped = escape(value);
    out.append(escaped.length()).append(':').append(escaped);
  }

  private static String escape(String value) {
    var out = new StringBuilder(value.length());
    for (var i = 0; i < value.length(); i++) {
      var c = value.charAt(i);
      switch (c) {
        case '\\' -> out.append("\\\\");
        case '\n' -> out.append("\\n");
        case '\r' -> out.append("\\r");
        default -> out.append(c);
      }
    }
    return out.toString();
  }

  private static String unescape(String value) {
    if (value.indexOf('\\') < 0) {
      return value;
    }
    var out = new StringBuilder(value.length());
    for (var i = 0; i < value.length(); i++) {
      var c = value.charAt(i);
      if (c != '\\' || i + 1 >= value.length()) {
        out.append(c);
        continue;
      }
      var next = value.charAt(++i);
      out.append(
          switch (next) {
            case 'n' -> '\n';
            case 'r' -> '\r';
            case '\\' -> '\\';
            default -> throw new IllegalArgumentException("unknown escape \\" + next);
          });
    }
    return out.toString();
  }

  /** Reads back what {@link #appendPrefixed} wrote, refusing anything malformed. */
  private static final class Cursor {
    private final String text;
    private int at;

    Cursor(String text) {
      this.text = text;
    }

    String next() {
      if (at >= text.length()) {
        throw new IllegalArgumentException("record ended early");
      }
      if (at > 0) {
        if (text.charAt(at) != ' ') {
          throw new IllegalArgumentException("expected a separator at " + at);
        }
        at++;
      }
      var colon = text.indexOf(':', at);
      if (colon < 0) {
        throw new IllegalArgumentException("missing length prefix at " + at);
      }
      int length;
      try {
        length = Integer.parseInt(text, at, colon, 10);
      } catch (NumberFormatException e) {
        throw new IllegalArgumentException("unreadable length prefix at " + at, e);
      }
      if (length < 0 || colon + 1 + length > text.length()) {
        throw new IllegalArgumentException("length " + length + " overruns the record");
      }
      var value = text.substring(colon + 1, colon + 1 + length);
      at = colon + 1 + length;
      return unescape(value);
    }
  }

  private void replay() throws IOException {
    if (strictReplay && Files.size(log) > 0) {
      try (var input = java.nio.channels.FileChannel.open(log, StandardOpenOption.READ)) {
        var last = java.nio.ByteBuffer.allocate(1);
        input.read(last, input.size() - 1);
        if (last.array()[0] != '\n') {
          throw new IllegalStateException("Structured document log has an unterminated record");
        }
      }
    }
    var lines = Files.readAllLines(log, StandardCharsets.UTF_8);
    var replayed = 0;
    for (var line : lines) {
      if (line.isEmpty()) {
        continue;
      }
      try {
        var cursor = new Cursor(line);
        var kind = cursor.next();
        var key = cursor.next();
        var expiry = cursor.next();
        var value = cursor.next();
        if (strictReplay
            && (!(PUT.equals(kind) || DELETE.equals(kind)) || cursor.at != line.length())) {
          throw new IllegalArgumentException("Unknown operation or trailing record data");
        }
        if (DELETE.equals(kind)) {
          entries.remove(key);
        } else {
          entries.put(key, new Entry(value, expiry.isEmpty() ? null : Instant.parse(expiry)));
        }
        replayed++;
      } catch (RuntimeException torn) {
        // A crash can only tear the final record; anything earlier failing means real corruption.
        if (strictReplay || replayed < lines.size() - 1) {
          throw new IllegalStateException(
              "document log corrupt at record " + (replayed + 1) + " of " + log, torn);
        }
      }
    }
  }

  private Instant now() {
    return Objects.requireNonNull(clock.get(), "clock returned null");
  }

  private static String requireKey(String key) {
    Objects.requireNonNull(key, "key");
    if (key.isEmpty()) {
      throw new IllegalArgumentException("key must not be empty");
    }
    return key;
  }

  private static String requireValue(String value) {
    return Objects.requireNonNull(value, "value");
  }
}
