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
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.ServiceLoader;
import java.util.Set;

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
    /**
     * Stored under its own id, and semantically close to an existing record of the same type, which
     * {@code otherId} names (#64). Both records stay stored; consolidation decides later.
     */
    NEAR_DUPLICATE,
    /** Stored, and an earlier claim about the same subject and relation was bounded. */
    SUPERSEDED,
    /**
     * Stored, but the incumbent ({@code otherId}) was left standing: the candidate was less
     * trusted, or its authority may not supersede in this scope.
     */
    SUPERSESSION_REFUSED,
    /**
     * Stored as a possible update: same entity and similar enough, but no explicit update signal so
     * the incumbent stays current and the candidate is routed to review (#70).
     */
    POSSIBLE_UPDATE,
    /**
     * Retired by the lifecycle rather than by a competing claim — TTL expiry, relevance forgetting,
     * or an explicit retraction.
     *
     * <p>Without this the trail has a hole exactly where "why did this vanish?" is asked, and a
     * hole an auditor cannot see is worse than no trail.
     */
    RETIRED,
    /**
     * Erased on compliance grounds — the segment's memories were destroyed, not retired.
     *
     * <p>Distinct from {@link #RETIRED} on purpose, and the distinction is the whole point:
     * retirement says "no longer true" and leaves history answerable, erasure says "must not exist"
     * and deliberately defeats that. An erasure implemented as a retraction would leave the data
     * present and merely marked untrue, which is a compliance finding rather than a fix.
     *
     * <p>This entry carries <b>no subject and no predicate</b>. The fact of the erasure is what
     * stays auditable; its content is what was erased.
     */
    EXCISED,
    /**
     * Checked by someone, who is named on the record along with when and what it earned.
     *
     * <p>Not an admission decision — the memory was already stored — but it belongs in the same
     * trail, because "who last verified this" and "what happened to my fact" are asked by the same
     * person for the same reason. The event itself lives on the record so it survives with the
     * journal off; this entry is what puts it in the ordered log beside everything else.
     */
    VERIFIED,
    /**
     * Not stored: the scope's write policy does not let the writer's authority admit (#22). The
     * refusal is the entry; the content never reached the store.
     */
    REFUSED,
    /**
     * Not written: a conditional write named a content hash that was no longer current (#24). The
     * entry names the record and, as {@code otherId}, the current head the writer did not see.
     */
    CONFLICT,
    /**
     * An agent read memories another agent wrote, through a grant (#83); the entry names reader,
     * owner, how many were read and the grant's cap. A read, journalled because borrowing another
     * agent's context is exactly what an auditor of a multi-agent system asks about.
     */
    GRANT_USED,
    /**
     * An agent's read left out memories another agent wrote, because isolation is on and no grant
     * covered them (#83). The entry names reader, owner and how many were withheld.
     */
    ACCESS_DENIED,
    /**
     * An invalidation event (#26) matched no open claim; nothing was closed. Journalled so that
     * "the deploy fired but the memory still says it is broken" can be told apart from "it never
     * fired".
     */
    EVENT_NO_MATCH,
    /**
     * The scope's construction was recorded (#55): its first admission, or the first admission
     * after the construction in force changed — another extractor, prompt, vocabulary, embedding
     * recipe, index or build. The entry's {@code recordId} is {@code (construction)} and its detail
     * names the revision, the fingerprint and the fields that changed, so "which scopes were built
     * under which model, and since when" is answerable from the trail.
     */
    CONSTRUCTED,
    /**
     * A dreaming proposal was accepted (#29). The entry's {@code recordId} is {@code (proposal)},
     * its {@code otherId} the proposal's id, and its detail names who accepted it, the generation
     * it was computed from and what each change did. Each change also wrote its own line on its own
     * path (ADMITTED, SUPERSEDED, RETIRED, VERIFIED, ...); this one ties them together. A rejected
     * proposal writes nothing at all.
     */
    PROPOSAL_ACCEPTED,
    /**
     * A scoped forget's dry run was taken (#85). A read: the entry's {@code recordId} is {@code
     * (read)}, so it does not move the segment's state hash, and its detail names who previewed,
     * the preview id, the selector, how many matched and the state hash it was bound to.
     */
    FORGET_PREVIEWED,
    /**
     * A scoped forget was applied (#85). The entry's {@code recordId} is {@code (forget)}, its
     * {@code otherId} the preview id, its authority the one the apply carried, and its detail names
     * who asked, why, the selector, the state hash and how many memories were retired. Each retired
     * memory also wrote its own RETIRED line; this one ties them together.
     */
    FORGET_APPLIED,
    /**
     * A source of this derived record was retired and the record was left current (#267): it is
     * marked {@code staleSource} naming the source, and a {@code STALE_SOURCE} review item asks for
     * it to be re-derived or retired. The entry's {@code otherId} is the retired source.
     */
    STALE_SOURCE,
    /**
     * A task scope was settled (#292). The entry's {@code recordId} is {@code (task)}, its {@code
     * otherId} the task id, its authority the one the settlement carried, and its detail names the
     * outcome, how the staged notes were settled (promoted, merged into the parent task, or
     * discarded), the counts, and any evidence the success declared. Each promoted note also wrote
     * its own admission line, and each discarded one its own RETIRED line; this one ties them
     * together.
     */
    TASK_SETTLED
  }

  /**
   * One decision, in the terms an auditor asks about.
   *
   * @param sequence the line's position in its segment's journal, numbered over every line of the
   *     segment whoever may see it. A reader shown only some lines can therefore count, from the
   *     gaps between the sequences it sees, how many decision lines it was not shown; that count is
   *     all a gap discloses, with the time between the neighbouring lines' {@code at}, never which
   *     ids or what content (#653). A reader that can write can probe with its own lines. Read-side
   *     lines share the sequence of the last decision and leave no gap (#643)
   * @param at when the decision was taken
   * @param scope whose memory it is
   * @param recordId the candidate's id
   * @param outcome what happened
   * @param subject the claim's subject, when it is a claim
   * @param predicate the claim's relation, when it is a claim
   * @param otherId the record it duplicated or superseded, when there was one
   * @param detail a short human-readable reason
   * @param authority whose authority the write carried (#22); empty only for internal writes below
   *     the secured surface, written as {@code UNSPECIFIED}
   * @param agent the agent that produced the line (#307): the agent component of the scope the
   *     memory, staged memory or task was written under; empty when none was named. Under agent
   *     privacy a journal read shows an agent the lines it produced even when they name no stored
   *     memory, and no other agent's such lines
   * @param epoch the segment's erasure epoch when the line was recorded (#317)
   * @param namedIds every stored record id the detail names, the line's {@code otherId} included
   *     when the detail repeats it (#686): what a journal read checks before it shows the detail to
   *     a reader who may not read every record. Empty when the writer did not say, as on every line
   *     written before it existed; a present, empty list says the detail names no record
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
      String detail,
      Optional<com.integrallis.memory.api.provenance.WriteAuthority> authority,
      Optional<String> agent,
      long epoch,
      Optional<List<String>> namedIds) {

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
      Objects.requireNonNull(authority, "authority");
      Objects.requireNonNull(agent, "agent");
      if (epoch < 0) {
        throw new IllegalArgumentException("epoch must not be negative: " + epoch);
      }
      namedIds = Objects.requireNonNull(namedIds, "namedIds").map(List::copyOf);
    }

    /** An entry that does not say which records its detail names (#686): a line from before it. */
    public Entry(
        long sequence,
        Instant at,
        String scope,
        String recordId,
        Outcome outcome,
        Optional<String> subject,
        Optional<String> predicate,
        Optional<String> otherId,
        String detail,
        Optional<com.integrallis.memory.api.provenance.WriteAuthority> authority,
        Optional<String> agent,
        long epoch) {
      this(
          sequence,
          at,
          scope,
          recordId,
          outcome,
          subject,
          predicate,
          otherId,
          detail,
          authority,
          agent,
          epoch,
          Optional.empty());
    }

    /** This entry, saying its detail names exactly {@code ids} (#686). */
    public Entry naming(java.util.Collection<String> ids) {
      return naming(Optional.of(List.copyOf(ids)));
    }

    /**
     * This entry with known named ids, or unknown when its detail comes from an older record that
     * did not name them. Unknown is never treated as naming no records.
     */
    public Entry naming(Optional<List<String>> ids) {
      return new Entry(
          sequence, at, scope, recordId, outcome, subject, predicate, otherId, detail, authority,
          agent, epoch, ids);
    }

    /**
     * An entry with no erasure epoch yet (0): every writer builds these, and the store stamps the
     * segment's epoch on as it records them (#317, {@link AdmissionJournal#stamping}).
     */
    public Entry(
        long sequence,
        Instant at,
        String scope,
        String recordId,
        Outcome outcome,
        Optional<String> subject,
        Optional<String> predicate,
        Optional<String> otherId,
        String detail,
        Optional<com.integrallis.memory.api.provenance.WriteAuthority> authority,
        Optional<String> agent) {
      this(
          sequence, at, scope, recordId, outcome, subject, predicate, otherId, detail, authority,
          agent, 0L);
    }

    /** This entry stamped with its segment's erasure epoch at the time it is recorded (#317). */
    public Entry withEpoch(long value) {
      return new Entry(
          sequence, at, scope, recordId, outcome, subject, predicate, otherId, detail, authority,
          agent, value, namedIds);
    }

    /** An entry naming no agent: every path that writes for no agent component. */
    public Entry(
        long sequence,
        Instant at,
        String scope,
        String recordId,
        Outcome outcome,
        Optional<String> subject,
        Optional<String> predicate,
        Optional<String> otherId,
        String detail,
        Optional<com.integrallis.memory.api.provenance.WriteAuthority> authority) {
      this(
          sequence,
          at,
          scope,
          recordId,
          outcome,
          subject,
          predicate,
          otherId,
          detail,
          authority,
          Optional.empty());
    }

    /** An entry with no authority: the lifecycle and erasure paths, which act for no writer. */
    public Entry(
        long sequence,
        Instant at,
        String scope,
        String recordId,
        Outcome outcome,
        Optional<String> subject,
        Optional<String> predicate,
        Optional<String> otherId,
        String detail) {
      this(
          sequence,
          at,
          scope,
          recordId,
          outcome,
          subject,
          predicate,
          otherId,
          detail,
          Optional.empty(),
          Optional.empty());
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
      // The segment's erasure epoch when the line was written (#317); absent, and read as 0, on
      // lines written before epochs existed.
      if (epoch > 0) {
        out.append(",\"epoch\":").append(epoch);
      }
      out.append(",\"at\":\"").append(at).append('"');
      field(out, "scope", scope);
      field(out, "recordId", recordId);
      field(out, "outcome", outcome.name());
      field(out, "authority", authority.map(Enum::name).orElse("UNSPECIFIED"));
      subject.ifPresent(v -> field(out, "subject", v));
      predicate.ifPresent(v -> field(out, "predicate", v));
      otherId.ifPresent(v -> field(out, "otherId", v));
      field(out, "detail", detail);
      agent.ifPresent(v -> field(out, "agent", v));
      // Added after v1 shipped, so a v1 reader skips it (#686). One string, the ids joined by
      // U+001F
      // as the segment key joins its parts, so every reader's string parser reads it.
      namedIds.ifPresent(ids -> field(out, "namedIds", String.join(NAMED_SEPARATOR, ids)));
      return out.append('}').toString();
    }

    /** What joins {@link #namedIds} in a line. */
    private static final String NAMED_SEPARATOR = "\u001f";

    private static void field(StringBuilder out, String key, String value) {
      out.append(",\"").append(key).append("\":\"").append(escape(value)).append('"');
    }

    /**
     * Reads one line written by {@link #toJsonLine()} (#50). Strict: a line of any version other
     * than {@link #FORMAT_VERSION} is refused rather than half-read, because a reader that guesses
     * at a newer format reports a history that was never written.
     *
     * @throws IllegalArgumentException for another version or a malformed line
     */
    public static Entry parse(String line) {
      var fields = new java.util.HashMap<String, String>();
      var i = line.indexOf('{');
      if (i < 0) {
        throw new IllegalArgumentException("not a journal line: " + line);
      }
      i++;
      while (i < line.length()) {
        while (i < line.length() && (line.charAt(i) == ',' || line.charAt(i) == ' ')) {
          i++;
        }
        if (i >= line.length() || line.charAt(i) == '}') {
          break;
        }
        var keyEnd = line.indexOf('"', i + 1);
        var key = line.substring(i + 1, keyEnd);
        i = keyEnd + 2;
        if (line.charAt(i) == '"') {
          var value = new StringBuilder();
          i++;
          while (line.charAt(i) != '"') {
            var c = line.charAt(i);
            if (c == '\\') {
              var next = line.charAt(++i);
              switch (next) {
                case 'n' -> value.append('\n');
                case 'r' -> value.append('\r');
                case 't' -> value.append('\t');
                case 'u' -> {
                  value.append((char) Integer.parseInt(line.substring(i + 1, i + 5), 16));
                  i += 4;
                }
                default -> value.append(next);
              }
            } else {
              value.append(c);
            }
            i++;
          }
          fields.put(key, value.toString());
          i++;
        } else {
          var end = i;
          while (end < line.length() && line.charAt(end) != ',' && line.charAt(end) != '}') {
            end++;
          }
          fields.put(key, line.substring(i, end).trim());
          i = end;
        }
      }
      var version = fields.get("v");
      if (version == null || !version.equals(String.valueOf(FORMAT_VERSION))) {
        throw new IllegalArgumentException(
            "journal line format version "
                + version
                + " is not readable by a version "
                + FORMAT_VERSION
                + " reader");
      }
      var authority = fields.get("authority");
      return new Entry(
          Long.parseLong(fields.get("seq")),
          Instant.parse(fields.get("at")),
          fields.get("scope"),
          fields.get("recordId"),
          Outcome.valueOf(fields.get("outcome")),
          Optional.ofNullable(fields.get("subject")),
          Optional.ofNullable(fields.get("predicate")),
          Optional.ofNullable(fields.get("otherId")),
          fields.getOrDefault("detail", ""),
          authority == null || authority.equals("UNSPECIFIED")
              ? Optional.empty()
              : Optional.of(
                  com.integrallis.memory.api.provenance.WriteAuthority.valueOf(authority)),
          Optional.ofNullable(fields.get("agent")),
          fields.containsKey("epoch") ? Long.parseLong(fields.get("epoch")) : 0L,
          Optional.ofNullable(fields.get("namedIds"))
              .map(
                  ids ->
                      ids.isEmpty() ? List.<String>of() : List.of(ids.split(NAMED_SEPARATOR, -1))));
    }

    /** Package-private so {@link FileJournal} can build the same encoding when it matches lines. */
    static String escape(String value) {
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

  /**
   * Every entry this journal holds, in the order recorded, or empty when it cannot be read back
   * (#50). The in-memory and file journals can; a journal that only forwards cannot, and says so.
   */
  default Optional<List<Entry>> read() {
    return Optional.empty();
  }

  /**
   * How many bytes of a torn final line opening this journal cut off (#234): 0 when it ended at a
   * complete line, and 0 for a journal that holds nothing on disk. A crash mid-write leaves such a
   * line; a file journal truncates it before appending, so the next line cannot be glued onto it.
   */
  default long tornBytesDropped() {
    return 0;
  }

  /**
   * A record's decision history from journal entries alone (#50): every entry naming it, as its
   * record or as the {@code otherId} of a line about another record (a claim that superseded it,
   * one it left standing, a duplicate of it), and, following each supersession forward, every entry
   * naming what replaced it — the record's validity timeline without consulting the store. Ordered
   * by sequence.
   */
  static List<Entry> history(List<Entry> entries, String scope, String recordId) {
    var sorted = new ArrayList<>(entries.stream().filter(e -> e.scope().equals(scope)).toList());
    sorted.sort(java.util.Comparator.comparingLong(Entry::sequence));
    var ids = new java.util.HashSet<String>(List.of(recordId));
    var out = new ArrayList<Entry>();
    for (var entry : sorted) {
      var other = entry.otherId();
      if (ids.contains(entry.recordId())) {
        out.add(entry);
        if ((entry.outcome() == Outcome.RETIRED || entry.outcome() == Outcome.SUPERSEDED)
            && other.isPresent()) {
          ids.add(other.get());
        }
      } else if (other.isPresent() && ids.contains(other.get())) {
        // A line about another record that names this one (#64): a claim that superseded it, one
        // it left standing, a duplicate of it. A supersession is followed forward.
        out.add(entry);
        if (entry.outcome() == Outcome.SUPERSEDED) {
          ids.add(entry.recordId());
        }
      }
    }
    return out;
  }

  /**
   * Removes every entry naming a segment, because that segment was erased.
   *
   * <p><b>Why a journal needs this at all.</b> The trail records {@code subject} and {@code
   * predicate} — that is what makes it worth reading. Which means that after an erasure request the
   * journal is the one place the erased subject is still written down. An append-only audit log and
   * a right to erasure are in genuine tension, and the tension has to be resolved in the log's
   * design rather than discovered during an audit. Datomic reaches the same conclusion: excision is
   * rare, expensive, and it rewrites.
   *
   * <p>What survives is the {@link Outcome#EXCISED} entry written afterwards: <em>an erasure
   * happened, fulfilling this request, at this time, by this person</em>. That is the part an
   * auditor needs and the part no regulation asks to be destroyed.
   *
   * <p>The default is "cannot", not "did nothing", because those are different facts and a caller
   * that confuses them reports a completed erasure over a journal that still names the subject.
   *
   * @param segment the segment key whose entries must go
   * @return how many entries were removed, or empty if this journal cannot redact
   */
  default OptionalInt redact(String segment) {
    Objects.requireNonNull(segment, "segment");
    return OptionalInt.empty();
  }

  /**
   * Redacts the segment and records the {@code EXCISED} entry that closes it, as one step (#317):
   * no read and no purge sees the redaction without its {@code EXCISED} line. A journal whose purge
   * decides what to remove by where a segment's last {@code EXCISED} line stands must do both under
   * one lock; the default does them in turn, which is enough for a journal that removes entries in
   * {@link #redact} itself.
   *
   * @param excision builds the entry from the redaction's result
   * @return what {@link #redact} returned
   */
  default OptionalInt redactAndRecord(
      String segment, long epoch, java.util.function.Function<OptionalInt, Entry> excision) {
    Objects.requireNonNull(excision, "excision");
    var redacted = redactBelow(segment, epoch);
    record(excision.apply(redacted));
    return redacted;
  }

  /**
   * Removes (or hides until the next {@link #purgeRedactions()}) every entry of the segment written
   * under an erasure epoch below {@code epoch}, except {@code EXCISED} entries (#317), and nothing
   * else: an entry written at or above {@code epoch} belongs to the segment's life after that
   * erasure and stays. Entries written before epochs existed read as epoch 0.
   *
   * <p>Abstract rather than defaulted, like {@code DocumentStore.compact()}: a default of "remove
   * the whole segment" silently destroys the segment's later life whenever the restore guard runs,
   * and a default of "cannot" would hide that a journal never implemented it. A journal that holds
   * nothing returns 0; one that cannot redact returns empty.
   *
   * @return how many entries are removed or will be, or empty if this journal cannot redact
   */
  OptionalInt redactBelow(String segment, long epoch);

  /**
   * Whether selected records can be removed without guessing which records a line names. A present,
   * empty namedIds list is known provenance; absent provenance is not. Unsupported journals refuse
   * before a record erasure begins.
   */
  default boolean canRedactRecords(String segment, Set<String> ids) {
    return false;
  }

  /**
   * Hides selected records' lines and retains the selection to refuse late appends. The ledger
   * re-installs it before reads on restart. Empty means unsupported or failed, never success.
   */
  default OptionalInt redactRecords(String segment, Set<String> ids) {
    return OptionalInt.empty();
  }

  /** Whether a non-excision line names any of the selected records in this segment. */
  static boolean namesSelected(Entry entry, String segment, Set<String> ids) {
    return entry.scope().equals(segment)
        && entry.outcome() != Outcome.EXCISED
        && (ids.contains(entry.recordId())
            || entry.otherId().filter(ids::contains).isPresent()
            || entry.namedIds().stream().flatMap(List::stream).anyMatch(ids::contains));
  }

  /** Whether a line can be safely classified for a selective erasure. */
  static boolean selectionCovered(Entry entry, String segment, Set<String> ids) {
    return ids.isEmpty()
        || !entry.scope().equals(segment)
        || entry.outcome() == Outcome.EXCISED
        || entry.namedIds().isPresent()
        || namesSelected(entry, segment, ids);
  }

  /**
   * Whether this journal can remove entries at all (#317): what an erasure reports on its
   * certificate without scanning the journal. A journal that cannot ({@link #appendOnly}) makes
   * every erasure over it incomplete, truthfully.
   *
   * <p>Abstract rather than defaulted (#317): a default of true let any journal that never
   * implemented removal certify complete erasures it could not perform.
   */
  boolean canRedact();

  /** Whether {@code entry} belongs to {@code segment} and predates its erasure at {@code epoch}. */
  static boolean erasedBelow(Entry entry, String segment, long epoch) {
    return entry.scope().equals(segment)
        && entry.outcome() != Outcome.EXCISED
        && entry.epoch() < epoch;
  }

  /**
   * A journal that stamps every entry it records with the erasure epoch {@code epochOf} gives for
   * the entry's scope, unless the entry already carries one (#317), and whose reads leave out every
   * entry below its scope's current epoch, {@code EXCISED} entries excepted. The store installs its
   * journal through this, so every line says which erasure epoch it was written under, and an
   * erased segment's lines are hidden from every read the moment its epoch rises: one lookup per
   * line, no scan of the file in the erasure itself. Physical removal is the purge pass's ({@link
   * #redactBelow}, {@link #purgeRedactions()}).
   */
  static AdmissionJournal stamping(
      AdmissionJournal delegate, java.util.function.ToLongFunction<String> epochOf) {
    Objects.requireNonNull(epochOf, "epochOf");
    return stamping(delegate, entry -> epochOf.applyAsLong(entry.scope()), epochOf);
  }

  /**
   * As {@link #stamping(AdmissionJournal, java.util.function.ToLongFunction)}, with each entry
   * stamped with {@code stampOf}'s epoch for it rather than its scope's current one (#317): the
   * store stamps a line with the epoch of the record the line describes, so a line recorded after
   * the record's write lock was released cannot carry an epoch above the record's own.
   */
  static AdmissionJournal stamping(
      AdmissionJournal delegate,
      java.util.function.ToLongFunction<Entry> stampOf,
      java.util.function.ToLongFunction<String> epochOf) {
    Objects.requireNonNull(delegate, "delegate");
    Objects.requireNonNull(stampOf, "stampOf");
    Objects.requireNonNull(epochOf, "epochOf");
    return new AdmissionJournal() {
      private Entry stamped(Entry entry) {
        return entry.epoch() > 0 ? entry : entry.withEpoch(stampOf.applyAsLong(entry));
      }

      @Override
      public void record(Entry entry) {
        delegate.record(stamped(entry));
      }

      @Override
      public Optional<List<Entry>> read() {
        return delegate
            .read()
            .map(
                entries ->
                    entries.stream()
                        .filter(
                            entry ->
                                entry.outcome() == Outcome.EXCISED
                                    || entry.epoch() >= epochOf.applyAsLong(entry.scope()))
                        .toList());
      }

      @Override
      public long tornBytesDropped() {
        return delegate.tornBytesDropped();
      }

      @Override
      public OptionalInt redact(String segment) {
        return delegate.redact(segment);
      }

      @Override
      public OptionalInt redactBelow(String segment, long epoch) {
        return delegate.redactBelow(segment, epoch);
      }

      @Override
      public boolean canRedact() {
        return delegate.canRedact();
      }

      @Override
      public boolean canRedactRecords(String segment, Set<String> ids) {
        try {
          return delegate.canRedactRecords(segment, ids);
        } catch (RuntimeException failure) {
          return false;
        }
      }

      @Override
      public OptionalInt redactRecords(String segment, Set<String> ids) {
        try {
          return delegate.redactRecords(segment, ids);
        } catch (RuntimeException failure) {
          return OptionalInt.empty();
        }
      }

      @Override
      public OptionalInt redactAndRecord(
          String segment, long epoch, java.util.function.Function<OptionalInt, Entry> excision) {
        return delegate.redactAndRecord(segment, epoch, r -> stamped(excision.apply(r)));
      }

      @Override
      public OptionalInt purgeRedactions() {
        return delegate.purgeRedactions();
      }
    };
  }

  /**
   * Physically removes what {@link #redact} has hidden since the last call (#317), for a journal
   * whose redaction is deferred to the erasure purge pass so that many erasures cost one rewrite. A
   * journal whose {@link #redact} already removes entries has nothing left to remove and returns
   * zero, which is the default.
   *
   * @return how many entries were removed, or empty if the removal failed and they are still held
   */
  default OptionalInt purgeRedactions() {
    return OptionalInt.of(0);
  }

  /** Records nothing. The default, and the configuration every existing measurement used. */
  static AdmissionJournal none() {
    return new AdmissionJournal() {
      @Override
      public void record(Entry entry) {}

      @Override
      public OptionalInt redact(String segment) {
        Objects.requireNonNull(segment, "segment");
        // Holds nothing, so it has nothing to redact -- which is a completed redaction of zero
        // entries, not an inability. Reporting "cannot" here would make every erasure on a
        // journal-less store look partially unfulfilled.
        return OptionalInt.of(0);
      }

      @Override
      public OptionalInt redactBelow(String segment, long epoch) {
        Objects.requireNonNull(segment, "segment");
        return OptionalInt.of(0);
      }

      @Override
      public boolean canRedactRecords(String segment, Set<String> ids) {
        return true;
      }

      @Override
      public OptionalInt redactRecords(String segment, Set<String> ids) {
        return OptionalInt.of(0);
      }

      @Override
      public boolean canRedact() {
        return true;
      }
    };
  }

  /**
   * A journal that only forwards each entry to {@code sink}: it cannot read back and cannot redact,
   * and says so ({@link #redact} and {@link #redactBelow} return empty), so an erasure over it is
   * reported incomplete rather than claimed.
   */
  static AdmissionJournal appendOnly(java.util.function.Consumer<Entry> sink) {
    Objects.requireNonNull(sink, "sink");
    return new AdmissionJournal() {
      @Override
      public void record(Entry entry) {
        sink.accept(entry);
      }

      @Override
      public OptionalInt redactBelow(String segment, long epoch) {
        Objects.requireNonNull(segment, "segment");
        return OptionalInt.empty();
      }

      @Override
      public boolean canRedact() {
        return false;
      }
    };
  }

  /** Keeps entries in memory, newest last — for tests and for a bounded operator view. */
  static AdmissionJournal inMemory(List<Entry> sink) {
    Objects.requireNonNull(sink, "sink");
    return new AdmissionJournal() {
      private final java.util.Map<String, Set<String>> selections = new java.util.HashMap<>();

      @Override
      public void record(Entry entry) {
        synchronized (sink) {
          var ids = selections.getOrDefault(entry.scope(), Set.of());
          if (!selectionCovered(entry, entry.scope(), ids)
              || namesSelected(entry, entry.scope(), ids)) {
            return;
          }
          sink.add(entry);
        }
      }

      @Override
      public Optional<List<Entry>> read() {
        synchronized (sink) {
          return Optional.of(List.copyOf(sink));
        }
      }

      @Override
      public OptionalInt redact(String segment) {
        Objects.requireNonNull(segment, "segment");
        var before = sink.size();
        sink.removeIf(entry -> entry.scope().equals(segment));
        return OptionalInt.of(before - sink.size());
      }

      @Override
      public OptionalInt redactBelow(String segment, long epoch) {
        Objects.requireNonNull(segment, "segment");
        synchronized (sink) {
          var before = sink.size();
          sink.removeIf(entry -> erasedBelow(entry, segment, epoch));
          return OptionalInt.of(before - sink.size());
        }
      }

      @Override
      public boolean canRedactRecords(String segment, Set<String> ids) {
        synchronized (sink) {
          return sink.stream().allMatch(e -> selectionCovered(e, segment, ids));
        }
      }

      @Override
      public OptionalInt redactRecords(String segment, Set<String> ids) {
        synchronized (sink) {
          if (!canRedactRecords(segment, ids)) {
            return OptionalInt.empty();
          }
          var union = new java.util.HashSet<>(selections.getOrDefault(segment, Set.of()));
          union.addAll(ids);
          selections.put(segment, Set.copyOf(union));
          var before = sink.size();
          sink.removeIf(e -> namesSelected(e, segment, ids));
          return OptionalInt.of(before - sink.size());
        }
      }

      @Override
      public boolean canRedact() {
        return true;
      }
    };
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

    /**
     * Guards {@link #writer}, which {@link #redact} replaces — so the lock cannot be the writer.
     */
    private final Object lock = new Object();

    private Writer writer;

    private final long tornBytesDropped;

    FileJournal(Path file) {
      this.file = Objects.requireNonNull(file, "file");
      try {
        var parent = file.getParent();
        if (parent != null) {
          Files.createDirectories(parent);
        }
        // Opening deletes nothing (#317): a reader may open the journal while a writer rewrites
        // it. A stale rewrite copy a crash left is the writer's to remove (deleteStaleRewrite).
        // Measured, never cut, at open (#317): a reader may open the journal while a writer is
        // mid-line, and that line is not torn, only unfinished. The cut is the first write's.
        var torn = tornTail(file);
        this.tornBytesDropped = torn[1] - torn[0];
        this.pendingCut = this.tornBytesDropped > 0 ? torn : null;
        this.writer = open(file);
      } catch (IOException e) {
        throw new UncheckedIOException("cannot open admission journal: " + file, e);
      }
    }

    /**
     * Deletes the copy a rewrite that crashed before its rename left beside the journal (#317): it
     * is never read, and a later rewrite would not reach it. Only the process holding the journal
     * as its writer calls this, since a reader's open must not delete a running rewrite's copy.
     */
    public void deleteStaleRewrite() {
      synchronized (lock) {
        try {
          Files.deleteIfExists(file.resolveSibling(file.getFileName() + ".redacting"));
        } catch (IOException e) {
          throw new UncheckedIOException("cannot delete the stale rewrite of " + file, e);
        }
      }
    }

    /** {@code [end of the last complete line, size]} found at open, while a cut is owed. */
    private long[] pendingCut;

    /**
     * Cuts a torn final line found at open now, rather than at the first write (#317): for the
     * process that holds the journal as its writer. A reader never calls this.
     */
    public void cutTornTail() {
      synchronized (lock) {
        try {
          cutTornTailBeforeWriting();
        } catch (IOException e) {
          throw new UncheckedIOException("cannot cut the torn tail of " + file, e);
        }
      }
    }

    private volatile Runnable midLine;

    /**
     * Test seam (#317): runs {@code hook} after the first half of each line is written and flushed,
     * before the rest, as a writer mid-append leaves the file; null to stop.
     */
    public void midLineHook(Runnable hook) {
      this.midLine = hook;
    }

    /**
     * Where the last complete line ends and where the file ends: a final line without its newline
     * is unfinished, by a crash or by a writer still writing it. Reads nothing but the tail.
     */
    private static long[] tornTail(Path file) throws IOException {
      if (!Files.exists(file)) {
        return new long[] {0, 0};
      }
      try (var channel = java.nio.channels.FileChannel.open(file, StandardOpenOption.READ)) {
        var size = channel.size();
        var end = size;
        var one = java.nio.ByteBuffer.allocate(1);
        while (end > 0) {
          one.clear();
          channel.read(one, end - 1);
          if (one.get(0) == '\n') {
            break;
          }
          end--;
        }
        return new long[] {end, size};
      }
    }

    /**
     * Cuts the unterminated final line found at open, before this journal's first write (#234,
     * #317): only the newline commits a line, and a line appended after torn bytes would be glued
     * onto them. Done by the first write, never by opening, because only a writer may modify the
     * file: a reader that opened while another process was mid-line leaves that line alone. If the
     * file has grown since open, another process is writing it and this one refuses to write.
     * Called holding the lock.
     */
    private void cutTornTailBeforeWriting() throws IOException {
      var cut = pendingCut;
      if (cut == null) {
        return;
      }
      try (var channel =
          java.nio.channels.FileChannel.open(
              file, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
        if (channel.size() != cut[1]) {
          throw new IllegalStateException(
              "admission journal "
                  + file
                  + " grew since it was opened with an unfinished final line: another process is"
                  + " writing it, so this one will not");
        }
        channel.truncate(cut[0]);
        channel.force(true);
      }
      pendingCut = null;
      System.getLogger(AdmissionJournal.class.getName())
          .log(
              System.Logger.Level.WARNING,
              "admission journal {0}: dropped a torn final line of {1} bytes at offset {2}; the"
                  + " journal now ends at its last complete line",
              file,
              cut[1] - cut[0],
              cut[0]);
    }

    @Override
    public long tornBytesDropped() {
      return tornBytesDropped;
    }

    private static Writer open(Path file) throws IOException {
      return Files.newBufferedWriter(
          file,
          StandardCharsets.UTF_8,
          StandardOpenOption.CREATE,
          StandardOpenOption.WRITE,
          StandardOpenOption.APPEND);
    }

    @Override
    public void record(Entry entry) {
      try {
        synchronized (lock) {
          var ids = selections.getOrDefault(entry.scope(), Set.of());
          if (!selectionCovered(entry, entry.scope(), ids)
              || namesSelected(entry, entry.scope(), ids)) {
            return;
          }
          cutTornTailBeforeWriting();
          var line = entry.toJsonLine();
          var hook = midLine;
          if (hook != null) {
            // Test seam: half a line written and flushed, as a writer mid-append leaves the file.
            writer.write(line, 0, line.length() / 2);
            writer.flush();
            hook.run();
            writer.write(line, line.length() / 2, line.length() - line.length() / 2);
          } else {
            writer.write(line);
          }
          writer.write(System.lineSeparator());
          writer.flush();
        }
      } catch (IOException e) {
        throw new UncheckedIOException("cannot write admission journal: " + file, e);
      }
    }

    /** Every line in the file, parsed (#50); empty if the file cannot be read. */
    @Override
    public Optional<List<Entry>> read() {
      synchronized (lock) {
        try {
          var lines = committedLines();
          var out = new ArrayList<Entry>();
          for (var line : kept(lines, floors)) {
            out.add(Entry.parse(line));
          }
          return Optional.of(out);
        } catch (IOException e) {
          return Optional.empty();
        }
      }
    }

    /** Called under lock. Reading a selection must not cut another writer's unfinished line. */
    private List<String> committedLines() throws IOException {
      writer.flush();
      var bytes = Files.readAllBytes(file);
      var end = bytes.length;
      while (end > 0 && bytes[end - 1] != '\n') {
        end--;
      }
      // A line is committed by its newline. Another writer's line still being written is not
      // an entry yet; any committed line that does not parse is corruption, and throws.
      var committed = new String(bytes, 0, end, StandardCharsets.UTF_8);
      var lines = new ArrayList<String>();
      for (var line : committed.split("\\R")) {
        if (!line.isBlank()) {
          lines.add(line);
        }
      }
      return lines;
    }

    /**
     * The erasure epoch each redacted segment is erased up to (#317): an entry of the segment
     * written under a lower epoch, other than an {@code EXCISED} entry, is hidden from {@link
     * #read()} at once and removed from the file by {@link #purgeRedactions()}.
     */
    private final java.util.Map<String, Long> floors = new java.util.LinkedHashMap<>();

    // Immutable values allow the rewrite to inspect selections while appends continue. A selection
    // remains after purge: a computation that read an erased record may finish arbitrarily late.
    private final java.util.concurrent.ConcurrentHashMap<String, Set<String>> selections =
        new java.util.concurrent.ConcurrentHashMap<>();

    @Override
    public boolean canRedactRecords(String segment, Set<String> ids) {
      synchronized (lock) {
        return read()
            .map(entries -> entries.stream().allMatch(e -> selectionCovered(e, segment, ids)))
            .orElse(false);
      }
    }

    @Override
    public OptionalInt redactRecords(String segment, Set<String> ids) {
      synchronized (lock) {
        try {
          writer.flush();
          var entries = new ArrayList<Entry>();
          for (var line : committedLines()) {
            entries.add(Entry.parse(line));
          }
          if (!entries.stream()
              .allMatch(e -> erased(e, floors) || selectionCovered(e, segment, ids))) {
            return OptionalInt.empty();
          }
          var union = new java.util.HashSet<>(selections.getOrDefault(segment, Set.of()));
          union.addAll(ids);
          if (!union.isEmpty()) {
            selections.put(segment, Set.copyOf(union));
          }
          return OptionalInt.of(
              (int) entries.stream().filter(e -> namesSelected(e, segment, ids)).count());
        } catch (IOException | RuntimeException failure) {
          return OptionalInt.empty();
        }
      }
    }

    /** Whether {@code entry} is erased under {@code floors} or a record selection. */
    private boolean erased(Entry entry, java.util.Map<String, Long> floors) {
      var floor = floors.get(entry.scope());
      return (floor != null && entry.outcome() != Outcome.EXCISED && entry.epoch() < floor)
          || namesSelected(entry, entry.scope(), selections.getOrDefault(entry.scope(), Set.of()));
    }

    /**
     * The lines that survive {@code floors}. Decided per line from the epoch it was written under,
     * never from where an {@code EXCISED} line stands, so a journal restored from a backup, a crash
     * between an erasure's write-ahead entry and its deletions, or a segment erased again while a
     * purge runs all come out the same way.
     */
    private List<String> kept(List<String> lines, java.util.Map<String, Long> floors) {
      if (floors.isEmpty() && selections.isEmpty()) {
        return lines;
      }
      var out = new ArrayList<String>(lines.size());
      for (var line : lines) {
        if (!erased(Entry.parse(line), floors)) {
          out.add(line);
        }
      }
      return out;
    }

    /** Every entry of the segment, as {@link #redactBelow} with no upper bound. */
    @Override
    public OptionalInt redact(String segment) {
      return redactBelow(segment, Long.MAX_VALUE);
    }

    /**
     * Hides the segment's entries written under an epoch below {@code epoch} from {@link #read()}
     * at once and leaves their removal from the file to {@link #purgeRedactions()} (#317), so many
     * erasures cost one rewrite of the journal rather than one each. Nothing is recorded when there
     * is nothing to remove.
     *
     * @return how many entries the purge will remove
     */
    @Override
    public boolean canRedact() {
      return true;
    }

    @Override
    public OptionalInt redactBelow(String segment, long epoch) {
      Objects.requireNonNull(segment, "segment");
      synchronized (lock) {
        try {
          cutTornTailBeforeWriting();
          writer.flush();
          var removed = 0;
          for (var line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            if (!line.isBlank() && erasedBelow(Entry.parse(line), segment, epoch)) {
              removed++;
            }
          }
          if (removed > 0) {
            floors.merge(segment, epoch, Math::max);
          }
          return OptionalInt.of(removed);
        } catch (IOException | RuntimeException e) {
          // Reported, never thrown: the caller has to be able to say "the records are gone but the
          // journal still names them", and an exception here would abort an erasure that had
          // already destroyed the records.
          return OptionalInt.empty();
        }
      }
    }

    /** The redaction and its {@code EXCISED} line under the journal's lock, as one step. */
    @Override
    public OptionalInt redactAndRecord(
        String segment, long epoch, java.util.function.Function<OptionalInt, Entry> excision) {
      Objects.requireNonNull(excision, "excision");
      synchronized (lock) {
        var redacted = redactBelow(segment, epoch);
        record(excision.apply(redacted));
        return redacted;
      }
    }

    /**
     * Rewrites the file without the entries every redacted segment is erased past, then reopens for
     * append (#317).
     *
     * <p>Rewrite-and-swap rather than in-place editing: a partially rewritten audit log is worse
     * than either outcome, so the replacement is published only once it is complete. It is forced
     * to the device before the atomic rename and the directory after it, so a crash leaves the old
     * journal or the new one and never a torn one.
     *
     * <p>Copy-on-write, so admissions keep journalling meanwhile: the lock is held only to note
     * where the file ends and, at the end, to append the lines written since and swap the files. A
     * segment's redaction is cleared only if its floor did not move during the rewrite and no line
     * in the copied tail is below it; otherwise it stays, hidden, for the next purge.
     *
     * @return how many lines were removed, or empty when the rewrite failed and they are still in
     *     the file (they stay hidden from reads, and the next purge tries again)
     */
    @Override
    public OptionalInt purgeRedactions() {
      var temp = file.resolveSibling(file.getFileName() + ".redacting");
      java.util.Map<String, Long> snapshot;
      long mark;
      synchronized (lock) {
        if (floors.isEmpty() && selections.isEmpty()) {
          return OptionalInt.of(0);
        }
        try {
          cutTornTailBeforeWriting();
          writer.flush();
          mark = Files.size(file);
        } catch (IOException | IllegalStateException e) {
          return OptionalInt.empty();
        }
        snapshot = java.util.Map.copyOf(floors);
      }
      afterSnapshot.run();
      try {
        // Only this purge replaces the file, and the stores' purge pass runs one at a time, so the
        // first `mark` bytes are stable while the lock is released: appends only extend the file.
        var prefix = java.util.Arrays.copyOf(Files.readAllBytes(file), Math.toIntExact(mark));
        var lines = new ArrayList<String>();
        for (var line : new String(prefix, StandardCharsets.UTF_8).split("\\R")) {
          if (!line.isBlank()) {
            lines.add(line);
          }
        }
        var kept = kept(lines, snapshot);
        try (var channel =
                java.nio.channels.FileChannel.open(
                    temp,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE);
            var out =
                new java.io.BufferedWriter(
                    java.nio.channels.Channels.newWriter(channel, StandardCharsets.UTF_8))) {
          for (var line : kept) {
            out.write(line);
            out.write(System.lineSeparator());
          }
          out.flush();
        }
        var keptBytes = Files.size(temp);
        synchronized (lock) {
          writer.flush();
          // The lines journalled while the rewrite ran, byte for byte, then the whole file forced:
          // a rename published ahead of its data can leave a short file after a power loss.
          try (var source = java.nio.channels.FileChannel.open(file, StandardOpenOption.READ);
              var target =
                  java.nio.channels.FileChannel.open(
                      temp, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
            var size = source.size();
            var at = mark;
            while (at < size) {
              at += source.transferTo(at, size - at, target);
            }
            target.force(true);
          }
          var tail =
              new String(
                  java.util.Arrays.copyOfRange(
                      Files.readAllBytes(temp), Math.toIntExact(keptBytes), (int) Files.size(temp)),
                  StandardCharsets.UTF_8);
          var staleInTail = new java.util.HashSet<String>();
          for (var line : tail.split("\\R")) {
            if (!line.isBlank()) {
              var entry = Entry.parse(line);
              if (erased(entry, snapshot)) {
                staleInTail.add(entry.scope());
              }
            }
          }
          writer.close();
          try {
            replace(temp, file);
          } finally {
            writer = open(file);
          }
          forceDirectory(file);
          snapshot.forEach(
              (segment, floor) -> {
                if (!staleInTail.contains(segment)) {
                  floors.remove(segment, floor);
                }
              });
          rewrites++;
        }
        return OptionalInt.of(lines.size() - kept.size());
      } catch (IOException | RuntimeException e) {
        deleteQuietly(temp);
        return OptionalInt.empty();
      }
    }

    private long rewrites;

    /** Test seam; a no-op unless {@link #purgeHooks} set it. */
    private volatile Runnable afterSnapshot = () -> {};

    /**
     * Test seam (#317): {@code afterSnapshot} runs after {@link #purgeRedactions()} has noted where
     * the file ends, with the lock released, where a concurrent journal line lands. Not for
     * production use.
     */
    public void purgeHooks(Runnable afterSnapshot) {
      this.afterSnapshot = Objects.requireNonNull(afterSnapshot, "afterSnapshot");
    }

    /** How many times {@link #purgeRedactions()} has rewritten the file since it was opened. */
    public long rewrites() {
      synchronized (lock) {
        return rewrites;
      }
    }

    private static void replace(Path from, Path to) throws IOException {
      try {
        Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      } catch (AtomicMoveNotSupportedException e) {
        Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
      }
    }

    /**
     * Forces {@code file}'s directory to the device, so the rename into it survives power loss. A
     * platform that cannot open a directory for this (Windows) leaves it to its file system.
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
        // nothing useful to do; the caller is already reporting failure
      }
    }

    @Override
    public void close() {
      try {
        synchronized (lock) {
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
    return new AdmissionJournal() {
      @Override
      public void record(Entry entry) {
        all.forEach(journal -> journal.record(entry));
      }

      @Override
      public OptionalInt redact(String segment) {
        Objects.requireNonNull(segment, "segment");
        var total = 0;
        var complete = true;
        for (var journal : all) {
          // Every journal is asked even after one fails: redacting three of four is strictly
          // better than redacting none, and the caller is told it was partial either way.
          var redacted = journal.redact(segment);
          if (redacted.isEmpty()) {
            complete = false;
          } else {
            total += redacted.getAsInt();
          }
        }
        return complete ? OptionalInt.of(total) : OptionalInt.empty();
      }

      @Override
      public boolean canRedactRecords(String segment, Set<String> ids) {
        return all.stream().allMatch(j -> j.canRedactRecords(segment, ids));
      }

      @Override
      public OptionalInt redactRecords(String segment, Set<String> ids) {
        if (!canRedactRecords(segment, ids)) {
          return OptionalInt.empty();
        }
        var total = 0;
        var complete = true;
        for (var journal : all) {
          var result = journal.redactRecords(segment, ids);
          if (result.isPresent()) {
            total += result.getAsInt();
          } else {
            complete = false;
          }
        }
        return complete ? OptionalInt.of(total) : OptionalInt.empty();
      }

      @Override
      public boolean canRedact() {
        return all.stream().allMatch(AdmissionJournal::canRedact);
      }

      @Override
      public OptionalInt redactBelow(String segment, long epoch) {
        var total = 0;
        var complete = true;
        for (var journal : all) {
          var redacted = journal.redactBelow(segment, epoch);
          if (redacted.isEmpty()) {
            complete = false;
          } else {
            total += redacted.getAsInt();
          }
        }
        return complete ? OptionalInt.of(total) : OptionalInt.empty();
      }

      @Override
      public OptionalInt redactAndRecord(
          String segment, long epoch, java.util.function.Function<OptionalInt, Entry> excision) {
        var total = 0;
        var complete = true;
        for (var journal : all) {
          var redacted = journal.redactAndRecord(segment, epoch, excision);
          if (redacted.isEmpty()) {
            complete = false;
          } else {
            total += redacted.getAsInt();
          }
        }
        return complete ? OptionalInt.of(total) : OptionalInt.empty();
      }

      @Override
      public OptionalInt purgeRedactions() {
        var total = 0;
        var complete = true;
        for (var journal : all) {
          var purged = journal.purgeRedactions();
          if (purged.isEmpty()) {
            complete = false;
          } else {
            total += purged.getAsInt();
          }
        }
        return complete ? OptionalInt.of(total) : OptionalInt.empty();
      }
    };
  }

  /**
   * Guards a journal so a failing one cannot fail the admission it was describing.
   *
   * <p>The rule this encodes: losing an audit line is bad; losing the customer's memory because the
   * audit disk filled is worse. Every wiring path uses this.
   */
  static AdmissionJournal quiet(AdmissionJournal delegate) {
    Objects.requireNonNull(delegate, "delegate");
    return new AdmissionJournal() {
      @Override
      public void record(Entry entry) {
        try {
          delegate.record(entry);
        } catch (RuntimeException ignored) {
          // deliberately swallowed; see the note above
        }
      }

      @Override
      public Optional<List<Entry>> read() {
        try {
          return delegate.read();
        } catch (RuntimeException e) {
          return Optional.empty();
        }
      }

      @Override
      public long tornBytesDropped() {
        return delegate.tornBytesDropped();
      }

      /**
       * Reports a failed redaction rather than swallowing it — the opposite of {@link #record}.
       *
       * <p>The asymmetry is deliberate. A dropped audit line degrades a record of the past. A
       * dropped redaction leaves the erased subject written down while the caller is told the
       * erasure completed, which converts a recoverable IO failure into a false compliance
       * attestation. Quiet means "never fail the write", never "never fail to mention it".
       */
      @Override
      public OptionalInt redact(String segment) {
        Objects.requireNonNull(segment, "segment");
        try {
          return delegate.redact(segment);
        } catch (RuntimeException e) {
          return OptionalInt.empty();
        }
      }

      /** Reported rather than swallowed, for the reason {@link #redact} gives. */
      @Override
      public OptionalInt redactBelow(String segment, long epoch) {
        try {
          return delegate.redactBelow(segment, epoch);
        } catch (RuntimeException e) {
          return OptionalInt.empty();
        }
      }

      @Override
      public boolean canRedact() {
        return delegate.canRedact();
      }

      @Override
      public boolean canRedactRecords(String segment, Set<String> ids) {
        try {
          return delegate.canRedactRecords(segment, ids);
        } catch (RuntimeException failure) {
          return false;
        }
      }

      @Override
      public OptionalInt redactRecords(String segment, Set<String> ids) {
        try {
          return delegate.redactRecords(segment, ids);
        } catch (RuntimeException failure) {
          return OptionalInt.empty();
        }
      }

      @Override
      public OptionalInt redactAndRecord(
          String segment, long epoch, java.util.function.Function<OptionalInt, Entry> excision) {
        try {
          return delegate.redactAndRecord(segment, epoch, excision);
        } catch (RuntimeException e) {
          return OptionalInt.empty();
        }
      }

      /** Reported rather than swallowed, for the reason {@link #redact} gives. */
      @Override
      public OptionalInt purgeRedactions() {
        try {
          return delegate.purgeRedactions();
        } catch (RuntimeException e) {
          return OptionalInt.empty();
        }
      }
    };
  }
}
