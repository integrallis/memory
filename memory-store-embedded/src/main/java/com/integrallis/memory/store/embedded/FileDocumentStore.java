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
 * harmless: a torn final line is dropped, the log is cut back to the record before it, and
 * everything before it stands. {@link #tornBytesDropped()} reports what was cut.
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
 * <p>Compaction ({@link #compact()}) runs only when called: the log grows with overwrites and
 * deletions, and a store that silently rewrote itself during a benchmark would perturb what is
 * being measured. Segment erasure calls it, because a deleted value stays in the file until then
 * (#317).
 */
public final class FileDocumentStore implements DocumentStore {

  private static final String PUT = "P";
  private static final String DELETE = "D";

  /** The first record of a compacted log: its incarnation and a random id (#61). */
  private static final String INCARNATION = "H";

  private final ConcurrentSkipListMap<String, Entry> entries = new ConcurrentSkipListMap<>();
  private final Supplier<Instant> clock;
  private final Path log;
  private final Object writeLock = new Object();
  private BufferedWriter writer;
  private volatile boolean syncEveryWrite;
  private final boolean strictReplay;
  private long tornBytesDropped;
  private long compactions;
  private volatile long incarnation;
  private boolean closed;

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
      // Opening deletes nothing (#317): a reader may open the log while a writer compacts it, and
      // the temporary file is then that compaction's. A stale one a crash left behind is removed
      // by the writer (deleteStaleTemporaryFile) and overwritten by the next compaction.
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

  /**
   * How many bytes of a torn final record opening this log cut off: 0 when the log ended at a
   * complete record. A crash mid-append leaves such a tail; it is never applied, and the log is
   * truncated to its last complete record (and the cut forced to the device) before anything is
   * appended, so a later record cannot be glued onto it. Each repair is also logged at WARNING.
   */
  public long tornBytesDropped() {
    return tornBytesDropped;
  }

  /**
   * Cuts a torn final record found at open now, rather than at this store's first write (#317): for
   * the process that holds the log as its writer, so a restart reports a tear once. A reader never
   * calls this.
   */
  public void cutTornTail() {
    synchronized (writeLock) {
      try {
        cutTornTailBeforeWriting();
      } catch (IOException e) {
        throw new UncheckedIOException("cannot cut the torn tail of " + log, e);
      }
    }
  }

  private volatile Runnable midRecord;

  /**
   * Test seam (#317): runs {@code hook} after the first half of each record is written and flushed,
   * before the rest, as a writer mid-append leaves the file; null to stop.
   */
  public void midRecordHook(Runnable hook) {
    this.midRecord = hook;
  }

  /**
   * Deletes the temporary file a compaction that crashed before its rename left beside the log
   * (#317). It is never read, but it holds a copy of the entries live at that moment. Only the
   * process holding the store as its writer calls this: a reader opening the log while a writer
   * compacts it would otherwise delete that compaction's file and fail it.
   */
  public void deleteStaleTemporaryFile() {
    synchronized (compactLock) {
      try {
        Files.deleteIfExists(compactionTemp());
      } catch (IOException e) {
        throw new UncheckedIOException("cannot delete " + compactionTemp(), e);
      }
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
   * overwrites, deletions and expiries: a deleted value's bytes leave the file only here (#317).
   *
   * <p><b>Copy-on-write, so writes keep flowing.</b> The write lock is held twice, briefly, and not
   * for the rewrite: once to copy the index and note where the log ends, and once at the end to
   * append whatever was written meanwhile and swap the files. In between, the snapshot is written
   * to {@code <log>.compact} with the lock released, so a {@code put} or {@code delete} during the
   * rewrite waits for neither the write nor the device sync. What it wrote is in the log's tail and
   * is copied, byte for byte, onto the end of the new file before the swap, so replay — last write
   * wins — reads the same state. A value deleted <em>during</em> the rewrite is still in the
   * snapshot, ahead of its deletion record, and leaves the file at the next compaction; erasure
   * deletes before it compacts, so its values are not in the snapshot.
   *
   * <p><b>Crash-safe by write-then-rename.</b> The temporary file is forced to the device before
   * the atomic rename and the directory after it. A crash before the rename leaves the previous log
   * whole (the next open deletes the stale temporary file); a crash after it leaves the new one.
   * The log is never edited in place, so a compaction cannot tear it. Forced whether or not {@link
   * #syncEveryWrite(boolean)} is on, because erasure certifies a physical deletion on the strength
   * of this call. Compactions of one store run one at a time.
   *
   * <p>Cost: one sequential write of every live entry and two device syncs, outside the write lock;
   * inside it, a copy of the index and the tail appended since.
   *
   * @throws UncheckedIOException if the rewrite fails; the previous log is then left in place and
   *     the store keeps appending to it
   */
  @Override
  public void compact() {
    synchronized (compactLock) {
      var temp = compactionTemp();
      java.util.List<Map.Entry<String, Entry>> snapshot;
      long mark;
      Instant asOf;
      synchronized (writeLock) {
        try {
          cutTornTailBeforeWriting();
          writer.flush();
          mark = Files.size(log);
        } catch (IOException e) {
          throw new UncheckedIOException("cannot compact document log at " + log, e);
        }
        snapshot = new java.util.ArrayList<>(entries.entrySet());
        asOf = now();
      }
      afterSnapshot.run();
      var nextIncarnation = incarnation + 1;
      try (var channel =
              java.nio.channels.FileChannel.open(
                  temp,
                  StandardOpenOption.CREATE,
                  StandardOpenOption.TRUNCATE_EXISTING,
                  StandardOpenOption.WRITE);
          var out =
              new BufferedWriter(
                  java.nio.channels.Channels.newWriter(channel, StandardCharsets.UTF_8))) {
        out.write(
            record(INCARNATION, "", nextIncarnation + " " + java.util.UUID.randomUUID(), null));
        for (var entry : snapshot) {
          if (!entry.getValue().isExpiredAt(asOf)) {
            out.write(
                record(
                    PUT, entry.getKey(), entry.getValue().value(), entry.getValue().expiresAt()));
          }
        }
        out.flush();
        channel.force(true);
      } catch (IOException | RuntimeException e) {
        deleteQuietly(temp);
        throw new UncheckedIOException(
            "cannot compact document log at " + log,
            e instanceof IOException io ? io : new IOException(e));
      }
      synchronized (writeLock) {
        try {
          writer.flush();
          appendTail(temp, mark);
          beforeSwap.run();
          // Closed before the rename, so a platform that cannot replace an open file can too.
          writer.close();
          try {
            Files.move(
                temp,
                log,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE);
          } catch (IOException e) {
            deleteQuietly(temp);
            throw e;
          } finally {
            // On the new log after a rename, on the previous one, intact, after a failed one.
            writer =
                Files.newBufferedWriter(
                    log,
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
          }
          forceDirectory(log);
          compactions++;
          incarnation = nextIncarnation;
        } catch (IOException e) {
          deleteQuietly(temp);
          throw new UncheckedIOException("cannot compact document log at " + log, e);
        }
      }
    }
  }

  /**
   * Copies the log's bytes from {@code from} to its end onto the end of {@code temp}, and forces
   * {@code temp}: the records written while the snapshot was being written, each already a whole
   * line because every append is flushed under the write lock.
   */
  private void appendTail(Path temp, long from) throws IOException {
    try (var source = java.nio.channels.FileChannel.open(log, StandardOpenOption.READ);
        var target =
            java.nio.channels.FileChannel.open(
                temp, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
      var size = source.size();
      var at = from;
      while (at < size) {
        at += source.transferTo(at, size - at, target);
      }
      target.force(true);
    }
  }

  private volatile Runnable appended = () -> {};

  /**
   * Runs {@code listener} after every record this store appends, holding its write lock (#61: the
   * object-store floor measures how long the bucket has been behind from the oldest write it has
   * not shipped). It must be cheap and must not call back into this store.
   */
  public void onAppend(Runnable listener) {
    this.appended = Objects.requireNonNull(listener, "listener");
  }

  /**
   * Which rewrite of the log this is: 0 for a log never compacted, then one more for each {@link
   * #compact()}, which writes it, with a random id, as the rewritten log's first record (#61). Two
   * logs whose first bytes agree are therefore the same incarnation, and within one incarnation a
   * log only grows: a shorter copy of it has lost a tail, never been compacted.
   */
  public long incarnation() {
    return incarnation;
  }

  /**
   * The incarnation of the log at {@code log} read from its first record, without opening it: 0
   * when the file is missing, empty, or was never compacted.
   *
   * @throws UncheckedIOException if the file cannot be read
   */
  public static long incarnationOf(Path log) {
    try {
      if (!Files.isRegularFile(log) || Files.size(log) == 0) {
        return 0;
      }
      try (var in = Files.newInputStream(log)) {
        var head = in.readNBytes(4096);
        var newline = indexOf(head, (byte) '\n', 0);
        if (newline < 0) {
          return 0;
        }
        var line = new String(head, 0, newline, StandardCharsets.UTF_8);
        var cursor = new Cursor(line);
        if (!INCARNATION.equals(cursor.next())) {
          return 0;
        }
        cursor.next();
        cursor.next();
        return parseIncarnation(cursor.next());
      }
    } catch (IllegalArgumentException malformed) {
      return 0;
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read the first record of " + log, e);
    }
  }

  private static long parseIncarnation(String value) {
    var space = value.indexOf(' ');
    return Long.parseLong(space < 0 ? value : value.substring(0, space));
  }

  /** Serialises compactions of this store; never held with {@link #writeLock} first. */
  private final Object compactLock = new Object();

  /** Test seams; no-ops unless {@link #compactionHooks} set them. */
  private volatile Runnable afterSnapshot = () -> {};

  private volatile Runnable beforeSwap = () -> {};

  /**
   * Test seam (#317): {@code afterSnapshot} runs after each compaction's snapshot, with the write
   * lock released, where a concurrent write lands; {@code beforeSwap} runs once the temporary file
   * is complete and forced and before it is renamed over the log, where a crash would strike. Not
   * for production use.
   */
  public void compactionHooks(Runnable afterSnapshot, Runnable beforeSwap) {
    this.afterSnapshot = Objects.requireNonNull(afterSnapshot, "afterSnapshot");
    this.beforeSwap = Objects.requireNonNull(beforeSwap, "beforeSwap");
  }

  /**
   * How many times {@link #compact()} has rewritten the log since this store was opened: the cost a
   * batched erasure purge is meant to keep at one per pass (#317).
   */
  public long compactions() {
    synchronized (writeLock) {
      return compactions;
    }
  }

  private Path compactionTemp() {
    return log.resolveSibling(log.getFileName() + ".compact");
  }

  /**
   * Forces {@code file}'s directory to the device, so a rename into it survives power loss. A
   * platform that cannot open a directory for this (Windows) leaves the rename to its file system's
   * own journal.
   */
  private static void forceDirectory(Path file) throws IOException {
    var parent = file.toAbsolutePath().getParent();
    if (parent == null) {
      return;
    }
    try (var channel = java.nio.channels.FileChannel.open(parent, StandardOpenOption.READ)) {
      channel.force(true);
    } catch (java.nio.file.AccessDeniedException unsupported) {
      // Windows refuses to open a directory as a channel; NTFS journals the rename itself.
    }
  }

  private static void deleteQuietly(Path path) {
    try {
      Files.deleteIfExists(path);
    } catch (IOException ignored) {
      // The caller is already reporting the failure that left it.
    }
  }

  /**
   * A consistent read of the log's complete records, for a caller that ships the log elsewhere
   * (#61).
   *
   * @param compactions how many compactions this log had been through when {@code offset} was read;
   *     a reader passes back the value of the read it continues
   * @param offset where {@link #bytes} begin: the offset asked for, or 0 when the log was rewritten
   *     since (a compaction) and must be read again from its start
   * @param end the end of the log's last complete record when this was read
   * @param bytes the log's bytes from {@code offset}, ending at a record boundary
   * @param incarnation the log's {@link #incarnation()} when this was read
   */
  public record LogRead(long compactions, long incarnation, long offset, long end, byte[] bytes) {
    public LogRead {
      bytes = bytes.clone();
    }

    @Override
    public byte[] bytes() {
      return bytes.clone();
    }

    /** Whether more complete records follow {@link #bytes} (the read was cut at its maximum). */
    public boolean truncated() {
      return offset + bytes.length < end;
    }
  }

  /**
   * Reads the log's bytes from {@code from}, ending at a record boundary, under the write lock so
   * no record is half-written when the read is taken (#61). An object-store floor ships the log as
   * immutable segments this way: each read continues the last from where it ended, and the
   * concatenation of the reads is the log, byte for byte.
   *
   * <p>If the log was rewritten ({@link #compact()}) since the read being continued, which the
   * caller tells by passing back that read's {@link LogRead#compactions()}, the read starts again
   * at 0: the rewritten log shares no prefix with the old one. A torn final record found at open
   * and not yet cut is never included. Reads only; nothing is written or cut.
   *
   * @param from the offset to continue from: the previous read's {@code offset + bytes.length}
   * @param compactionsSeen the previous read's {@link LogRead#compactions()}, 0 for a first read of
   *     a freshly opened store
   * @param maxBytes the most bytes to return; the read ends at a record boundary only when it is
   *     not cut short by this ({@link LogRead#truncated()})
   */
  public LogRead readCommitted(long from, long compactionsSeen, int maxBytes) {
    if (maxBytes <= 0) {
      throw new IllegalArgumentException("maxBytes must be positive: " + maxBytes);
    }
    synchronized (writeLock) {
      try {
        if (!closed) {
          writer.flush();
        }
        var size = Files.exists(log) ? Files.size(log) : 0L;
        var cut = pendingCut;
        var end = cut != null ? Math.min(cut[0], size) : size;
        var start = compactions != compactionsSeen || from < 0 || from > end ? 0L : from;
        var length = (int) Math.min(end - start, maxBytes);
        var bytes = new byte[length];
        if (length > 0) {
          try (var channel = java.nio.channels.FileChannel.open(log, StandardOpenOption.READ)) {
            var buffer = java.nio.ByteBuffer.wrap(bytes);
            var at = start;
            while (buffer.hasRemaining()) {
              var read = channel.read(buffer, at);
              if (read < 0) {
                throw new IOException("document log " + log + " ended early at " + at);
              }
              at += read;
            }
          }
        }
        return new LogRead(compactions, incarnation, start, end, bytes);
      } catch (IOException e) {
        throw new UncheckedIOException("cannot read document log at " + log, e);
      }
    }
  }

  @Override
  public void close() {
    synchronized (writeLock) {
      closed = true;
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
      cutTornTailBeforeWriting();
      var line = record(kind, key, value, expiresAt);
      var hook = midRecord;
      if (hook != null && line.length() > 1) {
        // Test seam: half a record written and flushed, as a writer mid-append leaves the file.
        var half = line.length() / 2;
        writer.write(line, 0, half);
        writer.flush();
        hook.run();
        writer.write(line, half, line.length() - half);
      } else {
        writer.write(line);
      }
      flush();
      appended.run();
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
    var bytes = Files.readAllBytes(log);
    if (strictReplay && bytes.length > 0 && bytes[bytes.length - 1] != '\n') {
      throw new IllegalStateException("Structured document log has an unterminated record");
    }
    // Records are split on the newline byte, which never occurs inside a multi-byte UTF-8
    // sequence, and each line is decoded strictly: a tear inside a character is an unreadable
    // record, not a replacement character in a value.
    var decoder = StandardCharsets.UTF_8.newDecoder();
    var replayed = 0;
    var start = 0;
    while (start < bytes.length) {
      var newline = indexOf(bytes, (byte) '\n', start);
      var terminated = newline >= 0;
      var end = terminated ? newline : bytes.length;
      if (end == start) {
        start = end + 1;
        continue;
      }
      try {
        if (!terminated) {
          // Only the newline commits a record: an unterminated tail is torn even when its fields
          // happen to parse, and a record appended after it would be glued onto it.
          throw new IllegalArgumentException("unterminated final record");
        }
        var line = decoder.decode(java.nio.ByteBuffer.wrap(bytes, start, end - start)).toString();
        apply(line);
        replayed++;
      } catch (RuntimeException | java.nio.charset.CharacterCodingException torn) {
        // A crash can only tear the final record; anything earlier failing means real corruption.
        var last = !terminated || indexOfContent(bytes, end + 1) < 0;
        if (strictReplay || !last) {
          throw new IllegalStateException(
              "document log corrupt at record " + (replayed + 1) + " of " + log, torn);
        }
        // Skipped, never cut, at open (#317): a reader may open the log while a writer is mid-
        // record, and that record is unfinished, not torn. The cut is this store's first write's.
        this.tornBytesDropped = bytes.length - start;
        this.pendingCut = new long[] {start, bytes.length};
        this.pendingCutReason = torn.getMessage();
        return;
      }
      start = end + 1;
    }
  }

  private void apply(String line) {
    var cursor = new Cursor(line);
    var kind = cursor.next();
    var key = cursor.next();
    var expiry = cursor.next();
    var value = cursor.next();
    if (strictReplay
        && (!(PUT.equals(kind) || DELETE.equals(kind) || INCARNATION.equals(kind))
            || cursor.at != line.length())) {
      throw new IllegalArgumentException("Unknown operation or trailing record data");
    }
    if (INCARNATION.equals(kind)) {
      incarnation = parseIncarnation(value);
      return;
    }
    if (DELETE.equals(kind)) {
      entries.remove(key);
    } else {
      entries.put(key, new Entry(value, expiry.isEmpty() ? null : Instant.parse(expiry)));
    }
  }

  /** {@code [end of the last complete record, size]} found at open, while a cut is owed. */
  private long[] pendingCut;

  private String pendingCutReason;

  /**
   * Cuts the log back to the end of its last complete record and forces the cut to the device
   * before this store's first write, so the next record starts on a line of its own (#229). Never
   * at open (#317): only a writer may modify the log, and a reader that opened while another
   * process was mid-record leaves that record alone. If the log grew since open, another process is
   * writing it, and this one refuses to write. Called holding the write lock.
   */
  private void cutTornTailBeforeWriting() throws IOException {
    var cut = pendingCut;
    if (cut == null) {
      return;
    }
    long goodLength = cut[0];
    long dropped = cut[1] - cut[0];
    String why = pendingCutReason;
    try (var channel = java.nio.channels.FileChannel.open(log, StandardOpenOption.WRITE)) {
      if (channel.size() != cut[1]) {
        throw new IllegalStateException(
            "document log "
                + log
                + " grew since it was opened with an unfinished final record: another process is"
                + " writing it, so this one will not");
      }
      channel.truncate(goodLength);
      channel.force(true);
    }
    pendingCut = null;
    System.getLogger(FileDocumentStore.class.getName())
        .log(
            System.Logger.Level.WARNING,
            "document log {0}: dropped a torn final record of {1} bytes at offset {2} ({3});"
                + " the log now ends at its last complete record",
            log,
            dropped,
            goodLength,
            why);
  }

  private static int indexOf(byte[] bytes, byte value, int from) {
    for (var i = from; i < bytes.length; i++) {
      if (bytes[i] == value) {
        return i;
      }
    }
    return -1;
  }

  /** The first byte at or after {@code from} that is not a newline, or -1 when there is none. */
  private static int indexOfContent(byte[] bytes, int from) {
    for (var i = from; i < bytes.length; i++) {
      if (bytes[i] != '\n') {
        return i;
      }
    }
    return -1;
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
