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

import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.core.graph.ClaimGraph;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/**
 * Post-hoc curation: the pass that keeps a long-lived store from decaying into noise.
 *
 * <p>Admission decides what enters; this decides what a segment should still be surfacing after
 * months of entering. Two operations, both expressed as claims rather than deletions:
 *
 * <ul>
 *   <li><b>Deduplication</b> retires restatements of a memory that already exists, under a
 *       SUPERSEDED claim naming the survivor. Near-duplicates are admitted deliberately (admission
 *       reports them and stores them, because consolidation is a decision made later with more
 *       evidence) — this is that later decision.
 *   <li><b>Consolidation of old episodes</b> derives one summary from episodic memories older than
 *       a cutoff and retires the originals under claims naming it. The summary carries a {@code
 *       derivedFrom} trail, so every sentence in it can be checked against what it condensed, and
 *       the originals stay time-travelable.
 * </ul>
 *
 * <p><b>Nothing is deleted.</b> The reference system removed duplicate rows; here a retired memory
 * remains answerable as of when it was believed, which is what makes an over-aggressive compaction
 * reversible and an audit possible. Only erasure removes bytes.
 *
 * <p><b>The survivor of a duplicate group is the one {@link MemoryStore#duplicateSurvivor}
 * elects</b>, as for the dreamed duplicate merge: the highest trust, then the earliest, then the
 * smallest id. A later near-duplicate that genuinely contradicts would have been caught at
 * admission; what reaches compaction is restatement. Among copies of equal trust the earliest is
 * the one whose provenance sits closest to the source, and keeping the newest would hand an
 * attacker the winning move — write last, write often — which is precisely how the memory-poisoning
 * literature describes taking over a store. Trust comes first because only a credentialed source or
 * verifier can raise it (#515), so a writer cannot win by it. A pin does not elect, since any
 * writer may set one (#526 review); a pinned copy is only never retired. Copies are compared within
 * one scope and access policy, as the dreamed merge compares them, and a retired copy names its
 * survivor under {@link MemoryStore#SUPERSEDED_BY_KEY}.
 *
 * <p><b>Compaction is a writer like any other (#268).</b> Both operations act under {@code
 * CONSOLIDATION} authority and pass the scope's write policy first ({@link
 * MemoryStore#compactionRefusal}, the check supersession and a scoped forget make); a refused pass
 * retires nothing, calls no summariser and journals one REFUSED line. Each retirement then passes
 * admission's trust gate and the pin ({@link MemoryStore#retireByCompaction}): a record whose trust
 * is above its survivor's, or the summary's ceiling, is kept, and so is a pinned one. Every record
 * kept is a REFUSED journal line and a count in {@link CompactionStats}.
 */
public final class Compaction {

  /**
   * Metadata key on a consolidated summary listing the memories it was derived from.
   *
   * <p>An alias for {@link com.integrallis.memory.api.model.Derivation#DERIVED_FROM_KEY}, which is
   * the one definition. Kept as a name because callers and tests reference it here, but it no
   * longer carries its own literal — this key and Consolidation's were separately declared copies
   * of the same string, which is how one of them eventually changes and the other does not.
   */
  public static final String DERIVED_FROM_KEY =
      com.integrallis.memory.api.model.Derivation.DERIVED_FROM_KEY;

  /**
   * Metadata key present on every summary {@link #consolidateOlderThan} writes from #508 on, and on
   * nothing else; its value is the type of the memories the summary folded. The id no longer says
   * what a record is (summaries are {@code mem-<UUID>}), and {@code authority=CONSOLIDATION} is
   * shared with claim trunks ({@code ClaimTrunk.toRecord}), so this is how a compaction summary is
   * recognised. Nothing else carries it because only the engine may state it: it is one of {@link
   * com.integrallis.memory.api.provenance.EngineProvenance#RESERVED_KEYS}, so every caller write
   * path refuses it and a caller's update of a summary does not inherit it. Summaries written
   * before #508 ({@code consolidated-*}) and by #513 before it do not carry it.
   */
  public static final String SUMMARY_KEY =
      com.integrallis.memory.api.provenance.EngineProvenance.COMPACTION_SUMMARY;

