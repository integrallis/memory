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
package com.integrallis.memory.core;

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.extraction.MemoryExtractor;
import com.integrallis.memory.api.extraction.WorkingMemoryListener;
import com.integrallis.memory.api.extraction.WorkingMemoryListener.Discard;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.model.PromotionResult;
import com.integrallis.memory.api.model.WorkingMemory;
import com.integrallis.memory.api.store.DocumentStore;
import com.integrallis.memory.core.codec.WorkingMemoryCodec;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Sessions of working memory, and the promotion boundary into long-term memory.
 *
 * <p>Promotion routes every staged memory through {@link MemoryStore#admit admission} rather than
 * writing directly. The reference system promoted by blind store, so a staged duplicate landed
 * twice and a staged contradiction silently coexisted with the memory it contradicted; here a
 * promoted memory meets the same dedup and contradiction discipline as any other write, and the
 * result reports what actually happened to each one.
 *
 * <p>Sessions expire from inactivity, and this class owns the expiry rather than the document
 * store's TTL (#294). A store TTL hides the entry the moment it lapses, so its staged memories —
 * candidates extracted but never promoted — vanished with no journal line, no event and no count,
 * and "never extracted" could not be told from "extracted, then expired". Sessions are therefore
 * written without a store TTL; an expired session is found on read, or by {@link #expireIdle} for
 * one nobody reads again, and is removed through one chokepoint that journals each staged memory
 * {@code RETIRED}, tells the listener and counts it. A clear and a save that replaces the staging
 * area pass through the same chokepoint, so no path drops a staged memory unobserved; promotion
 * empties it without, because admission journals each candidate itself.
 */
public final class WorkingMemorySessions {

  /** Distinguishes session keys from memory-record keys sharing a document store. */
  private static final String KEY_KIND = "wm";

  private static final char SEP = (char) 0x1F;

  /**
   * Present once a store's sessions have been re-saved without a store TTL. Outside the session key
   * space ({@code "wm" + SEP}), so no session listing or sweep sees it.
   */
  private static final String MIGRATION_MARKER = "wm-migration" + SEP + "no-store-ttl";

  private final DocumentStore documents;
  private final MemoryStore longTerm;
  private final WorkingMemoryListener listener;

  private final AtomicLong sessionsExpired = new AtomicLong();
  private final AtomicLong stagedExpired = new AtomicLong();
  private final AtomicLong stagedCleared = new AtomicLong();
  private final AtomicLong stagedOverwritten = new AtomicLong();
  private final int storeTtlSessionsResaved;
  private final AtomicLong stagedFailed = new AtomicLong();
  private final AtomicLong stagedAbandoned = new AtomicLong();
  private final AtomicLong stagedUnverified = new AtomicLong();
  private final AtomicLong stagedErased = new AtomicLong();

  /**
   * What working memory has dropped without promoting since this instance started (#294).
   *
   * @param sessionsExpired sessions removed for inactivity, staged memories or not
   * @param stagedExpired staged memories dropped with an expired session
   * @param stagedCleared staged memories dropped with a session deleted while live
   * @param stagedOverwritten staged memories dropped by a save that replaced the staging area
   * @param stagedFailed staged memories dropped by a task scope that failed (#292)
   * @param stagedAbandoned staged memories dropped by a task scope closed without an outcome
   * @param stagedUnverified staged memories dropped by a successful task scope the outcome gate
   *     refused to promote
   * @param stagedErased staged memories dropped by a segment erasure (#300)
   */
  public record Discards(
      long sessionsExpired,
      long stagedExpired,
      long stagedCleared,
      long stagedOverwritten,
      long stagedFailed,
      long stagedAbandoned,
      long stagedUnverified,
      long stagedErased) {}

  /**
   * What one {@link #expireIdle} pass removed.
   *
   * @param sessions expired sessions removed
   * @param staged staged memories they held, each journalled
   */
  public record Sweep(int sessions, int staged) {}

  public WorkingMemorySessions(DocumentStore documents, MemoryStore longTerm) {
    this(documents, longTerm, WorkingMemoryListener.NONE);
  }

  /** With an observer on the working-memory boundary — the seam curation pipelines listen at. */
  public WorkingMemorySessions(
      DocumentStore documents, MemoryStore longTerm, WorkingMemoryListener listener) {
    this.documents = Objects.requireNonNull(documents, "documents");
    this.longTerm = Objects.requireNonNull(longTerm, "longTerm");
    this.listener = Objects.requireNonNull(listener, "listener");
    this.storeTtlSessionsResaved = migrateStoreTtls();
  }

  /**
   * Appends one conversation turn to the session, creating the session if absent, and notifies the
   * boundary listener. The one write path for conversational turns — callers who assemble and
   * {@link #save} a session directly bypass observation on purpose (bulk import, replication).
   */
  public WorkingMemory append(MemoryScope session, MemoryMessage message, Instant now) {
    Objects.requireNonNull(session, "session");
    Objects.requireNonNull(message, "message");
    var current = get(session, now).orElseGet(() -> WorkingMemory.create(session, now));
    var updated = current.append(message).touched(now);
    write(updated);
    listener.messageAppended(session, message);
    return updated;
  }

  /**
   * Folds the oldest already-consumed turns into the session's summary when the transcript has
   * outgrown its budget, and answers with how many were folded.
   *
   * <p>Working memory has always carried a {@code maxTokens} budget; until now nothing enforced it,
   * so a long conversation grew until it broke the model's context — the field described a policy
   * that did not exist. Compaction is that policy.
   *
   * <p>Two rules make it safe. <b>Only consumed turns may be folded:</b> a message extraction has
   * not yet seen has not had its chance to become a long-term memory, and summarizing it away would
   * destroy it silently — the failure mode a reader never notices. <b>Recent turns stay raw:</b>
   * {@code keepRecent} messages are never folded however consumed they are, because the live
   * conversation needs its own words, not a paraphrase of them.
   *
   * <p>Summarization loses detail by construction — constraints, numbers, edge cases — which is
   * exactly why long-term memory is extracted from turns rather than summarized from them. This
   * compaction bounds a transcript; it is not a memory-formation mechanism.
   *
   * @return how many messages were folded; zero when the session is within budget or has nothing
   *     foldable
   */
  public int compact(MemoryScope scope, Summarizer summarizer, int keepRecent, Instant now) {
    Objects.requireNonNull(summarizer, "summarizer");
    if (keepRecent < 0) {
      throw new IllegalArgumentException("keepRecent must not be negative: " + keepRecent);
    }
    var memory = get(scope, now).orElse(null);
    if (memory == null || !memory.isOverBudget()) {
      return 0;
    }
    var messages = memory.messages();
    var foldable = Math.max(0, messages.size() - keepRecent);
    var folded = 0;
    while (folded < foldable && messages.get(folded).isPersisted()) {
      folded++;
    }
    if (folded == 0) {
      return 0;
    }
    var transcript = new StringBuilder();
    memory.summary().ifPresent(existing -> transcript.append(existing).append("\n\n"));
    for (var i = 0; i < folded; i++) {
      var message = messages.get(i);
      transcript.append(message.role()).append(": ").append(message.content()).append('\n');
    }
    var summary =
        summarizer.summarize(
            List.of(transcript.toString()),
            "Summarize this conversation so far in at most 200 words. Keep names, decisions,"
                + " numbers and stated constraints exactly; drop pleasantries.");
    if (summary == null || summary.isBlank()) {
      // A failed summarizer must not cost the transcript: leave the session as it is and let the
      // caller retry. Dropping turns here would trade a context problem for data loss.
      return 0;
    }
    write(memory.compacted(folded, summary).touched(now));
    return folded;
  }

  /** Releases the session store — durable stores flush and fsync here. */
  public void close() {
    documents.close();
  }

  /**
   * Stores the session, replacing whatever was stored at its scope. A staged memory the stored
   * session held and this one does not is reported as {@link Discard#OVERWRITTEN} (#294), and a
   * stored session that had already expired by this one's last activity as {@link Discard#EXPIRED}:
   * a whole-session replacement must not drop a candidate unobserved.
   *
   * <p>This is the explicit replace: the caller supplies the staging area too, as bulk import and
   * replication do. A framework saving its history window means "save the messages", and uses
   * {@link #replaceMessages}, which keeps the staging area; the adapters do. A read-modify-write
   * through this method (read the session, change one field, save it back) keeps the staging area
   * it read, so it reports {@link Discard#OVERWRITTEN} only for a candidate staged by a concurrent
   * writer between its read and its save.
   */
  public void save(WorkingMemory memory) {
    Objects.requireNonNull(memory, "memory");
    var key = keyOf(memory.scope());
    var previous = stored(key).orElse(null);
    if (previous != null) {
      var at = memory.lastAccessedAt();
      if (previous.isExpiredAt(at)) {
        expire(key, previous, at);
      } else {
        var kept = new java.util.HashSet<String>();
        memory.staged().forEach(record -> kept.add(record.id()));
        var dropped = previous.staged().stream().filter(r -> !kept.contains(r.id())).toList();
        discard(previous.scope(), Discard.OVERWRITTEN, dropped, "overwritten by a save", at);
      }
    }
    write(memory);
  }

  /**
   * Replaces the session's transcript with {@code messages} and keeps everything else: the staging
   * area, the summary, the data, the budget and the lifetime. This is what a framework's history
   * store means by "save the messages" — LangChain4j's {@code ChatMemoryStore.updateMessages} hands
   * back the whole window after every message — and it must not cost the staged memories: they
   * leave working memory only through promotion, a clear, or expiry. Replacing the whole session
   * instead dropped every staged candidate on each window slide.
   *
   * <p>A message equal in role and content to one the stored transcript holds is kept as stored,
   * with its original timestamp and its consumed-by-extraction mark, matched one for one in order;
   * so a turn still inside the window is not offered to extraction again, which would stage the
   * same candidate twice now that staged candidates survive the save. An expired stored session is
   * reported as {@link Discard#EXPIRED} and a fresh one started, as {@link #append} does.
   *
   * @return the session as stored
   */
  public WorkingMemory replaceMessages(
      MemoryScope scope, List<MemoryMessage> messages, Instant now) {
    Objects.requireNonNull(messages, "messages");
    var current = get(scope, now).orElseGet(() -> WorkingMemory.create(scope, now));
    var stored = new HashMap<String, java.util.ArrayDeque<MemoryMessage>>();
    for (var message : current.messages()) {
      stored.computeIfAbsent(identityOf(message), k -> new java.util.ArrayDeque<>()).add(message);
    }
    var next = new ArrayList<MemoryMessage>(messages.size());
    for (var message : messages) {
      var same = stored.get(identityOf(message));
      next.add(same == null || same.isEmpty() ? message : same.poll());
    }
    var updated = current.withMessages(next).touched(now);
    write(updated);
    return updated;
  }

  private static String identityOf(MemoryMessage message) {
    return message.role().name() + SEP + message.content();
  }

  /**
   * The session at this scope, or empty if none exists or it has expired. Finding it expired
   * removes it, reporting its staged memories as {@link Discard#EXPIRED}.
   */
  public Optional<WorkingMemory> get(MemoryScope scope, Instant now) {
    Objects.requireNonNull(now, "now");
    var key = keyOf(scope);
    var memory = stored(key);
    if (memory.isPresent() && memory.get().isExpiredAt(now)) {
      expire(key, memory.get(), now);
      return Optional.empty();
    }
    return memory;
  }

  public boolean exists(MemoryScope scope, Instant now) {
    return get(scope, now).isPresent();
  }

  /**
   * Discards the session. Its staged memories are reported as {@link Discard#CLEARED}, or as {@link
   * Discard#EXPIRED} when it had already expired at {@code now}.
   */
  public void delete(MemoryScope scope, Instant now) {
    delete(scope, Discard.CLEARED, "cleared", now);
  }

  /**
   * Discards the session for a reason the caller names (#292): a task scope that failed, was
   * abandoned, or was refused by the outcome gate. Its staged memories pass through the same
   * chokepoint as a clear, journalled {@code RETIRED} with {@code why} in the detail, counted under
   * {@code reason} and announced; an already-expired session is still reported as {@link
   * Discard#EXPIRED}, since that is what happened to it first.
   *
   * @param reason why the staged memories are dropped; not {@link Discard#EXPIRED}, which only
   *     expiry reports, nor {@link Discard#OVERWRITTEN}, which only a save reports
   * @param why the human-readable reason, carried into each journal line
   */
  public void delete(MemoryScope scope, Discard reason, String why, Instant now) {
    Objects.requireNonNull(reason, "reason");
    Objects.requireNonNull(why, "why");
    Objects.requireNonNull(now, "now");
    if (reason == Discard.EXPIRED || reason == Discard.OVERWRITTEN) {
      throw new IllegalArgumentException(reason + " is reported by expiry or a save, not a delete");
    }
    var key = keyOf(scope);
    var memory = stored(key).orElse(null);
    if (memory == null) {
      return;
    }
    if (memory.isExpiredAt(now)) {
      expire(key, memory, now);
    } else if (documents.delete(key)) {
      discard(memory.scope(), reason, memory.staged(), why, now);
    }
  }

  /**
   * Adds one candidate to a live session's staging area (#292), the way extraction stages what it
   * finds: nothing reaches long-term memory until a promotion admits it.
   *
   * @return the session as stored afterwards
   * @throws IllegalStateException when no live session is stored at {@code session}
   */
  public WorkingMemory stage(MemoryScope session, MemoryRecord record, Instant now) {
    Objects.requireNonNull(record, "record");
    var memory =
        get(session, now)
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "no live session " + session.sessionId().orElse("?") + " to stage into"));
    var updated = memory.stage(record).touched(now);
    write(updated);
    return updated;
  }

  /**
   * Moves every staged memory of {@code from} to the end of {@code to}'s staging area and removes
   * {@code from} (#292): how a child task's notes join its parent's. Nothing is dropped, so no
   * discard is reported; the memories are settled later with the parent.
   *
   * @return how many staged memories moved
   * @throws IllegalStateException when either session is not live
   */
  public int moveStaged(MemoryScope from, MemoryScope to, Instant now) {
    var source =
        get(from, now)
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "no live session " + from.sessionId().orElse("?") + " to move from"));
    var target =
        get(to, now)
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "no live session " + to.sessionId().orElse("?") + " to move into"));
    var updated = target;
    for (var record : source.staged()) {
      updated = updated.stage(record);
    }
    write(updated.touched(now));
    documents.delete(keyOf(from));
    return source.staged().size();
  }

  /**
   * Removes every session in {@code scope}'s segment that has expired at {@code now}: the path for
   * a session nobody reads again, such as an abandoned task's, whose staged memories would
   * otherwise sit unreported until something happened to look.
   */
  public Sweep expireIdle(MemoryScope scope, Instant now) {
    return sweep(segmentPrefix(scope), now);
  }

  /**
   * Removes every session in {@code scope}'s segment, live or expired, for a segment erasure
   * (#300): the turns, the staging area and any task state the session carries. Each session's
   * staged memories are counted and announced as {@link Discard#ERASED}; none is journalled, since
   * an erasure leaves only its own content-free line.
   */
  public Sweep erase(MemoryScope scope, Instant now) {
    Objects.requireNonNull(now, "now");
    var sessionCount = 0;
    var stagedCount = 0;
    for (var key : documents.keysWithPrefix(segmentPrefix(scope))) {
      var memory = stored(key).orElse(null);
      if (documents.delete(key)) {
        sessionCount++;
        if (memory != null) {
          stagedCount += memory.staged().size();
          discard(memory.scope(), Discard.ERASED, memory.staged(), "segment erased", now);
        }
      }
    }
    return new Sweep(sessionCount, stagedCount);
  }

  /** As {@link #expireIdle(MemoryScope, Instant)}, over every segment in the store. */
  public Sweep expireIdle(Instant now) {
    return sweep(KEY_KIND + SEP, now);
  }

  /**
   * How many live sessions this instance re-saved without a store TTL when it opened the store: an
   * earlier build's sessions, migrated once (see {@link #migrateStoreTtls}). Zero once a store has
   * been migrated.
   */
  public int storeTtlSessionsResaved() {
    return storeTtlSessionsResaved;
  }

  /**
   * Re-saves every live session without a store TTL, once per store (#294 follow-up). The build
   * before #294 wrote each session with {@code documents.put(key, value, memory.ttl())}, so a
   * session it left in a durable store would still be hidden by the store at that TTL, unreported.
   *
   * <p>The {@link DocumentStore} interface cannot say whether an entry carries a TTL; it can list
   * the live keys and read their values, and {@code put(key, value)} replaces an entry with one
   * that never expires. Re-saving the stored value unchanged is correct for every live session, TTL
   * or not, so nothing is guessed; a marker entry makes it run once, so later opens append nothing.
   * A session whose store TTL had already lapsed is hidden by the store and cannot be seen here.
   */
  private int migrateStoreTtls() {
    if (documents.contains(MIGRATION_MARKER)) {
      return 0;
    }
    var resaved = 0;
    for (var key : documents.keysWithPrefix(KEY_KIND + SEP)) {
      var value = documents.get(key);
      if (value.isPresent()) {
        documents.put(key, value.get());
        resaved++;
      }
    }
    documents.put(MIGRATION_MARKER, "resaved " + resaved + " live sessions without a store TTL");
    if (resaved > 0) {
      System.getLogger(WorkingMemorySessions.class.getName())
          .log(
              System.Logger.Level.INFO,
              "re-saved {0} working-memory sessions an earlier build wrote with a store TTL, so"
                  + " their expiry is observed (#294)",
              resaved);
    }
    return resaved;
  }

  /** What has been dropped without promotion since this instance started. */
  public Discards discards() {
    return new Discards(
        sessionsExpired.get(),
        stagedExpired.get(),
        stagedCleared.get(),
        stagedOverwritten.get(),
        stagedFailed.get(),
        stagedAbandoned.get(),
        stagedUnverified.get(),
        stagedErased.get());
  }

  private Sweep sweep(String prefix, Instant now) {
    Objects.requireNonNull(now, "now");
    var sessionCount = 0;
    var stagedCount = 0;
    for (var key : documents.keysWithPrefix(prefix)) {
      var memory = stored(key).orElse(null);
      if (memory != null && memory.isExpiredAt(now) && expire(key, memory, now)) {
        sessionCount++;
        stagedCount += memory.staged().size();
      }
    }
    return new Sweep(sessionCount, stagedCount);
  }

  /**
   * The one way an expired session leaves: removed, counted, its staged memories reported. Only the
   * caller whose delete removed the entry reports it, so two readers finding the same expired
   * session report it once.
   *
   * @return whether this call removed it
   */
  private boolean expire(String key, WorkingMemory memory, Instant now) {
    if (!documents.delete(key)) {
      return false;
    }
    sessionsExpired.incrementAndGet();
    discard(
        memory.scope(),
        Discard.EXPIRED,
        memory.staged(),
        "expired after " + memory.ttl() + " idle",
        now);
    return true;
  }

  /** Journals, counts and announces staged memories dropped unpromoted; nothing when none were. */
  private void discard(
      MemoryScope session, Discard reason, List<MemoryRecord> dropped, String why, Instant now) {
    if (dropped.isEmpty()) {
      return;
    }
    var detail =
        "staged in session "
            + session.sessionId().orElseThrow()
            + ", dropped unpromoted: "
            + why
            + " ("
            + dropped.size()
            + " staged)";
    // An erasure journals nothing per memory: its EXCISED line is the only one it leaves (#300).
    if (reason != Discard.ERASED) {
      for (var record : dropped) {
        longTerm.journalStagedDiscarded(record, detail, now);
      }
    }
    var counter =
        switch (reason) {
          case EXPIRED -> stagedExpired;
          case CLEARED -> stagedCleared;
          case OVERWRITTEN -> stagedOverwritten;
          case FAILED -> stagedFailed;
          case ABANDONED -> stagedAbandoned;
          case UNVERIFIED -> stagedUnverified;
          case ERASED -> stagedErased;
        };
    counter.addAndGet(dropped.size());
    listener.stagedDiscarded(session, reason, List.copyOf(dropped));
  }

  /** The stored session, expired or not. */
  private Optional<WorkingMemory> stored(String key) {
    return documents.get(key).map(WorkingMemoryCodec::decode);
  }

  /**
   * Writes the session with no store TTL: expiry is this class's, so that it is observed (#294).
   * The internal paths use this directly; each either keeps the staging area or accounts for it.
   */
  private void write(WorkingMemory memory) {
    documents.put(keyOf(memory.scope()), WorkingMemoryCodec.encode(memory));
  }

  /**
   * The session ids stored in {@code scope}'s segment, including any that have expired and not yet
   * been read or swept; {@link #get} answers whether one is live.
   */
  public List<String> listSessions(MemoryScope scope) {
    var prefix = segmentPrefix(scope);
    var ids = new ArrayList<String>();
    for (var key : documents.keysWithPrefix(prefix)) {
      ids.add(key.substring(prefix.length()));
    }
    return List.copyOf(ids);
  }

  /**
   * Promotes every staged memory into long-term storage through admission.
   *
   * <p>Categorization follows the reference system's rules: an explicit episodic or semantic type
   * is kept; a memory carrying an {@code eventDate} is episodic; a {@code memoryCategory} metadata
   * hint is honoured when it names a known type; everything else defaults to semantic. Only the
   * staging area is consumed — the transcript is untouched, and survives for extraction.
   *
   * @param clearStaged whether the staging area is emptied after promotion
   */
  public PromotionResult promote(
      MemoryScope scope,
      Embedder embedder,
      AdmissionSettings settings,
      MemoryGovernor governor,
      Instant now,
      boolean clearStaged) {
    return promote(
        scope,
        embedder,
        settings,
        governor,
        now,
        clearStaged,
        com.integrallis.memory.api.provenance.WriteAuthority.AGENT);
  }

  /**
   * As {@link #promote(MemoryScope, Embedder, AdmissionSettings, MemoryGovernor, Instant,
   * boolean)}, stamping {@code unstated} on each staged memory that declares no authority of its
   * own (#292): a task scope's success commit carries the authority of whoever reported the
   * outcome, such as a verifier, where a plain promotion carries the agent's.
   */
  public PromotionResult promote(
      MemoryScope scope,
      Embedder embedder,
      AdmissionSettings settings,
      MemoryGovernor governor,
      Instant now,
      boolean clearStaged,
      com.integrallis.memory.api.provenance.WriteAuthority unstated) {
    Objects.requireNonNull(embedder, "embedder");
    Objects.requireNonNull(unstated, "unstated");
    var memory = get(scope, now).orElse(null);
    if (memory == null || memory.staged().isEmpty()) {
      return new PromotionResult(0, 0, 0, 0, java.util.Map.of());
    }

    var admitted = 0;
    var duplicates = 0;
    var contradictions = 0;
    var nearDuplicates = 0;
    var refused = 0;
    var leftStanding = 0;
    var byType = new HashMap<String, Integer>();

    for (var staged : memory.staged()) {
      var promoted = categorize(staged);
      if (promoted.metadata().get(com.integrallis.memory.api.provenance.WriteAuthority.KEY)
          == null) {
        // Promotion is a surface (#22): a session's turns are the agent's conversation, so what is
        // promoted from them carries the agent's authority unless the extractor declared another,
        // or the caller (a task's success commit, #292) names another.
        promoted =
            promoted.withMetadata(
                com.integrallis.memory.api.provenance.WriteAuthority.KEY, unstated.name());
      }
      var decision =
          longTerm.admit(promoted, embedder.embed(promoted.content()), settings, governor, now);
      switch (decision) {
        case AdmissionDecision.Admitted ignored -> {
          admitted++;
          byType.merge(promoted.typeId(), 1, Integer::sum);
        }
        case AdmissionDecision.ExactDuplicate ignored -> duplicates++;
        case AdmissionDecision.Contradicts ignored -> {
          contradictions++;
          byType.merge(promoted.typeId(), 1, Integer::sum);
        }
        // Written, so it counts toward the type's total; it contradicted something it was not
        // trusted enough to retire, so it is not counted as a resolved contradiction. Folding the
        // two together would report a promotion that changed a belief when it did not.
        case AdmissionDecision.ContradictsUntrusted ignored -> {
          leftStanding++;
          byType.merge(promoted.typeId(), 1, Integer::sum);
        }
        case AdmissionDecision.NearDuplicate ignored -> {
          nearDuplicates++;
          byType.merge(promoted.typeId(), 1, Integer::sum);
        }
        // Written beside an incumbent the agent may not retire here (#22): counted like an
        // under-trusted contradiction, for the same reason.
        case AdmissionDecision.SupersessionDenied ignored -> {
          leftStanding++;
          byType.merge(promoted.typeId(), 1, Integer::sum);
        }
        // Not written: the scope's policy does not let this authority admit.
        case AdmissionDecision.Refused ignored -> refused++;
      }
    }

    if (clearStaged) {
      // Not save(): every staged memory went through admission, which journalled it.
      write(memory.withoutStaged().touched(now));
    }
    // A left-standing memory is a review item exactly when the store's queue is on (#84): admit
    // queues it under the write lock, so the count is what the queue now holds from this call.
    var queued = longTerm.reviewQueueEnabled() ? leftStanding : 0;
    var result =
        new PromotionResult(
            admitted,
            duplicates,
            contradictions,
            nearDuplicates,
            refused,
            leftStanding,
            queued,
            byType);
    listener.sessionPromoted(scope, result);
    return result;
  }

  /**
   * Runs an extractor over the session's unconsumed messages and stages what it finds.
   *
   * <p>The pipeline owns everything but the finding itself: only unconsumed messages are offered;
   * they are marked consumed whether or not anything was found, because deciding a greeting holds
   * nothing was itself the work; candidates land in the staging area, not long-term storage, since
   * promotion is a separate deliberate act; and ids are deterministic over (segment, type, text),
   * so the same grounded fact extracted twice is the same memory and admission later treats the
   * copy as the duplicate it is.
   *
   * @return the records staged by this call, in extraction order
   */
  public List<MemoryRecord> extractAndStage(
      MemoryScope scope, MemoryExtractor extractor, Instant now) {
    Objects.requireNonNull(extractor, "extractor");
    var memory = get(scope, now).orElse(null);
    if (memory == null) {
      return List.of();
    }
    var unconsumed = memory.unpersistedMessages();
    if (unconsumed.isEmpty()) {
      return List.of();
    }

    var staged = new ArrayList<MemoryRecord>();
    for (var extracted : extractor.extract(unconsumed, now)) {
      var metadata = new HashMap<String, String>();
      if (!extracted.topics().isEmpty()) {
        metadata.put("topics", String.join(",", extracted.topics()));
      }
      if (!extracted.entities().isEmpty()) {
        metadata.put("entities", String.join(",", extracted.entities()));
      }
      extracted.eventDate().ifPresent(date -> metadata.put("eventDate", date.toString()));
      staged.add(
          MemoryRecord.create(
              deterministicId(scope, extracted.typeId(), extracted.text()),
              scope,
              extracted.typeId(),
              extracted.text(),
              metadata,
              now));
    }

    var updated = memory.withMessagesPersisted(now);
    for (var record : staged) {
      updated = updated.stage(record);
    }
    write(updated.touched(now));
    return List.copyOf(staged);
  }

  /** The same grounded text under the same type in the same segment is the same memory. */
  private static String deterministicId(MemoryScope scope, String typeId, String text) {
    try {
      var digest =
          java.security.MessageDigest.getInstance("SHA-256")
              .digest(
                  (scope.segmentKey() + SEP + typeId + SEP + text)
                      .getBytes(java.nio.charset.StandardCharsets.UTF_8));
      return "x-" + java.util.HexFormat.of().formatHex(digest, 0, 12);
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }

  /** Where a staged memory belongs in long-term storage. */
  private static MemoryRecord categorize(MemoryRecord staged) {
    var typeId = staged.typeId();
    if (MemoryType.EPISODIC.id().equals(typeId) || MemoryType.SEMANTIC.id().equals(typeId)) {
      return staged;
    }
    if (staged.metadata().containsKey("eventDate")) {
      return staged.withTypeId(MemoryType.EPISODIC.id());
    }
    // The hint accepts only the promotion targets, as the reference system's SUPPORTED_TYPES
    // does (the base promotion service, PORTING.md) — a hint naming some other type would smuggle a
    // record past categorization into a type promotion does not serve.
    var hint = staged.metadata().get("memoryCategory");
    if (MemoryType.EPISODIC.id().equals(hint) || MemoryType.SEMANTIC.id().equals(hint)) {
      return staged.withTypeId(hint);
    }
    return staged.withTypeId(MemoryType.SEMANTIC.id());
  }

  private static String keyOf(MemoryScope scope) {
    if (scope.sessionId().isEmpty()) {
      throw new IllegalArgumentException("working memory requires a session id on its scope");
    }
    return segmentPrefix(scope) + scope.sessionId().orElseThrow();
  }

  private static String segmentPrefix(MemoryScope scope) {
    return KEY_KIND + SEP + scope.segmentKey() + SEP;
  }
}
