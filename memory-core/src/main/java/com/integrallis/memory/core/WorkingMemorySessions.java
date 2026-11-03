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

/**
 * Sessions of working memory, and the promotion boundary into long-term memory.
 *
 * <p>Promotion routes every staged memory through {@link MemoryStore#admit admission} rather than
 * writing directly. The reference system promoted by blind store, so a staged duplicate landed
 * twice and a staged contradiction silently coexisted with the memory it contradicted; here a
 * promoted memory meets the same dedup and contradiction discipline as any other write, and the
 * result reports what actually happened to each one.
 *
 * <p>Sessions expire from inactivity in two layers: the document store's TTL where it supports one,
 * and an expiry check on read for stores that do not — an expired session reads as absent either
 * way.
 */
public final class WorkingMemorySessions {

  /** Distinguishes session keys from memory-record keys sharing a document store. */
  private static final String KEY_KIND = "wm";

  private static final char SEP = (char) 0x1F;

  private final DocumentStore documents;
  private final MemoryStore longTerm;
  private final WorkingMemoryListener listener;

  public WorkingMemorySessions(DocumentStore documents, MemoryStore longTerm) {
    this(documents, longTerm, WorkingMemoryListener.NONE);
  }

  /** With an observer on the working-memory boundary — the seam curation pipelines listen at. */
  public WorkingMemorySessions(
      DocumentStore documents, MemoryStore longTerm, WorkingMemoryListener listener) {
    this.documents = Objects.requireNonNull(documents, "documents");
    this.longTerm = Objects.requireNonNull(longTerm, "longTerm");
    this.listener = Objects.requireNonNull(listener, "listener");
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
    save(updated);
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
    save(memory.compacted(folded, summary).touched(now));
    return folded;
  }

  /** Releases the session store — durable stores flush and fsync here. */
  public void close() {
    documents.close();
  }

  public void save(WorkingMemory memory) {
    Objects.requireNonNull(memory, "memory");
    documents.put(keyOf(memory.scope()), WorkingMemoryCodec.encode(memory), memory.ttl());
  }

  /** The session at this scope, or empty if none exists or it has expired. */
  public Optional<WorkingMemory> get(MemoryScope scope, Instant now) {
    Objects.requireNonNull(now, "now");
    return documents
        .get(keyOf(scope))
        .map(WorkingMemoryCodec::decode)
        .filter(memory -> !memory.isExpiredAt(now));
  }

  public boolean exists(MemoryScope scope, Instant now) {
    return get(scope, now).isPresent();
  }

  public void delete(MemoryScope scope) {
    documents.delete(keyOf(scope));
  }

  /** The session ids present in {@code scope}'s segment. */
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
    Objects.requireNonNull(embedder, "embedder");
    var memory = get(scope, now).orElse(null);
    if (memory == null || memory.staged().isEmpty()) {
      return new PromotionResult(0, 0, 0, 0, java.util.Map.of());
    }

    var admitted = 0;
    var duplicates = 0;
    var contradictions = 0;
    var nearDuplicates = 0;
    var byType = new HashMap<String, Integer>();

    for (var staged : memory.staged()) {
      var promoted = categorize(staged);
      if (promoted.metadata().get(com.integrallis.memory.api.provenance.WriteAuthority.KEY)
          == null) {
        // Promotion is a surface (#22): a session's turns are the agent's conversation, so what is
        // promoted from them carries the agent's authority unless the extractor declared another.
        promoted =
            promoted.withMetadata(
                com.integrallis.memory.api.provenance.WriteAuthority.KEY,
                com.integrallis.memory.api.provenance.WriteAuthority.AGENT.name());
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
        case AdmissionDecision.ContradictsUntrusted ignored ->
            byType.merge(promoted.typeId(), 1, Integer::sum);
        case AdmissionDecision.NearDuplicate ignored -> {
          nearDuplicates++;
          byType.merge(promoted.typeId(), 1, Integer::sum);
        }
        // Written beside an incumbent the agent may not retire here (#22): counted like an
        // under-trusted contradiction, for the same reason.
        case AdmissionDecision.SupersessionDenied ignored ->
            byType.merge(promoted.typeId(), 1, Integer::sum);
        // Not written: the scope's policy does not let the agent admit; counted nowhere.
        case AdmissionDecision.Refused ignored -> {}
      }
    }

    if (clearStaged) {
      save(memory.withoutStaged().touched(now));
    }
    var result = new PromotionResult(admitted, duplicates, contradictions, nearDuplicates, byType);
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
    save(updated.touched(now));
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