  /**
   * What a compaction pass did.
   *
   * @param examined memories considered
   * @param deduplicated restatements retired in favour of the survivor {@link
   *     MemoryStore#duplicateSurvivor} elects, which may be a later copy of higher trust
   * @param consolidated old memories folded into summaries
   * @param summariesWritten summaries derived
   * @param refusedByPolicy the scope's write policy does not let {@code CONSOLIDATION} retire (or,
   *     for consolidation, admit) here (#268). For a pass folding per owner (#574) it is true when
   *     any owner's scope refused, while other owners may still have folded: the other counts say
   *     what was done
   * @param keptPinned records the pass would have retired and kept because they are pinned
   * @param keptByTrust records the pass would have retired and kept because their trust is above
   *     the survivor's or the summary's
   * @param droppedByErasure the summary was computed and then refused because the segment was
   *     erased while it ran (#317), so nothing was folded; not to be read as a blank summary
   */
  public record CompactionStats(
      int examined,
      int deduplicated,
      int consolidated,
      int summariesWritten,
      boolean refusedByPolicy,
      int keptPinned,
      int keptByTrust,
      boolean droppedByErasure) {

    /** A pass an erasure did not interrupt. */
    public CompactionStats(
        int examined,
        int deduplicated,
        int consolidated,
        int summariesWritten,
        boolean refusedByPolicy,
        int keptPinned,
        int keptByTrust) {
      this(
          examined,
          deduplicated,
          consolidated,
          summariesWritten,
          refusedByPolicy,
          keptPinned,
          keptByTrust,
          false);
    }

    /** A pass that was not refused and kept nothing back: the shape every pass had before #268. */
    public CompactionStats(int examined, int deduplicated, int consolidated, int summariesWritten) {
      this(examined, deduplicated, consolidated, summariesWritten, false, 0, 0);
    }

    static CompactionStats none(int examined) {
      return new CompactionStats(examined, 0, 0, 0);
    }

    static CompactionStats refused(int examined) {
      return new CompactionStats(examined, 0, 0, 0, true, 0, 0);
    }

    /** Whether this pass changed anything — the signal a scheduler needs. */
    public boolean changedAnything() {
      return deduplicated > 0 || consolidated > 0;
    }
  }

  private final String writerId;

  /**
   * The gates every compaction pass goes through (#268), as {@code /config} reports them: one
   * string, so a harness can assert it whole. No protected-authority list exists (the issue's
   * optional item 4 is not built), so none is reported.
   */
  public static String describeGates() {
    return "authority=CONSOLIDATION policy=may-supersede(consolidate:+may-admit)"
        + " trust=admission-gate pins=kept refusals=journalled consolidate=episodic-only";
  }

  public Compaction(String writerId) {
    this.writerId = Objects.requireNonNull(writerId, "writerId");
  }

  /**
   * Retires restatements: walking currently-valid memories in {@link
   * MemoryStore#duplicateSurvivor}'s order, any memory of the same type, scope and access policy
   * that sorts after one and whose embedding sits at or above {@code similarity} is retired in
   * favour of it, naming it under {@link MemoryStore#SUPERSEDED_BY_KEY}. A pinned memory, or one
   * whose trust is above the survivor's when it is retired (a verification can land between the
   * pass reading it and retiring it), is kept.
   *
   * @param similarity cosine threshold; the admission near-duplicate threshold is a sensible floor
   */
  public CompactionStats deduplicate(
      MemoryStore store, MemoryScope scope, double similarity, Instant now) {
    return deduplicate(store, scope, similarity, now, id -> {});
  }

  /**
   * Retires restatements as {@link #deduplicate(MemoryStore, MemoryScope, double, Instant)} does,
   * naming each copy it retires to {@code onRetired} as it retires it, so a consolidation tier that
   * condensed the copy can follow (#567).
   */
  public CompactionStats deduplicate(
      MemoryStore store,
      MemoryScope scope,
      double similarity,
      Instant now,
      java.util.function.Consumer<String> onRetired) {
    Objects.requireNonNull(store, "store");
    Objects.requireNonNull(onRetired, "onRetired");
    Objects.requireNonNull(scope, "scope");
    if (!(similarity > 0.0 && similarity <= 1.0)) {
      throw new IllegalArgumentException("similarity must be in (0, 1]: " + similarity);
    }
    var live = validRecords(store, scope, now);
    if (live.size() < 2) {
      return CompactionStats.none(live.size());
    }
    if (store.compactionRefusal(scope, "deduplicate", false, now) != null) {
      return CompactionStats.refused(live.size());
    }
    // Survivor first: of any pair, the one duplicateSurvivor would elect is compared from.
    live.sort(MemoryStore.SURVIVOR_FIRST);

    var retired = new HashSet<String>();
    var count = 0;
    var keptPinned = 0;
    var keptByTrust = 0;
    // Compared at the score's precision (#219): index scores are floats, and a pair exactly at the
    // threshold scores the float nearest it, which may sit just below the double.
    var threshold = (float) similarity;
    for (var original : live) {
      if (retired.contains(original.id())) {
        continue;
      }
      var vector = store.vectorOf(original.scope(), original.id());
      if (vector.isEmpty()) {
        continue;
      }
      var neighbours =
          store.searchVectors(
              vector.get(),
              live.size(),
              // Valid now, as the budget counts (#220): retired memories stay indexed, and without
              // this they took slots and pushed a live duplicate out of the top live.size().
              MemoryFilter.any().inScope(scope.segment()).validAt(now));
      for (var neighbour : neighbours) {
        if (neighbour.id().equals(original.id())
            || retired.contains(neighbour.id())
            || neighbour.score() < threshold) {
          continue;
        }
        var candidate = store.get(scope, neighbour.id()).orElse(null);
        // One partition, as the dreamed merge (DreamStages.duplicateMerge): the same type, scope
        // (tenant, user, agent, session) and access policy, so no copy is retired in favour of
        // one its owner may not read, nor one agent's in favour of another's (#526 review).
        if (candidate == null
            || !candidate.validity().isValidAt(now)
            || !candidate.typeId().equals(original.typeId())
            || !candidate.scope().equals(original.scope())
            || !candidate.access().equals(original.access())
            || MemoryStore.SURVIVOR_FIRST.compare(candidate, original) < 0) {
          continue;
        }
        var outcome =
            store.retireByCompaction(
                scope,
                candidate.id(),
                InvalidationClaim.causedBy(
                    supersededAt(candidate, original, now),
                    InvalidationReason.SUPERSEDED,
                    original.contentHash(),
                    writerId,
                    now),
                Trust.of(original.metadata()),
                original.id(),
                true);
        switch (outcome) {
          case RETIRED -> {
            retired.add(candidate.id());
            onRetired.accept(candidate.id());
            count++;
          }
          case KEPT_PINNED -> keptPinned++;
          case KEPT_BY_TRUST -> keptByTrust++;
          case NOT_CURRENT -> {}
        }
      }
    }
    return new CompactionStats(live.size(), count, 0, 0, false, keptPinned, keptByTrust);
  }

