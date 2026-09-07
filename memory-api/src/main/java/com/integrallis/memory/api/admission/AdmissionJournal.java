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
package com.integrallis.memory.api.admission;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.ServiceLoader;

/**
 * What the store decided about a memory, made durable.
 *
 * <p><b>The gap this closes.</b> Every admission already produces an {@link AdmissionDecision} —
 * admitted, exact duplicate, near duplicate, contradicts, contradicts-but-untrusted — and every one
 * of them is then discarded. So the most common question an enterprise asks about a memory that
 * forgets, <em>"what happened to my fact?"</em>, has no answer. OKF answers it with {@code git log}
 * because its memory is files in a repository; a database has to answer it deliberately.
 *
 * <p>This is not a debug log. It is the artefact an auditor reads, and it is the thing that makes
 * "review your agent's memory as a pull request" (see {@code docs/proposals/okf-interop.md}) a
 * capability rather than a slogan. It is also the substrate A2 needs: trust as a sequence of
 * verification events rather than a scalar.
 *
 * <p><b>Off by default</b>, like fact extraction, reranking and summarisation before it. Every row
 * in {@code EVIDENCE.md} was measured with no journal, and a stage that starts writing to disk
 * because it was merged is a stage that changes a measurement without being asked to.
 *
 * <p><b>Never fails a write.</b> An admission that succeeded and then failed to be journalled must
 * still be an admission — losing the audit line is bad, losing the customer's memory is worse. See
 * {@link #quiet}, which every wiring path is expected to use.
 */
public interface AdmissionJournal {

  /** What the store did with a candidate. */
  enum Outcome {
    /** Stored as new. */
    ADMITTED,
    /** Rejected: byte-identical content already present. */
    EXACT_DUPLICATE,
    /** Rejected: semantically close to an existing record. */
    NEAR_DUPLICATE,
    /** Stored, and an earlier claim about the same subject and relation was bounded. */
    SUPERSEDED,
    /** Stored, but the incumbent was left standing because the candidate was less trusted. */
    SUPERSESSION_REFUSED,
    /**
     * Retired by the lifecycle rather than by a competing claim — TTL expiry, relevance forgetting,
     * or an explicit retraction.
     *
     * <p>Without this the trail has a hole exactly where "why did this vanish?" is asked, and a
     * hole an auditor cannot see is worse than no trail.
     */
    RETIRED
  }

  /**
   * One decision, in the terms an auditor asks about.
   *
   * @param at when the decision was taken
   * @param scope whose memory it is
   * @param recordId the candidate's id
   * @param outcome what happened
   * @param subject the claim's subject, when it is a claim
   * @param predicate the claim's relation, when it is a claim
   * @param otherId the record it duplicated or superseded, when there was one
   * @param detail a short human-readable reason
   */
  record Entry(
      long sequence,
      Instant at,
      String scope,
      String recordId,
      Outcome outcome,
      Optional<String> subject,
      Optional<String> predicate,
      Optional<String> otherId,
      String detail) {

    /** The line format's version. Bumped when a field changes meaning, never when one is added. */
    public static final int FORMAT_VERSION = 1;

    public Entry {
      if (sequence < 0) {
        throw new IllegalArgumentException("sequence must not be negative: " + sequence);
      }
      Objects.requireNonNull(at, "at");
      Objects.requireNonNull(scope, "scope");
      Objects.requireNonNull(recordId, "recordId");
      Objects.requireNonNull(outcome, "outcome");
      Objects.requireNonNull(subject, "subject");
      Objects.requireNonNull(predicate, "predicate");
      Objects.requireNonNull(otherId, "otherId");
      Objects.requireNonNull(detail, "detail");
    }

    /**
     * One line of newline-delimited JSON.
     *
     * <p>Hand-written rather than reached for through a mapper: this module carries no
     * serialization dependency, and the shape is six flat strings. The format is chosen to be
     * greppable and diffable — an operator answers "what happened to this fact" with `grep`, and a
     * reviewer sees supersessions as added lines in a diff, which is the property that makes the
     * OKF-style review workflow possible against a database.
     */
    public String toJsonLine() {
      var out = new StringBuilder(192);
      // Version first, because anything downstream will parse this and a format that cannot say
      // which format it is forces every reader to guess. Sequence is per scope and monotonic, so
      // "replay from position N" is expressible and a gap is detectable rather than invisible.
      out.append("{\"v\":").append(FORMAT_VERSION);
      out.append(",\"seq\":").append(sequence);
      out.append(",\"at\":\"").append(at).append('"');
      field(out, "scope", scope);
      field(out, "recordId", recordId);
      field(out, "outcome", outcome.name());
      subject.ifPresent(v -> field(out, "subject", v));
      predicate.ifPresent(v -> field(out, "predicate", v));
      otherId.ifPresent(v -> field(out, "otherId", v));
      field(out, "detail", detail);
      return out.append('}').toString();
    }

    private static void field(StringBuilder out, String key, String value) {
      out.append(",\"").append(key).append("\":\"").append(escape(value)).append('"');
    }

    private static String escape(String value) {
      var out = new StringBuilder(value.length() + 8);
      for (var i = 0; i < value.length(); i++) {
        var c = value.charAt(i);
        switch (c) {
          case '"' -> out.append("\\\"");
          case '\\' -> out.append("\\\\");
          case '\n' -> out.append("\\n");
          case '\r' -> out.append("\\r");
          case '\t' -> out.append("\\t");
          default -> {
            if (c < 0x20) {
              out.append(String.format("\\u%04x", (int) c));
            } else {
              out.append(c);
            }
          }
        }
      }
      return out.toString();
    }
  }