  /**
   * What the summariser is asked for (#277): an account of what happened, not a restatement of
   * facts. A standing fact, preference or rule stays a memory of its own; folding it into a
   * model-written summary and retiring it is what #267 measured as a leak.
   */
  public static final String EPISODE_SUMMARY_INSTRUCTION =
      "Summarise these older episodes as one account of what happened, in time order, in at most"
          + " 200 words: who did what, when and where. Keep every name, date and number exactly."
          + " When an episode states a fact, preference or rule, recount it as what was said"
          + " (\"Jordan said ...\"), never drop it and never restate it as a standing fact of its"
          + " own.";

  /**
   * Folds episodic memories older than {@code olderThan} into one summary per pass, retiring the
   * originals under claims that name it.
   *
   * <p>Episodic only (#277, owner decision): summarization loses detail by construction —
   * constraints, numbers, edge cases — so this folds episodic clutter and never the types a system
   * reasons from; {@code typeId} other than {@code episodic} is refused. An episode that carries a
   * claim (subject, predicate and object) is not folded either. The summariser is asked for {@link
   * #EPISODE_SUMMARY_INSTRUCTION}. The derivation trail is what makes the loss recoverable: the
   * summary says which memories it came from, and those memories are retired, never removed.
   *
   * @throws IllegalArgumentException when {@code typeId} is not {@code episodic}
   * @param minimumToFold refuses to summarize fewer than this many memories; folding two episodes
   *     into a summary costs detail and saves nothing
   */
  public CompactionStats consolidateOlderThan(
      MemoryStore store,
      MemoryScope scope,
      String typeId,
      Duration olderThan,
      int minimumToFold,
      Summarizer summarizer,
      Function<String, float[]> embed,
      Instant now) {
    return consolidateOlderThan(
        store, scope, typeId, olderThan, minimumToFold, summarizer, embed, now, 0);
  }

  /**
   * As above, with the fan-in bounded (#265): at most {@code maxFanIn} sources per summary, so a
   * pass over {@code n} foldable memories writes {@code ceil(n / maxFanIn)} summaries in recorded
   * order, each deriving from and retiring only its own sources. {@code 0} is unbounded, the
   * behaviour every measurement before #265 ran under. A switch, not a default: whether a bounded
   * summary keeps more of what was folded is what the survival harness measures.
   */
  public CompactionStats consolidateOlderThan(
      MemoryStore store,
      MemoryScope scope,
      String typeId,
      Duration olderThan,
      int minimumToFold,
      Summarizer summarizer,
      Function<String, float[]> embed,
      Instant now,
      int maxFanIn) {
    return consolidateOlderThan(
        store,
        scope,
        typeId,
        olderThan,
        minimumToFold,
        summarizer,
        embed,
        now,
        maxFanIn,
        summary -> {},
        false);
  }

  /**
   * As above, telling {@code onWritten} of each summary once it is stored and the sources it folds
   * are retired (#561): a compaction summary is written directly, past admission, so this is how a
   * host hands it to what observes admissions, such as a consolidation tier that condenses it.
   * {@code onWritten} runs on the calling thread, holding no lock of the store.
   *
   * <p>Folds per owner when {@code perOwner} is set (#574), as a host does while agent memories are
   * private. The foldable memories are then partitioned by the agent that owns them (none for a
   * memory no agent wrote) and by access policy, and each partition folds on its own: into
   * summaries in the scope of the pass narrowed to that agent (or to no agent), carrying the
   * partition's access policy, and only when the partition alone reaches {@code minimumToFold}. No
   * summary restates one agent's private memories in a record another owner holds, and an agent's
   * episodes stay readable to it through its own summary. Trust ceiling, pins and the stand-in for
   * what a pass kept back are each settled within the partition. Without it the segment folds as
   * one owner, into summaries in the scope of the pass, still partitioned by access policy (#611):
   * a summary is never readable more widely than any memory it folds, and a partition below {@code
   * minimumToFold} stays as it is.
   */
  public CompactionStats consolidateOlderThan(
      MemoryStore store,
      MemoryScope scope,
      String typeId,
      Duration olderThan,
      int minimumToFold,
      Summarizer summarizer,
      Function<String, float[]> embed,
      Instant now,
      int maxFanIn,
      java.util.function.Consumer<MemoryRecord> onWritten,
      boolean perOwner) {
    Objects.requireNonNull(onWritten, "onWritten");
    Objects.requireNonNull(typeId, "typeId");
    requireEpisodic(typeId);
    if (maxFanIn < 0) {
      throw new IllegalArgumentException("maxFanIn must not be negative: " + maxFanIn);
    }
    Objects.requireNonNull(olderThan, "olderThan");
    Objects.requireNonNull(summarizer, "summarizer");
    Objects.requireNonNull(embed, "embed");
    if (minimumToFold < 2) {
      throw new IllegalArgumentException("minimumToFold must be at least 2: " + minimumToFold);
    }
    // Captured before the sources are read (#317, #340): the summary is refused if the segment is
    // erased while it is computed, so it never restates what the erasure removed.
    var readEpoch = store.erasureEpoch(scope);
    var cutoff = now.minus(olderThan);
    var old =
        validRecords(store, scope, now).stream()
            .filter(record -> record.typeId().equals(typeId))
            .filter(record -> record.validity().recordedAt().isBefore(cutoff))
            .filter(record -> !isClaim(record))
            .sorted(FOLD_ORDER)
            .toList();
    if (old.size() < minimumToFold) {
      return CompactionStats.none(old.size());
    }
    if (store.compactionRefusal(scope, "consolidate", true, now) != null) {
      return CompactionStats.refused(old.size());
    }
    var owners = new LinkedHashMap<Owner, List<MemoryRecord>>();
    var unowned =
        new MemoryScope(
            scope.tenantId(), scope.scopeId(), java.util.Optional.empty(), scope.sessionId());
    for (var record : old) {
      // By access group (#633): two policies admitting the same principals fold together. The
      // summary's own access is still the meet of what it folds (foldOwner).
      var group =
          com.integrallis.memory.api.security.AccessPolicy.group(record.access(), scope.scopeId());
      var owner =
          perOwner
              ? new Owner(
                  new MemoryScope(
                      scope.tenantId(),
                      scope.scopeId(),
                      record.scope().agentId(),
                      scope.sessionId()),
                  group)
              // #611: folds split by access group in both modes (#633), as deduplication does
              // (#526). A pass that is not per owner writes into the scope it runs over without its
              // agent (#629): it reads the whole segment, so a summary in an agent's scope would
              // hand that agent every other agent's episodes as its own.
              : new Owner(unowned, group);
      owners.computeIfAbsent(owner, unused -> new ArrayList<>()).add(record);
    }
    var tally = new Tally();
    for (var entry : owners.entrySet()) {
      var erased =
          foldOwner(
              store,
              scope,
              entry.getKey(),
              entry.getValue(),
              typeId,
              minimumToFold,
              summarizer,
              embed,
              now,
              maxFanIn,
              onWritten,
              readEpoch,
              tally);
      if (erased) {
        return new CompactionStats(
            old.size(),
            0,
            tally.folded,
            tally.written,
            tally.refusedByPolicy,
            tally.keptPinned,
            tally.keptByTrust,
            true);
      }
    }
    return new CompactionStats(
        old.size(),
        0,
        tally.folded,
        tally.written,
        tally.refusedByPolicy,
        tally.keptPinned,
        tally.keptByTrust);
  }

  /**
   * The order a pass folds in: recorded order, then valid order, and episodes recorded and valid at
   * one instant (a session promotion admits its turns at one instant) by their text and then id, so
   * a summariser is handed the same input for the same episodes in every run rather than the
   * store's iteration order (#574's test fixture surfaced it).
   */
  private static final Comparator<MemoryRecord> FOLD_ORDER =
      Comparator.<MemoryRecord, Instant>comparing(record -> record.validity().recordedAt())
          .thenComparing(record -> record.validity().validFrom())
          .thenComparing(MemoryRecord::content)
          .thenComparing(MemoryRecord::id);