  /** Records one decision. Must not throw; see {@link #quiet}. */
  void record(Entry entry);

  /** Records nothing. The default, and the configuration every existing measurement used. */
  static AdmissionJournal none() {
    return entry -> {};
  }

  /** Keeps entries in memory, newest last — for tests and for a bounded operator view. */
  static AdmissionJournal inMemory(List<Entry> sink) {
    Objects.requireNonNull(sink, "sink");
    return sink::add;
  }

  /**
   * Appends newline-delimited JSON to a file, flushing each line.
   *
   * <p>Flushed per entry rather than buffered: an audit trail that loses its tail on a crash is an
   * audit trail that is missing exactly the records around the incident someone is investigating.
   *
   * @throws UncheckedIOException if the file cannot be opened — a journal that silently failed to
   *     open would look exactly like a store that made no decisions
   */
  static FileJournal toFile(Path file) {
    return new FileJournal(file);
  }

  /**
   * A journal appending newline-delimited JSON to one file.
   *
   * <p>A named, closeable class rather than a lambda because it owns a stream for the life of the
   * process, and something that owns a stream should say so and be closable. Entries are flushed
   * individually, so a crash loses nothing already recorded — an audit trail that drops its tail is
   * missing exactly the records around the incident someone is investigating.
   */
  final class FileJournal implements AdmissionJournal, AutoCloseable {

    private final Path file;
    private final Writer writer;

    FileJournal(Path file) {
      this.file = Objects.requireNonNull(file, "file");
      try {
        var parent = file.getParent();
        if (parent != null) {
          Files.createDirectories(parent);
        }
        this.writer =
            Files.newBufferedWriter(
                file,
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.APPEND);
      } catch (IOException e) {
        throw new UncheckedIOException("cannot open admission journal: " + file, e);
      }
    }

    @Override
    public void record(Entry entry) {
      try {
        synchronized (writer) {
          writer.write(entry.toJsonLine());
          writer.write(System.lineSeparator());
          writer.flush();
        }
      } catch (IOException e) {
        throw new UncheckedIOException("cannot write admission journal: " + file, e);
      }
    }

    @Override
    public void close() {
      try {
        synchronized (writer) {
          writer.close();
        }
      } catch (IOException e) {
        throw new UncheckedIOException("cannot close admission journal: " + file, e);
      }
    }
  }

  /** Implementations on the classpath, all of them; {@link #none()} when there are none. */
  static AdmissionJournal discover() {
    var found = new ArrayList<AdmissionJournal>();
    ServiceLoader.load(AdmissionJournal.class).forEach(found::add);
    if (found.isEmpty()) {
      return none();
    }
    if (found.size() == 1) {
      return found.getFirst();
    }
    var all = List.copyOf(found);
    return entry -> all.forEach(journal -> journal.record(entry));
  }

  /**
   * Guards a journal so a failing one cannot fail the admission it was describing.
   *
   * <p>The rule this encodes: losing an audit line is bad; losing the customer's memory because the
   * audit disk filled is worse. Every wiring path uses this.
   */
  static AdmissionJournal quiet(AdmissionJournal delegate) {
    Objects.requireNonNull(delegate, "delegate");
    return entry -> {
      try {
        delegate.record(entry);
      } catch (RuntimeException ignored) {
        // deliberately swallowed; see the note above
      }
    };
  }
}