  /**
   * Whose summary a partition folds into (#574): the scope it is written in and the access policy
   * of the memories in it (#611).
   */
  private record Owner(
      MemoryScope scope, com.integrallis.memory.api.security.AccessPolicy access) {}

  /** What the partitions of one pass did, summed. */
  private static final class Tally {
    int folded;
    int written;
    int keptPinned;
    int keptByTrust;
    boolean refusedByPolicy;
  }

  /**
   * Folds one owner's memories ({@code old}, oldest first) into summaries in {@code owner}'s scope,
   * adding what it did to {@code tally}.
   *
   * @return whether the summary was refused because the segment was erased while it was computed
   *     (#317), so the pass stops
   */
  private boolean foldOwner(
      MemoryStore store,
      MemoryScope scope,
      Owner owner,
      List<MemoryRecord> old,
      String typeId,
      int minimumToFold,
      Summarizer summarizer,
      Function<String, float[]> embed,
      Instant now,
      int maxFanIn,
      java.util.function.Consumer<MemoryRecord> onWritten,
      long readEpoch,
      Tally tally) {
    // The pass was checked against the scope it runs over; the summary is written in the owner's
    // scope, so that scope's write policy must let CONSOLIDATION admit and retire there too. The
    // same scope when not folding per owner, where the pass already passed it.
    if (!owner.scope().equals(scope)
        && store.compactionRefusal(owner.scope(), "consolidate", true, now) != null) {
      tally.refusedByPolicy = true;
      return false;
    }
    // What the summary may retire is settled before it is written, so it derives only from what it
    // replaces (#268). Pins go first; the summary's trust is then the ceiling of what is left (the
    // weakest source, as Consolidation computes it along derivedFrom), and anything above that
    // ceiling is kept by admission's trust gate rather than folded into a summary that could not
    // retire it.
    var unpinned = old.stream().filter(record -> !LifecycleMaintenance.isPinned(record)).toList();
    var ceiling = Trust.AUTHORITATIVE;
    for (var record : unpinned) {
      ceiling = ceiling.and(Trust.of(record.metadata()));
    }
    var replacementTrust = ceiling;
    var fold =
        unpinned.stream()
            .filter(record -> MemoryStore.compactionKeeps(record, replacementTrust) == null)
            .toList();
    if (old.size() < minimumToFold) {
      // A partition too small to fold even with nothing kept: the pass would never have retired
      // any of it, so nothing here counts as kept (review of #627).
      return false;
    }
    tally.keptPinned += old.size() - unpinned.size();
    tally.keptByTrust += unpinned.size() - fold.size();
    if (fold.size() < minimumToFold) {
      return false;
    }

    var chunks = new ArrayList<List<MemoryRecord>>();
    if (maxFanIn == 0 || fold.size() <= maxFanIn) {
      chunks.add(fold);
    } else {
      for (var from = 0; from < fold.size(); from += maxFanIn) {
        chunks.add(fold.subList(from, Math.min(fold.size(), from + maxFanIn)));
      }
    }
    var written = new ArrayList<MemoryRecord>(chunks.size());
    var retired = new java.util.HashSet<String>();
    for (var chunk : chunks) {
      var texts = chunk.stream().map(MemoryRecord::content).toList();
      var summary = summarizer.summarize(texts, EPISODE_SUMMARY_INSTRUCTION);
      if (summary == null || summary.isBlank()) {
        // A failed summarizer must not cost the memories it was going to fold: this chunk stays,
        // and the chunks already written stand.
        continue;
      }
      var metadata = new LinkedHashMap<String, String>();
      metadata.put(
          DERIVED_FROM_KEY, String.join(",", chunk.stream().map(MemoryRecord::id).toList()));
      metadata.put(Trust.TRUST_KEY, replacementTrust.declared());
      metadata.put(WriteAuthority.KEY, WriteAuthority.CONSOLIDATION.name());
      metadata.put(SUMMARY_KEY, typeId);
      // Minted as every other write path mints an id (#508): the type and the millisecond named
      // nothing unique, so two segments, or one segment twice, consolidating a type within one
      // millisecond wrote the same id, and the second summary replaced the first. The type is the
      // record's own typeId; the sources are in derivedFrom.
      var created =
          MemoryRecord.create(
              "mem-" + java.util.UUID.randomUUID(), owner.scope(), typeId, summary, metadata, now);
      // Readable only by those who could read every source (#611), the rule every derived record
      // follows. A partition holds one access policy, so this is that policy; computed from the
      // chunk rather than taken from the partition key, so a change to how partitions form can
      // never widen a summary.
      var consolidated =
          created.withAccess(
              com.integrallis.memory.api.security.AccessPolicy.narrowest(
                  chunk.stream().map(MemoryRecord::access).toList(), created.scope().scopeId()));
      try {
        store.remember(consolidated, embed.apply(summary), readEpoch);
      } catch (MemoryStore.StaleErasureEpochException erased) {
        // The sources were erased while the summary was computed: dropped, nothing folded.
        return true;
      }
      written.add(consolidated);
      tally.written++;
      for (var record : chunk) {
        var outcome =
            store.retireByCompaction(
                scope,
                record.id(),
                // The summary's id as the fold's own record of it (#528): its content hash moves
                // with any later change to its metadata.
                InvalidationClaim.causedBy(
                        now,
                        InvalidationReason.SUPERSEDED,
                        consolidated.contentHash(),
                        writerId,
                        now)
                    .withProvenance(consolidated.id()),
                replacementTrust,
                consolidated.id());
        retired.add(record.id());
        if (outcome == MemoryStore.CompactionRetirement.RETIRED) {
          tally.folded++;
        }
      }
      onWritten.accept(consolidated);
    }
    if (written.isEmpty()) {
      return false;
    }
    // The candidates kept back before any summary (pinned, or above the trust ceiling) still go
    // through the store's gate, so each is a REFUSED journal line naming a summary: the last one
    // written for the same owner stands in for the pass. A chunk whose summariser failed is not
    // among them: its sources stay current, untouched.
    var foldable = new java.util.HashSet<String>();
    fold.forEach(record -> foldable.add(record.id()));
    var last = written.getLast();
    for (var record : old) {
      if (retired.contains(record.id()) || foldable.contains(record.id())) {
        continue;
      }
      store.retireByCompaction(
          scope,
          record.id(),
          InvalidationClaim.causedBy(
                  now, InvalidationReason.SUPERSEDED, last.contentHash(), writerId, now)
              .withProvenance(last.id()),
          replacementTrust,
          last.id());
    }
    return false;
  }

  /**
   * What {@link #narrowWideSummaries} did (#629).
   *
   * @param retired the summaries retired, each readable more widely than what it folds
   * @param written the summaries written in their place, one per access group of what it folds
   * @param kept the wide summaries a pin or the trust gate kept current ({@link
   *     MemoryStore#compactionKeeps}), with nothing written beside them
   * @param refused why the scope's write policy refused the pass, when it did; nothing changed
   */
  public record Narrowed(
      List<String> retired,
      List<MemoryRecord> written,
      List<String> kept,
      java.util.Optional<String> refused) {

    public Narrowed {
      retired = List.copyOf(retired);
      written = List.copyOf(written);
      kept = List.copyOf(kept);
      Objects.requireNonNull(refused, "refused");
    }

    static final Narrowed NONE =
        new Narrowed(List.of(), List.of(), List.of(), java.util.Optional.empty());
  }

  /**
   * Replaces the compaction summaries of {@code typeId} that are readable more widely than what
   * they fold (#629): a pass before #627 folded a segment's episodes into one summary of the
   * default policy whatever their access, so a CONFIDENTIAL or owner-private episode stayed
   * readable through it. A summary is wider when meeting its own policy with the meet of its
   * sources ({@link com.integrallis.memory.api.security.AccessPolicy#narrowest}) gives a different
   * access group (the meet of a policy alone, as the tier files groups).
   *
   * <p>Each such summary is re-derived, not edited in place: its sources (retired by the fold, and
   * read from the store's history) are grouped by access, each group is summarised on its own into
   * a summary carrying that group's meet, derived from that group, and the wide summary is then
   * retired under a SUPERSEDED claim naming its replacements, through the compaction gates. A
   * summary a pin or the trust gate keeps is reported kept and nothing is written beside it. A
   * summary folded from earlier summaries is judged by its sources as they now stand: oldest first,
   * so a wide summary it folded has been replaced already, and its replacements are what it is
   * grouped from. A replacement is written in the wide summary's scope, or the segment's when its
   * sources belong to agents other than that scope's (#629 item 1). A summariser that fails leaves
   * the summary as it is. A second run finds nothing to do.
   */
  public Narrowed narrowWideSummaries(
      MemoryStore store,
      MemoryScope scope,
      String typeId,
      Summarizer summarizer,
      Function<String, float[]> embed,
      Instant now) {
    Objects.requireNonNull(store, "store");
    Objects.requireNonNull(scope, "scope");
    requireEpisodic(typeId);
    Objects.requireNonNull(summarizer, "summarizer");
    Objects.requireNonNull(embed, "embed");
    Objects.requireNonNull(now, "now");
    var readEpoch = store.erasureEpoch(scope);
    var byId = new java.util.HashMap<String, MemoryRecord>();
    var summaries = new ArrayList<MemoryRecord>();
    for (var record : store.records(scope)) {
      byId.put(record.id(), record);
      if (typeId.equals(record.metadata().get(SUMMARY_KEY))
          && record.validity().isValidAt(now)
          && record.validity().isCurrentRecord()) {
        summaries.add(record);
      }
    }
    summaries.sort(FOLD_ORDER);
    var subject = scope.scopeId();
    var replacedBy = new java.util.HashMap<String, List<MemoryRecord>>();
    var retired = new ArrayList<String>();
    var written = new ArrayList<MemoryRecord>();
    var kept = new ArrayList<String>();
    var checkedPolicy = false;
    for (var summary : summaries) {
      var members = new ArrayList<MemoryRecord>();
      collectMembers(summary, typeId, byId, replacedBy, now, members, new HashSet<>());
      if (members.isEmpty()) {
        continue;
      }
      var meet =
          com.integrallis.memory.api.security.AccessPolicy.narrowest(
              members.stream().map(MemoryRecord::access).toList(), subject);
      var own = accessGroup(summary.access(), subject);
      var met =
          accessGroup(
              com.integrallis.memory.api.security.AccessPolicy.narrowest(
                  List.of(summary.access(), meet), subject),
              subject);
      if (met.equals(own)) {
        continue;
      }
      if (!checkedPolicy) {
        var refusal = store.compactionRefusal(scope, "narrow wide summaries", true, now);
        if (refusal != null) {
          return new Narrowed(List.of(), List.of(), List.of(), java.util.Optional.of(refusal));
        }
        checkedPolicy = true;
      }
      var trust = Trust.AUTHORITATIVE;
      for (var member : members) {
        trust = trust.and(Trust.of(member.metadata()));
      }
      if (MemoryStore.compactionKeeps(summary, trust) != null) {
        kept.add(summary.id());
        continue;
      }
      var groups =
          new LinkedHashMap<com.integrallis.memory.api.security.AccessPolicy, List<MemoryRecord>>();
      for (var member : members) {
        groups
            .computeIfAbsent(accessGroup(member.access(), subject), unused -> new ArrayList<>())
            .add(member);
      }
      // A pass that wrote a group's replacement and stopped before retiring the wide summary
      // (review of #648): that replacement is current already, derived from exactly the group and
      // carrying its access, and is reused rather than written again.
      var existing = new java.util.IdentityHashMap<List<MemoryRecord>, MemoryRecord>();
      for (var group : groups.values()) {
        var ids = new HashSet<String>();
        group.forEach(member -> ids.add(member.id()));
        var access =
            accessGroup(
                com.integrallis.memory.api.security.AccessPolicy.narrowest(
                    group.stream().map(MemoryRecord::access).toList(), subject),
                subject);
        for (var other : summaries) {
          if (other != summary
              && !retired.contains(other.id())
              && new HashSet<>(
                      List.of(other.metadata().getOrDefault(DERIVED_FROM_KEY, "").split(",")))
                  .equals(ids)
              && accessGroup(other.access(), subject).equals(access)) {
            existing.put(group, other);
            break;
          }
        }
      }
      // Every group summarised before anything is written, so a failed summariser changes nothing.
      var texts = new ArrayList<String>();
      for (var group : groups.values()) {
        if (existing.containsKey(group)) {
          texts.add(null);
          continue;
        }
        var text =
            summarizer.summarize(
                group.stream().map(MemoryRecord::content).toList(), EPISODE_SUMMARY_INSTRUCTION);
        if (text == null || text.isBlank()) {
          texts = null;
          break;
        }
        texts.add(text);
      }
      if (texts == null) {
        continue;
      }
      var replacements = new ArrayList<MemoryRecord>();
      var i = 0;
      for (var group : groups.values()) {
        var reused = existing.get(group);
        if (reused != null) {
          replacements.add(reused);
          i++;
          continue;
        }
        var groupTrust = Trust.AUTHORITATIVE;
        for (var member : group) {
          groupTrust = groupTrust.and(Trust.of(member.metadata()));
        }
        var metadata = new LinkedHashMap<String, String>();
        metadata.put(
            DERIVED_FROM_KEY, String.join(",", group.stream().map(MemoryRecord::id).toList()));
        metadata.put(Trust.TRUST_KEY, groupTrust.declared());
        metadata.put(WriteAuthority.KEY, WriteAuthority.CONSOLIDATION.name());
        metadata.put(SUMMARY_KEY, typeId);
        var agent = summary.scope().agentId();
        var sameOwner = group.stream().allMatch(member -> member.scope().agentId().equals(agent));
        var into =
            sameOwner
                ? summary.scope()
                : new MemoryScope(
                    summary.scope().tenantId(),
                    summary.scope().scopeId(),
                    java.util.Optional.empty(),
                    summary.scope().sessionId());
        var text = texts.get(i++);
        var replacement =
            MemoryRecord.create(
                    "mem-" + java.util.UUID.randomUUID(), into, typeId, text, metadata, now)
                .withAccess(
                    com.integrallis.memory.api.security.AccessPolicy.narrowest(
                        group.stream().map(MemoryRecord::access).toList(), subject));
        try {
          store.remember(replacement, embed.apply(text), readEpoch);
        } catch (MemoryStore.StaleErasureEpochException erased) {
          // The segment was erased while this ran: stop, as a fold does.
          return new Narrowed(retired, written, kept, java.util.Optional.empty());
        }
        replacements.add(replacement);
      }
      var outcome =
          store.retireByCompaction(
              scope,
              summary.id(),
              InvalidationClaim.of(now, InvalidationReason.SUPERSEDED, writerId, now)
                  .withProvenance(
                      "readable more widely than the episodes it folds (#629); re-derived per"
                          + " access group as "
                          + String.join(",", replacements.stream().map(MemoryRecord::id).toList())),
              trust,
              replacements.getFirst().id());
      if (outcome == MemoryStore.CompactionRetirement.RETIRED) {
        retired.add(summary.id());
      }
      replacements.stream().filter(r -> !existing.containsValue(r)).forEach(written::add);
      replacedBy.put(summary.id(), replacements);
    }
    return retired.isEmpty() && written.isEmpty() && kept.isEmpty()
        ? Narrowed.NONE
        : new Narrowed(retired, written, kept, java.util.Optional.empty());
  }

  /**
   * The records {@code summary} folds, as they now stand (review of #648): a member a wide summary
   * this run replaced is its replacements, and a member that is itself a compaction summary no
   * longer current (folded into this one, or retired by an earlier run) is the records under it, to
   * the episodes. Judged by a retired inner summary's own wide policy, an outer summary looked no
   * wider than its members.
   */
  private static void collectMembers(
      MemoryRecord summary,
      String typeId,
      java.util.Map<String, MemoryRecord> byId,
      java.util.Map<String, List<MemoryRecord>> replacedBy,
      Instant now,
      List<MemoryRecord> members,
      java.util.Set<String> visiting) {
    if (!visiting.add(summary.id())) {
      return;
    }
    for (var id : summary.metadata().getOrDefault(DERIVED_FROM_KEY, "").split(",")) {
      var replacements = replacedBy.get(id);
      var member = byId.get(id);
      if (replacements != null) {
        members.addAll(replacements);
      } else if (member == null) {
        continue;
      } else if (typeId.equals(member.metadata().get(SUMMARY_KEY))
          && !(member.validity().isValidAt(now) && member.validity().isCurrentRecord())) {
        collectMembers(member, typeId, byId, replacedBy, now, members, visiting);
      } else {
        members.add(member);
      }
    }
  }

  /**
   * A policy's access group: its meet with itself, as a derived record over it alone carries it.
   * Two policies admitting the same principals can still differ here; {@code AccessPolicy.group}
   * (#633, PR #646) keys groups by audience exactly and replaces this once it is merged.
   */
  private static com.integrallis.memory.api.security.AccessPolicy accessGroup(
      com.integrallis.memory.api.security.AccessPolicy access, String subjectId) {
    return com.integrallis.memory.api.security.AccessPolicy.narrowest(List.of(access), subjectId);
  }

  /**
   * When a retired copy stops being believed (#526 review). A survivor that began later took over
   * at its own valid-from, as a supersession's replacement does, so the claim is at that instant:
   * what a task revert matches ({@link TaskRevertPlan#causedByTask}) to bring the retired copy back
   * when it retires the survivor. A survivor that began earlier was restated by the copy, which is
   * retired as of the pass, as before; so is one valid only in the future.
   */
  private static Instant supersededAt(MemoryRecord retired, MemoryRecord survivor, Instant now) {
    var from = survivor.validity().validFrom();
    return from.isAfter(retired.validity().validFrom()) && !from.isAfter(now) ? from : now;
  }

  private static List<MemoryRecord> validRecords(
      MemoryStore store, MemoryScope scope, Instant now) {
    var live = new ArrayList<MemoryRecord>();
    for (var record : store.records(scope)) {
      if (record.validity().isValidAt(now)) {
        live.add(record);
      }
    }
    return live;
  }

  /**
   * Refuses a consolidation of any type but {@code episodic} (#277): the one check the library pass
   * and the maintenance route share.
   *
   * @throws IllegalArgumentException naming the type and why
   */
  public static void requireEpisodic(String typeId) {
    if (!com.integrallis.memory.api.model.MemoryType.EPISODIC.id().equals(typeId)) {
      throw new IllegalArgumentException(
          "consolidation folds episodic memories only, not '"
              + typeId
              + "': a summary restates what it folds and retires it, which loses the facts a"
              + " system reasons from (#277)");
    }
  }

  /** A record carrying {@code subject}, {@code predicate} and {@code object} is a claim. */
  private static boolean isClaim(MemoryRecord record) {
    var metadata = record.metadata();
    return metadata.get(ClaimGraph.SUBJECT_KEY) != null
        && metadata.get(ClaimGraph.PREDICATE_KEY) != null
        && metadata.get(ClaimGraph.OBJECT_KEY) != null;
  }
}
