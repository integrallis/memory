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
package com.integrallis.memory.core.graph;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.core.MemoryStore;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * One entity's claims and their whole history, compacted into a single retrieval unit.
 *
 * <p>This is the join between two things that already existed here and had never been connected.
 * {@link com.integrallis.memory.core.consolidation.Consolidation} compacts, but groups by position
 * in the ingestion stream — every N chunks become a section — so it is blind to what its sources
 * are about. {@link ClaimGraph} relates, but expands: it walks from an entity and returns every
 * claim it crossed. Compaction did not know about relatedness and relatedness did not compact.
 *
 * <p>The gap that leaves is measurable. On 2026-09-04 fact atomisation scored 0.000 on multi-hop
 * conflict resolution against 0.067 for plain chunks, because a chunk carries fifty facts and ten
 * atomic claims almost never contain both ends of a chain; a two-hop walk recovered it to 0.400 but
 * answers arrived buried in walked evidence, at F1 0.024. A chunk is dense but not
 * contradiction-decidable, since no single sentence inside it can be retired. An atom is decidable
 * but narrow. A trunk is meant to be both: as dense as a chunk because it carries a neighbourhood,
 * as decidable as an atom because the atoms remain underneath it and it is only ever derived.
 *
 * <p><b>History is the compaction, not a loss of it.</b> A trunk narrates superseded claims beside
 * current ones with their intervals — "spouse: Olga of Kiev until 1962-03-01, then Nadia of Kiev" —
 * which is strictly denser than two claims plus an invalidation record and answers both the current
 * question and the as-of question from one unit. Flattening to the current value would throw away
 * the property the derived graph gives for free.
 *
 * <p>Nothing here is stored by this class and no model is called. The rendering is structural and
 * deterministic, which is deliberate for a first arm: it cannot hallucinate a relation the claims
 * do not asserta and it isolates "does one dense record per neighbourhood help" from "is the
 * summariser any good". Passing the narrative through a summariser is the obvious second arm and a
 * separate measurement.
 */
public final class ClaimTrunk {

  /** The memory type a compacted trunk is stored under, when one is written. */
  public static final String TRUNK_TYPE = "trunk";

  /** Metadata key naming the entity a trunk is anchored on. */
  public static final String ANCHOR_KEY = "trunkAnchor";

  /**
   * Metadata key listing every entity a trunk covers, not only its anchor.
   *
   * <p>Without this a trunk is findable mainly by the entity it is named after, while the questions
   * that need it routinely name a different one — "where did the spouse of Igor die" is answered by
   * Igor's trunk but says "spouse", and a two-hop question names the far entity in half the cases.
   * The anchor is an implementation detail of how claims were grouped; the inventory is what a
   * reader actually asks by.
   */
  public static final String ENTITIES_KEY = "entities";

  /**
   * Metadata key listing the predicates a trunk asserts, so a question can prefer trunks that hold
   * the relation it asks about rather than ones that merely mention the entity.
   */
  public static final String PREDICATES_KEY = "predicates";

  /**
   * Metadata key marking a trunk that carries at least one superseded value.
   *
   * <p>A conflict-resolution question is, by construction, one where a value changed. This is the
   * only signal in the system that says "something here was contested", and it exists only because
   * the history lives inside the retrievable unit rather than beside it.
   */
  public static final String HAS_HISTORY_KEY = "hasHistory";

  /** Metadata key counting supersessions inside a trunk — how contested this neighbourhood is. */
  public static final String CHURN_KEY = "churn";

  /**
   * Metadata key carrying the weakest trust among the claims a trunk compacted.
   *
   * <p>A trunk is a derivation like any summary, and a more dangerous one: it merges claims from
   * many sources into a single retrievable unit, so one untrusted claim inside it is no longer
   * separable from the rest by any reader downstream.
   */
  public static final String TRUST_KEY = com.integrallis.memory.api.provenance.Trust.TRUST_KEY;

  /**
   * The claim limit of the rebuild that wrote a trunk ({@code memory.server.trunk.max-claims}),
   * recorded on it so a re-derivation that adds the version a closed claim was superseded into
   * never grows the trunk past it (review of #645). Carried over to the trunks written in its
   * place.
   */
  public static final String MAX_CLAIMS_KEY = "trunkMaxClaims";

  /**
   * The limit taken for a trunk written before {@link #MAX_CLAIMS_KEY} was recorded:
   * memory-server's default {@code memory.server.trunk.max-claims}.
   */
  public static final int DEFAULT_MAX_CLAIMS = 40;

  private ClaimTrunk() {}

  /**
   * The reasons that remove a claim rather than move it into history (E127): a deletion ({@code
   * RETRACTED}), a forget ({@code FORGOTTEN}) or an erasure ({@code ERASED}). A superseded or
   * contradicted claim is history and a trunk narrates it; a removed one is not.
   */
  public static final Set<com.integrallis.memory.api.temporal.InvalidationReason> REMOVING_REASONS =
      java.util.Collections.unmodifiableSet(
          java.util.EnumSet.of(
              com.integrallis.memory.api.temporal.InvalidationReason.RETRACTED,
              com.integrallis.memory.api.temporal.InvalidationReason.FORGOTTEN,
              com.integrallis.memory.api.temporal.InvalidationReason.ERASED));

  /** Whether a claim was removed (closed under one of {@link #REMOVING_REASONS}). */
  public static boolean removed(MemoryRecord record) {
    return record.validity().invalidations().stream()
        .anyMatch(claim -> REMOVING_REASONS.contains(claim.reason()));
  }

  /**
   * The one filter every stored trunk is compacted under (#267, E128 arm d): a claim enters a trunk
   * unless it was removed. Superseded and contradicted claims stay, as history. Shared by a rebuild
   * ({@code POST /trunks}) and by the re-derivation after a removal ({@link #rederiveCiting}), so a
   * rebuild never brings back what a removal took out.
   */
  public static boolean notRemoved(MemoryRecord record) {
    return !removed(record);
  }

  /**
   * The end time a narration shows for a claim (#267, owner decision 2026-11-09): the earliest of
   * its closing claims whose cause was not itself removed, or empty when it has none.
   *
   * <p>A claim closed by a replacement that was later deleted, forgotten or erased stays closed,
   * since the removal does not make it current again, but showing when it ended would show that a
   * replacement existed. So the closing claims a removed record caused are left out. A closing
   * claim's cause is the record its {@code causeContentHash} names, found through the store's
   * content-hash lookup; when the hash names no record, or the claim carries none and is a
   * supersession or a contradiction, the claim's {@link MemoryStore#SUPERSEDED_BY_KEY} names it. A
   * closing claim whose cause cannot be found either way (an expiry, a staleness date, a bare
   * retraction of this claim) is kept: nothing about it points at another record.
   */
  public static java.util.Optional<Instant> shownEnd(MemoryStore store, MemoryRecord claim) {
    Objects.requireNonNull(store, "store");
    Objects.requireNonNull(claim, "claim");
    Instant end = null;
    for (var closing : claim.validity().invalidations()) {
      if (causedByRemoved(store, claim, closing)) {
        continue;
      }
      if (end == null || closing.at().isBefore(end)) {
        end = closing.at();
      }
    }
    return java.util.Optional.ofNullable(end);
  }

  private static boolean causedByRemoved(
      MemoryStore store,
      MemoryRecord claim,
      com.integrallis.memory.api.temporal.InvalidationClaim closing) {
    var causes = causesOf(store, claim, closing);
    return !causes.isEmpty() && causes.stream().allMatch(ClaimTrunk::removed);
  }

  /**
   * The record a closing claim names as its cause, as {@link #shownEnd} resolves it: the records
   * stored under its {@code causeContentHash}, else the claim's {@code supersededBy} when the
   * closing claim is a supersession or a contradiction. Empty when it names none.
   */
  private static List<MemoryRecord> causesOf(
      MemoryStore store,
      MemoryRecord claim,
      com.integrallis.memory.api.temporal.InvalidationClaim closing) {
    if (closing.causeContentHash().isPresent()) {
      var causes =
          store.withContentHash(claim.scope(), closing.causeContentHash().get()).stream()
              .filter(cause -> !cause.id().equals(claim.id()))
              .toList();
      if (!causes.isEmpty()) {
        return causes;
      }
    } else if (closing.reason() != com.integrallis.memory.api.temporal.InvalidationReason.SUPERSEDED
        && closing.reason()
            != com.integrallis.memory.api.temporal.InvalidationReason.CONTRADICTED) {
      return List.of();
    }
    var successor = claim.metadata().get(MemoryStore.SUPERSEDED_BY_KEY);
    if (successor == null || successor.isBlank()) {
      return List.of();
    }
    return store.get(claim.scope(), successor).map(List::of).orElse(List.of());
  }

  /**
   * The claims, not themselves removed, that {@code cause} closed: in its history (same subject and
   * predicate) or named by its {@link MemoryStore#SUPERSEDES_KEY}, with a closing claim whose cause
   * resolves to it. Once {@code cause} is removed, these are the claims whose end time a narration
   * stops showing.
   */
  private static List<MemoryRecord> closedBy(MemoryStore store, MemoryRecord cause) {
    var candidates = new LinkedHashMap<String, MemoryRecord>();
    for (var record : store.withClaimKeyOf(cause)) {
      candidates.put(record.id(), record);
    }
    var supersedes = cause.metadata().get(MemoryStore.SUPERSEDES_KEY);
    if (supersedes != null && !supersedes.isBlank()) {
      store.get(cause.scope(), supersedes).ifPresent(r -> candidates.put(r.id(), r));
    }
    candidates.remove(cause.id());
    var closed = new ArrayList<MemoryRecord>();
    for (var candidate : candidates.values()) {
      if (removed(candidate)) {
        continue;
      }
      for (var closing : candidate.validity().invalidations()) {
        if (causesOf(store, candidate, closing).stream()
            .anyMatch(found -> found.id().equals(cause.id()))) {
          closed.add(candidate);
          break;
        }
      }
    }
    return closed;
  }

  /**
   * What {@link #rederiveCiting} did.
   *
   * @param retired the trunks retired: those that cited a removed claim, then those that cited only
   *     a claim whose end time a removed claim gave
   * @param retiredForEndTime how many of {@code retired} are the second kind
   * @param written the trunks written in their place and admitted
   * @param notAdmitted re-derived trunks the store did not admit (an exact duplicate of a current
   *     trunk, or a refusal), or left out because the caller may not write them
   * @param claimsRead claim records read to re-derive
   * @param leftOut one line per re-derived trunk left out because the caller may not write it,
   *     naming the retired trunk, the claims of the group and their access (review 3 of #630)
   */
  public record Rederived(
      List<String> retired,
      int retiredForEndTime,
      List<String> written,
      int notAdmitted,
      int claimsRead,
      List<String> leftOut) {

    /** Nothing cited a removed claim. */
    public static final Rederived NONE = new Rederived(List.of(), 0, List.of(), 0, 0, List.of());

    /**
     * Nothing was done because the caller's {@code ready} check refused the plan found under the
     * lock (#656): the caller prepares again and retries. Compared by identity, never by equals.
     */
    public static final Rederived NOT_READY =
        new Rederived(List.of(), 0, List.of(), 0, 0, List.of("not ready"));

    public Rederived {
      retired = List.copyOf(retired);
      written = List.copyOf(written);
      leftOut = List.copyOf(leftOut);
    }
  }

  /**
   * Makes the segment's trunks forget-safe after a removal (#267, E128 arm d, owner decision
   * 2026-11-09). Of {@code ids}, only the claims that were removed ({@link #removed}) count; a
   * superseded or contradicted claim is history and changes nothing here. Every current trunk whose
   * {@code derivedFrom} names one is retired ({@code SOURCE_RETIRED}), and then written again under
   * the same anchor from its cited claims that pass {@link #notRemoved}, in the same order, through
   * {@code admit}. A trunk left with no claim is not written again.
   *
   * <p>A trunk that does not cite the removed claim but cites a claim it closed is retired and
   * written again too. That trunk dated the closed claim by the removed one ({@code [until t]}),
   * and the end-time rule ({@link #shownEnd}) says a narration must stop showing that date. Such a
   * trunk exists when a trunk's claim limit took the earlier value and not its replacement.
   *
   * <p>E128 measured the first half of this design in a harness prototype (arm d) on
   * MemoryAgentBench and LongMemEval-S: no current trunk cited or narrated a removed claim
   * afterwards, every still-current claim stayed covered, and it wrote about 1/1,100 of a full
   * rebuild per {@code DELETE}.
   *
   * @param ids the memories just closed; the ones not removed are ignored
   * @param at read under the lock: the retirement's time and the narration's "now", so a trunk is
   *     never narrated as of an instant before the claims it read (#656)
   * @param writerId who the retirement claims name
   * @param mayWrite whether the caller may write a re-derived trunk; one it may not is left out and
   *     counted as not admitted (review 2 of #630)
   * @param admit how a re-derived trunk is stored (the facade's secured admission)
   * @param ready asked under the lock, before anything is retired or admitted, with every
   *     replacement the re-derivation would admit; false leaves everything as it was and returns
   *     {@link Rederived#NOT_READY} (#656)
   */
  public static Rederived rederiveCiting(
      MemoryStore store,
      MemoryScope scope,
      java.util.Collection<String> ids,
      java.util.function.Supplier<Instant> at,
      String writerId,
      java.util.function.Predicate<MemoryRecord> mayWrite,
      java.util.function.Function<
              MemoryRecord, com.integrallis.memory.api.admission.AdmissionDecision>
          admit,
      java.util.function.Predicate<List<MemoryRecord>> ready) {
    Objects.requireNonNull(store, "store");
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(ids, "ids");
    Objects.requireNonNull(at, "at");
    Objects.requireNonNull(admit, "admit");
    Objects.requireNonNull(mayWrite, "mayWrite");
    Objects.requireNonNull(ready, "ready");
    return underSegmentLock(
        scope,
        () -> {
          var targets = citingTargets(store, scope, ids);
          if (targets == null) {
            return Rederived.NONE;
          }
          return rederive(
              store,
              scope,
              targets.targets(),
              targets.forEndTime(),
              true,
              at.get(),
              writerId,
              mayWrite,
              admit,
              ready);
        });
  }

  /**
   * The replacements {@link #rederiveCiting} would admit for {@code ids} as the store stands now,
   * read without the lock and changing nothing (#656): what a caller embeds outside the lock.
   */
  public static List<MemoryRecord> planCiting(
      MemoryStore store,
      MemoryScope scope,
      java.util.Collection<String> ids,
      Instant at,
      java.util.function.Predicate<MemoryRecord> mayWrite) {
    var targets = citingTargets(store, scope, ids);
    return targets == null
        ? List.of()
        : planned(store, scope, targets.targets(), true, at, mayWrite);
  }

  /** The trunks a removal re-derives, and which of them only for an end time; null for none. */
  private record Targets(Map<String, String> targets, Set<String> forEndTime) {}

  private static Targets citingTargets(
      MemoryStore store, MemoryScope scope, java.util.Collection<String> ids) {
    var removedIds = new ArrayList<String>();
    for (var id : ids) {
      store.get(scope, id).filter(ClaimTrunk::removed).ifPresent(r -> removedIds.add(r.id()));
    }
    if (removedIds.isEmpty()) {
      return null;
    }
    var targets = new LinkedHashMap<String, String>();
    citing(
        store, scope, removedIds, targets, source -> "compacted claim " + source + " was removed");
    var undated = new LinkedHashSet<String>();
    for (var id : removedIds) {
      for (var closed : closedBy(store, store.get(scope, id).orElseThrow())) {
        undated.add(closed.id());
      }
    }
    var cited = new LinkedHashSet<>(targets.keySet());
    citing(
        store,
        scope,
        undated,
        targets,
        source -> "compacted claim " + source + " lost the end time a removed claim gave it");
    var forEndTime = new LinkedHashSet<>(targets.keySet());
    forEndTime.removeAll(cited);
    return new Targets(targets, forEndTime);
  }

  /**
   * Makes the segment's trunks current after claims they cite were superseded, contradicted or
   * corrected (#267, the supersede path). A trunk written before the supersession narrated the
   * earlier value as current. Of {@code ids}, only claims that are closed and not removed count; a
   * removal is {@link #rederiveCiting}'s. Each current trunk citing one is written again under the
   * same anchor from its cited claims, partitioned by access as {@link #rederiveCiting} writes
   * them: the superseded claim stays, as history with its end time (E128), and the current version
   * it was superseded into is added within the trunk's claim limit ({@link #MAX_CLAIMS_KEY}). The
   * replacements are admitted first and the trunk is retired ({@code SOURCE_RETIRED}) only when
   * every group stands in a current trunk (admitted, or an exact duplicate of one already current):
   * a failed or refused admission leaves it current, and what was written for it is retired again.
   * A trunk with any group the caller may not write is left current too. Either way it is named in
   * {@link Rederived#leftOut}, never retired part way (review of #645).
   *
   * @param ids the memories just closed by a supersession; the others are ignored
   * @param at read under the lock, as for {@link #rederiveCiting}
   * @param writerId who the retirement claims name
   * @param mayWrite whether the caller may write a re-derived trunk
   * @param admit how a re-derived trunk is stored (the facade's secured admission)
   * @param ready as for {@link #rederiveCiting}
   */
  public static Rederived rederiveSuperseded(
      MemoryStore store,
      MemoryScope scope,
      java.util.Collection<String> ids,
      java.util.function.Supplier<Instant> at,
      String writerId,
      java.util.function.Predicate<MemoryRecord> mayWrite,
      java.util.function.Function<
              MemoryRecord, com.integrallis.memory.api.admission.AdmissionDecision>
          admit,
      java.util.function.Predicate<List<MemoryRecord>> ready) {
    Objects.requireNonNull(store, "store");
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(ids, "ids");
    Objects.requireNonNull(at, "at");
    Objects.requireNonNull(mayWrite, "mayWrite");
    Objects.requireNonNull(admit, "admit");
    Objects.requireNonNull(ready, "ready");
    return underSegmentLock(
        scope,
        () -> {
          var targets = supersededTargets(store, scope, ids);
          if (targets == null) {
            return Rederived.NONE;
          }
          return rederive(
              store, scope, targets, Set.of(), false, at.get(), writerId, mayWrite, admit, ready);
        });
  }

  /**
   * The replacements {@link #rederiveSuperseded} would admit for {@code ids} as the store stands
   * now, read without the lock and changing nothing (#656).
   */
  public static List<MemoryRecord> planSuperseded(
      MemoryStore store,
      MemoryScope scope,
      java.util.Collection<String> ids,
      Instant at,
      java.util.function.Predicate<MemoryRecord> mayWrite) {
    var targets = supersededTargets(store, scope, ids);
    return targets == null ? List.of() : planned(store, scope, targets, false, at, mayWrite);
  }

  private static Map<String, String> supersededTargets(
      MemoryStore store, MemoryScope scope, java.util.Collection<String> ids) {
    var closed = new ArrayList<String>();
    for (var id : ids) {
      store
          .get(scope, id)
          .filter(ClaimTrunk::notRemoved)
          .filter(record -> !current(record))
          .ifPresent(record -> closed.add(record.id()));
    }
    if (closed.isEmpty()) {
      return null;
    }
    var targets = new LinkedHashMap<String, String>();
    citing(
        store, scope, closed, targets, source -> "compacted claim " + source + " was superseded");
    return targets;
  }

  /** The records {@link #rederive} would admit for {@code targets}, changing nothing. */
  private static List<MemoryRecord> planned(
      MemoryStore store,
      MemoryScope scope,
      Map<String, String> targets,
      boolean removal,
      Instant at,
      java.util.function.Predicate<MemoryRecord> mayWrite) {
    var out = new ArrayList<MemoryRecord>();
    for (var plan : plans(store, scope, targets, at, mayWrite, new int[1]).values()) {
      if (removal || plan.leftOut().isEmpty()) {
        out.addAll(plan.records());
      }
    }
    return out;
  }

  /** Each target trunk still current, with its replacements as the store stands now. */
  private static LinkedHashMap<MemoryRecord, Replacements> plans(
      MemoryStore store,
      MemoryScope scope,
      Map<String, String> targets,
      Instant at,
      java.util.function.Predicate<MemoryRecord> mayWrite,
      int[] claimsRead) {
    var plans = new LinkedHashMap<MemoryRecord, Replacements>();
    for (var target : targets.keySet()) {
      var trunk = store.get(scope, target).filter(ClaimTrunk::current);
      if (trunk.isEmpty()) {
        continue; // retired by a re-derivation that ran first
      }
      plans.put(trunk.get(), replacements(store, trunk.get(), at, mayWrite, claimsRead));
    }
    return plans;
  }

  /**
   * One lock per segment for every re-derivation and rebuild (review of #645). A re-derivation runs
   * after the write that caused it, outside the store's lock; without this, two supersessions of
   * claims one trunk cites could each retire and rewrite it (two current trunks), or a trunk read
   * before c2 -> c3 committed could be written narrating c2 as current. Under the lock each trunk
   * is found through the index, and its claims read, only after the previous re-derivation has
   * written. It holds within one process, which is the store's one writer.
   *
   * <p>An entry lives only while a thread holds or waits for it (#656): each user is counted under
   * the map's per-key lock ({@link java.util.concurrent.ConcurrentHashMap#compute}) before it takes
   * the lock, and the entry is removed when the last one leaves, so the map holds the segments in
   * use rather than every segment the process ever touched. An entry with a user is never removed,
   * so every thread on a segment locks the same lock.
   */
  private static final java.util.concurrent.ConcurrentHashMap<String, SegmentLock> SEGMENT_LOCKS =
      new java.util.concurrent.ConcurrentHashMap<>();

  /** A segment's lock and how many threads hold or wait for it; both changed only under compute. */
  private static final class SegmentLock {
    final java.util.concurrent.locks.ReentrantLock lock =
        new java.util.concurrent.locks.ReentrantLock();
    int users;
  }

  /** The segments with a lock entry now, for tests. */
  static java.util.Set<String> lockedSegments() {
    return java.util.Set.copyOf(SEGMENT_LOCKS.keySet());
  }

  /**
   * Runs {@code work} holding the segment's trunk lock, the one every re-derivation holds (review
   * of #645): a rebuild ({@code POST /trunks}) runs under it, so a re-derivation beside it waits
   * for the rebuild's trunks and then re-derives those, rather than finding the trunks the rebuild
   * retired and the rebuild then writing a trunk over claims superseded meanwhile. Reentrant.
   */
  public static <T> T underSegmentLock(MemoryScope scope, java.util.function.Supplier<T> work) {
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(work, "work");
    var key = scope.segment().segmentKey();
    var entry =
        SEGMENT_LOCKS.compute(
            key,
            (k, held) -> {
              var lock = held == null ? new SegmentLock() : held;
              lock.users++;
              return lock;
            });
    try {
      entry.lock.lock();
      try {
        return work.get();
      } finally {
        entry.lock.unlock();
      }
    } finally {
      SEGMENT_LOCKS.computeIfPresent(key, (k, held) -> --held.users == 0 ? null : held);
    }
  }

  private static boolean current(MemoryRecord record) {
    return record.validity().isOpenValidity() && record.validity().isCurrentRecord();
  }

  /** Adds each current trunk citing one of {@code sources} to {@code targets}, with its cause. */
  private static void citing(
      MemoryStore store,
      MemoryScope scope,
      java.util.Collection<String> sources,
      Map<String, String> targets,
      java.util.function.Function<String, String> provenance) {
    for (var source : sources) {
      for (var derived : store.currentDerivedOf(scope, source)) {
        if (TRUNK_TYPE.equals(derived.typeId())) {
          targets.putIfAbsent(derived.id(), provenance.apply(source));
        }
      }
    }
  }

  private static boolean retire(
      MemoryStore store, MemoryRecord trunk, Instant at, String writerId, String provenance) {
    var from = trunk.validity().validFrom();
    var claim =
        com.integrallis.memory.api.temporal.InvalidationClaim.of(
                at.isBefore(from) ? from : at,
                com.integrallis.memory.api.temporal.InvalidationReason.SOURCE_RETIRED,
                writerId,
                at)
            .withProvenance(provenance);
    return store.invalidate(trunk.scope(), trunk.id(), claim);
  }

  /**
   * The current version a closed claim was superseded into, following {@link
   * MemoryStore#SUPERSEDED_BY_KEY} within the claim's segment and owning agent (another agent's
   * version is never pulled into a trunk over this one); empty when none is current or the chain
   * reaches a removed version.
   */
  private static java.util.Optional<MemoryRecord> currentSuccessorOf(
      MemoryStore store, MemoryRecord claim) {
    var seen = new java.util.HashSet<String>(List.of(claim.id()));
    var cursor = claim;
    while (!current(cursor)) {
      var next = cursor.metadata().get(MemoryStore.SUPERSEDED_BY_KEY);
      if (next == null || next.isBlank() || !seen.add(next)) {
        return java.util.Optional.empty();
      }
      var found = store.get(claim.scope(), next);
      if (found.isEmpty() || removed(found.get()) || !sameOwner(found.get(), claim)) {
        return java.util.Optional.empty();
      }
      cursor = found.get();
    }
    return cursor == claim ? java.util.Optional.empty() : java.util.Optional.of(cursor);
  }

  /**
   * Same segment and same owning agent (or none); a session the version was promoted from aside.
   */
  private static boolean sameOwner(MemoryRecord a, MemoryRecord b) {
    return a.scope().segment().equals(b.scope().segment())
        && a.scope().agentId().equals(b.scope().agentId());
  }

  private static int maxClaimsOf(MemoryRecord trunk) {
    try {
      return Integer.parseInt(
          trunk.metadata().getOrDefault(MAX_CLAIMS_KEY, String.valueOf(DEFAULT_MAX_CLAIMS)));
    } catch (NumberFormatException unreadable) {
      return DEFAULT_MAX_CLAIMS;
    }
  }

  /**
   * The trunks a re-derivation would write for {@code trunk} as the store stands now, one per
   * access group the caller may write, changing nothing (#656): its cited claims that were not
   * removed, and the current version each closed one was superseded into, within its claim limit.
   * For a rebuild that takes a deferred anchor under the lock, with {@code trunk} its candidate.
   */
  public static List<MemoryRecord> rederivedFrom(
      MemoryStore store,
      MemoryRecord trunk,
      Instant at,
      java.util.function.Predicate<MemoryRecord> mayWrite) {
    Objects.requireNonNull(store, "store");
    Objects.requireNonNull(trunk, "trunk");
    Objects.requireNonNull(at, "at");
    Objects.requireNonNull(mayWrite, "mayWrite");
    return replacements(store, trunk, at, mayWrite, new int[1]).records();
  }

  /**
   * A trunk's replacements, one per access group, and the lines for groups the caller may not
   * write.
   */
  private record Replacements(List<MemoryRecord> records, List<String> leftOut, int unreadable) {}

  private static Replacements replacements(
      MemoryStore store,
      MemoryRecord trunk,
      Instant at,
      java.util.function.Predicate<MemoryRecord> mayWrite,
      int[] claimsRead) {
    var scope = trunk.scope();
    var kept = new LinkedHashMap<String, MemoryRecord>();
    for (var source : com.integrallis.memory.api.model.Derivation.sourceIdsOf(trunk)) {
      claimsRead[0]++;
      store.get(scope, source).filter(ClaimTrunk::notRemoved).ifPresent(c -> kept.put(c.id(), c));
    }
    // The version each closed claim was superseded into, within the rebuild's claim limit.
    var limit = maxClaimsOf(trunk);
    for (var claim : List.copyOf(kept.values())) {
      if (kept.size() >= limit) {
        break;
      }
      currentSuccessorOf(store, claim).ifPresent(next -> kept.putIfAbsent(next.id(), next));
    }
    var records = new ArrayList<MemoryRecord>();
    var leftOut = new ArrayList<String>();
    var unreadable = 0;
    if (kept.isEmpty()) {
      return new Replacements(records, leftOut, unreadable);
    }
    var anchor = key(trunk.metadata().getOrDefault(ANCHOR_KEY, ""));
    // Partitioned by audience as a rebuild partitions them (review of #630, #633): one trunk per
    // group, each carrying that group's access (AccessPolicy.narrowest, #477, #451, #628).
    var byGroup =
        new LinkedHashMap<com.integrallis.memory.api.security.AccessPolicy, List<MemoryRecord>>();
    for (var claim : kept.values()) {
      byGroup
          .computeIfAbsent(
              com.integrallis.memory.api.security.AccessPolicy.group(
                  claim.access(), scope.scopeId()),
              group -> new ArrayList<>())
          .add(claim);
    }
    for (var group : byGroup.values()) {
      var access =
          com.integrallis.memory.api.security.AccessPolicy.narrowest(
              group.stream().map(MemoryRecord::access).toList(), scope.scopeId());
      if (access.admitsNoOne()) {
        unreadable++;
        continue;
      }
      var replacement =
          toRecord(
                  describe(anchor, group, at, claim -> shownEnd(store, claim)),
                  scope,
                  "trunk-" + java.util.UUID.randomUUID(),
                  at)
              .withAccess(access)
              .withMetadata(MAX_CLAIMS_KEY, String.valueOf(limit));
      if (!mayWrite.test(replacement)) {
        leftOut.add(
            "trunk "
                + trunk.id()
                + ": claims "
                + group.stream().map(MemoryRecord::id).toList()
                + " of access "
                + access
                + " got no replacement, since its admission would refuse it for the caller"
                + " (access, attachment, ownership or PII policy)");
        continue;
      }
      records.add(replacement);
    }
    return new Replacements(records, leftOut, unreadable);
  }

  /**
   * Re-derives each target trunk still current, under the segment's lock. For a removal every
   * target is retired first, whatever happens to its replacement, so no trunk keeps narrating what
   * was removed; groups the caller may not write get none. For a supersession nothing is retired
   * unless every group can be written, and the replacements are admitted before the trunk is
   * retired; one admitted before a later one failed is retired again, so the trunk stays the only
   * current one.
   */
  private static Rederived rederive(
      MemoryStore store,
      MemoryScope scope,
      Map<String, String> targets,
      Set<String> forEndTime,
      boolean removal,
      Instant at,
      String writerId,
      java.util.function.Predicate<MemoryRecord> mayWrite,
      java.util.function.Function<
              MemoryRecord, com.integrallis.memory.api.admission.AdmissionDecision>
          admit,
      java.util.function.Predicate<List<MemoryRecord>> ready) {
    var retired = new ArrayList<String>();
    var written = new ArrayList<String>();
    var leftOut = new ArrayList<String>();
    var notAdmitted = 0;
    var claimsRead = new int[1];
    // Every replacement is planned before anything changes (#656), so a caller whose preparation
    // is stale is told before a trunk is retired. Retiring one target never changes another's
    // replacements: they are read from the claims, never from other trunks.
    var plans = plans(store, scope, targets, at, mayWrite, claimsRead);
    var admitting = new ArrayList<MemoryRecord>();
    for (var plan : plans.values()) {
      if (removal || plan.leftOut().isEmpty()) {
        admitting.addAll(plan.records());
      }
    }
    if (!ready.test(List.copyOf(admitting))) {
      return Rederived.NOT_READY;
    }
    for (var entry : plans.entrySet()) {
      var trunk = entry.getKey();
      var plan = entry.getValue();
      if (removal && !retire(store, trunk, at, writerId, targets.get(trunk.id()))) {
        continue;
      }
      notAdmitted += plan.unreadable();
      leftOut.addAll(plan.leftOut());
      if (removal) {
        retired.add(trunk.id());
        notAdmitted += plan.leftOut().size();
        for (var replacement : plan.records()) {
          if (admit.apply(replacement)
              instanceof com.integrallis.memory.api.admission.AdmissionDecision.Admitted) {
            written.add(replacement.id());
          } else {
            notAdmitted++;
          }
        }
        continue;
      }
      if (!plan.leftOut().isEmpty()) {
        leftOut.add("trunk " + trunk.id() + " left current: the caller may not rewrite all of it");
        continue;
      }
      var mine = new ArrayList<String>();
      var uncovered = 0;
      var itself = false;
      try {
        for (var replacement : plan.records()) {
          var decision = admit.apply(replacement);
          if (decision instanceof com.integrallis.memory.api.admission.AdmissionDecision.Admitted) {
            mine.add(replacement.id());
          } else {
            notAdmitted++;
            // The replacement is this trunk itself (#656): a re-derivation that ran first already
            // wrote what this one would, so retiring it would leave its claims in no trunk.
            if (decision
                    instanceof
                    com.integrallis.memory.api.admission.AdmissionDecision.ExactDuplicate same
                && same.existingId().equals(trunk.id())) {
              itself = true;
            }
            // An exact duplicate is a current trunk that already narrates the group, so its claims
            // stay covered; any other answer (a refusal) leaves them in no trunk.
            if (!(decision
                instanceof com.integrallis.memory.api.admission.AdmissionDecision.ExactDuplicate)) {
              uncovered++;
            }
          }
        }
      } catch (RuntimeException failed) {
        unwind(store, scope, mine, trunk, at, writerId, "failed part way");
        throw failed;
      }
      if (uncovered > 0 || plan.records().isEmpty()) {
        // Retired only when every group stands in a current trunk: a refused group would leave
        // its claims in none, so the trunk stays current and what was written for it is retired.
        unwind(store, scope, mine, trunk, at, writerId, "left a group with no trunk");
        leftOut.add(
            "trunk "
                + trunk.id()
                + " left current: "
                + uncovered
                + " of its groups' replacements were not admitted");
        continue;
      }
      written.addAll(mine);
      if (itself) {
        continue;
      }
      if (retire(store, trunk, at, writerId, targets.get(trunk.id()))) {
        retired.add(trunk.id());
      }
    }
    var retiredForEndTime = (int) retired.stream().filter(forEndTime::contains).count();
    return new Rederived(retired, retiredForEndTime, written, notAdmitted, claimsRead[0], leftOut);
  }

  /** Retires the replacements {@code written} for {@code trunk}, which is left current. */
  private static void unwind(
      MemoryStore store,
      MemoryScope scope,
      List<String> written,
      MemoryRecord trunk,
      Instant at,
      String writerId,
      String why) {
    for (var id : written) {
      store
          .get(scope, id)
          .ifPresent(
              replacement ->
                  retire(
                      store,
                      replacement,
                      at,
                      writerId,
                      "re-derivation of trunk " + trunk.id() + " " + why));
    }
  }

  /**
   * A trunk as the record it is stored as: the narration as content; {@code derivedFrom}, anchor,
   * entity and predicate inventory, history, churn and trust as metadata; and {@code CONSOLIDATION}
   * as its write authority, since a trunk is this system's own derivation (#22). The one place a
   * rebuild and a re-derivation build the record.
   */
  public static MemoryRecord toRecord(Trunk trunk, MemoryScope scope, String id, Instant at) {
    Objects.requireNonNull(trunk, "trunk");
    var metadata = new LinkedHashMap<String, String>();
    metadata.put(
        com.integrallis.memory.api.model.Derivation.DERIVED_FROM_KEY,
        String.join(",", trunk.sourceIds()));
    metadata.put(ANCHOR_KEY, trunk.anchor());
    // Written for the audit trail and for a pre-filter that does not exist yet: the entities
    // filter still trims after retrieval, so these are not yet what makes a trunk findable. The
    // header line in the narrative is. Recorded so the distinction is not mistaken for a
    // measurement of the metadata.
    metadata.put(ENTITIES_KEY, String.join(",", trunk.entities()));
    metadata.put(PREDICATES_KEY, String.join(",", trunk.predicates()));
    metadata.put(HAS_HISTORY_KEY, String.valueOf(trunk.hasHistory()));
    metadata.put(CHURN_KEY, String.valueOf(trunk.churn()));
    metadata.put(TRUST_KEY, trunk.trust().declared());
    metadata.put(
        com.integrallis.memory.api.provenance.WriteAuthority.KEY,
        com.integrallis.memory.api.provenance.WriteAuthority.CONSOLIDATION.name());
    return MemoryRecord.create(id, scope, TRUNK_TYPE, trunk.narrative(), metadata, at);
  }

  /**
   * One entity's neighbourhood: the claims that belong to it, and their narration.
   *
   * @param anchor the entity this trunk is about, as a normalised key
   * @param claims every claim the trunk covers, current and superseded alike
   * @param narrative the compacted rendering — what retrieval returns instead of the claims
   * @param entities every entity the trunk mentions, so it is findable by any of them
   * @param predicates the relations it asserts
   * @param churn how many of its claims have been superseded
   * @param trust the weakest trust among the claims it compacted — a trunk cannot be believed more
   *     than the least believable thing inside it
   */
  public record Trunk(
      String anchor,
      List<MemoryRecord> claims,
      String narrative,
      List<String> entities,
      List<String> predicates,
      int churn,
      com.integrallis.memory.api.provenance.Trust trust) {

    public Trunk {
      Objects.requireNonNull(anchor, "anchor");
      Objects.requireNonNull(narrative, "narrative");
      claims = List.copyOf(claims);
      entities = List.copyOf(entities);
      predicates = List.copyOf(predicates);
      if (claims.isEmpty()) {
        throw new IllegalArgumentException("a trunk needs at least one claim");
      }
      if (churn < 0) {
        throw new IllegalArgumentException("churn cannot be negative: " + churn);
      }
      Objects.requireNonNull(trust, "trust");
    }

    /** Whether any value in this trunk has been replaced — the contested-neighbourhood signal. */
    public boolean hasHistory() {
      return churn > 0;
    }

    /** The ids this trunk was derived from, for the {@code derivedFrom} trail. */
    public List<String> sourceIds() {
      return claims.stream().map(MemoryRecord::id).toList();
    }
  }

  /**
   * Compacts a segment's claims into trunks, one per anchor entity.
   *
   * <p>Every claim lands in exactly one trunk. That is the whole difficulty: connected components
   * of a claim graph are typically one giant blob, because everything eventually links through some
   * shared entity, so "the neighbourhood" has to be bounded rather than discovered. Anchors are
   * taken in descending order of how many claims they carry, each takes the claims still unspoken
   * for within {@code maxHops} of itself up to {@code maxClaims}, and later anchors get what is
   * left. Busiest-first is what stops a trunk forming around some incidental entity and stranding
   * the entity the story is actually about.
   *
   * @param store the segment to read; claims are read whole, superseded ones included
   * @param scope which segment
   * @param maxHops how far from the anchor a claim may sit and still belong to its trunk
   * @param maxClaims the largest trunk to build, so one hub entity cannot swallow the corpus
   * @param asOf the instant "current" is judged against in the narration; removed claims are left
   *     out ({@link #notRemoved})
   */
  public static List<Trunk> compact(
      MemoryStore store, MemoryScope scope, int maxHops, int maxClaims, Instant asOf) {
    return compact(store, scope, TrunkStrategy.fixed(maxHops), maxHops, maxClaims, asOf);
  }

  /**
   * Compacts with a caller-chosen expansion strategy.
   *
   * @param strategy how deep to expand each anchor; see {@link TrunkStrategy} for why one fixed
   *     depth cannot serve every anchor and why no build-time strategy can serve every question
   */
  public static List<Trunk> compact(
      MemoryStore store,
      MemoryScope scope,
      TrunkStrategy strategy,
      int maxHops,
      int maxClaims,
      Instant asOf) {
    return compact(store, scope, strategy, maxHops, maxClaims, asOf, ClaimTrunk::notRemoved);
  }

  /**
   * Compacts only the claims {@code included} admits: the form a caller uses when a trunk will be
   * readable more widely than some of the segment's claims, so a trunk never narrates a claim its
   * readers may not see (#233). Nothing else is filtered: a caller that stores the trunks includes
   * {@link #notRemoved} in {@code included}, as the shorter overloads do.
   *
   * @param included which records may enter a trunk
   */
  public static List<Trunk> compact(
      MemoryStore store,
      MemoryScope scope,
      TrunkStrategy strategy,
      int maxHops,
      int maxClaims,
      Instant asOf,
      java.util.function.Predicate<MemoryRecord> included) {
    Objects.requireNonNull(strategy, "strategy");
    Objects.requireNonNull(store, "store");
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(asOf, "asOf");
    Objects.requireNonNull(included, "included");
    if (maxHops < 1) {
      throw new IllegalArgumentException("maxHops must be positive: " + maxHops);
    }
    if (maxClaims < 1) {
      throw new IllegalArgumentException("maxClaims must be positive: " + maxClaims);
    }

    // Claims are gathered without a validity filter. A trunk's job is to carry the history, so
    // reading only what is valid now would leave nothing to narrate an interval from.
    var bySubject = new LinkedHashMap<String, List<MemoryRecord>>();
    var edges = new LinkedHashMap<String, Set<String>>();
    for (var record : store.records(scope)) {
      if (!included.test(record)) {
        continue;
      }
      var subject = record.metadata().get(ClaimGraph.SUBJECT_KEY);
      var predicate = record.metadata().get(ClaimGraph.PREDICATE_KEY);
      var object = record.metadata().get(ClaimGraph.OBJECT_KEY);
      if (subject == null || predicate == null || object == null || object.isBlank()) {
        continue; // not a claim: a memory without claim shape is still a memory
      }
      var from = key(subject);
      bySubject.computeIfAbsent(from, k -> new ArrayList<>()).add(record);
      edges.computeIfAbsent(from, k -> new LinkedHashSet<>()).add(key(object));
    }
    if (bySubject.isEmpty()) {
      return List.of();
    }

    var anchors = new ArrayList<>(bySubject.keySet());
    anchors.sort(
        Comparator.comparingInt((String anchor) -> bySubject.get(anchor).size())
            .reversed()
            .thenComparing(Comparator.naturalOrder()));

    var trunks = new ArrayList<Trunk>();
    for (var anchor : anchors) {
      // The strategy sees how much lies within each depth and picks one. Counting is cheap
      // because the neighbourhood walk is the same walk the expansion below performs.
      var depth =
          strategy.depthFor(
              anchor,
              hops -> {
                var total = 0;
                for (var entity : neighbourhood(anchor, edges, hops)) {
                  total += bySubject.getOrDefault(entity, List.of()).size();
                }
                return total;
              },
              maxHops);
      var claims = new ArrayList<MemoryRecord>();
      var taken = new LinkedHashSet<String>();
      for (var entity : neighbourhood(anchor, edges, depth)) {
        if (claims.size() >= maxClaims) {
          break;
        }
        for (var claim : bySubject.getOrDefault(entity, List.of())) {
          if (claims.size() >= maxClaims) {
            break;
          }
          // Within one trunk a claim appears once; across trunks it may appear many times.
          if (taken.add(claim.id())) {
            claims.add(claim);
          }
        }
      }
      if (!claims.isEmpty()) {
        trunks.add(describe(anchor, claims, asOf, claim -> shownEnd(store, claim)));
      }
    }
    return List.copyOf(trunks);
  }

  /**
   * Builds the trunk and the inventory a reader navigates it by. Churn counts the closed claims
   * narrated with an end time: one whose only closer was removed shows none, and counting it would
   * show that something replaced it (#267).
   */
  private static Trunk describe(
      String anchor,
      List<MemoryRecord> claims,
      Instant asOf,
      java.util.function.Function<MemoryRecord, java.util.Optional<Instant>> ends) {
    var entities = new LinkedHashSet<String>();
    var predicates = new LinkedHashSet<String>();
    var churn = 0;
    var trust = com.integrallis.memory.api.provenance.Trust.AUTHORITATIVE;
    for (var claim : claims) {
      trust = trust.and(com.integrallis.memory.api.provenance.Trust.of(claim.metadata()));
      entities.add(key(claim.metadata().get(ClaimGraph.SUBJECT_KEY)));
      entities.add(key(claim.metadata().get(ClaimGraph.OBJECT_KEY)));
      predicates.add(claim.metadata().get(ClaimGraph.PREDICATE_KEY));
      if (!claim.validity().isValidAt(asOf) && ends.apply(claim).isPresent()) {
        churn++;
      }
    }
    return new Trunk(
        anchor,
        claims,
        narrate(anchor, claims, asOf, ends),
        List.copyOf(entities),
        List.copyOf(predicates),
        churn,
        trust);
  }

  /** The entities within {@code maxHops} of the anchor, the anchor first. */
  private static Set<String> neighbourhood(
      String anchor, Map<String, Set<String>> edges, int maxHops) {
    var reached = new LinkedHashSet<String>();
    reached.add(anchor);
    var frontier = List.of(anchor);
    for (var hop = 0; hop < maxHops; hop++) {
      var next = new ArrayList<String>();
      for (var entity : frontier) {
        for (var neighbour : edges.getOrDefault(entity, Set.of())) {
          if (reached.add(neighbour)) {
            next.add(neighbour);
          }
        }
      }
      if (next.isEmpty()) {
        break;
      }
      frontier = next;
    }
    return reached;
  }

  /**
   * Renders any set of claims the way a trunk renders its own — entity named once, grouped by
   * property, values inline with their intervals.
   *
   * <p>Public because the rendering turned out to be the part that pays. Measured 2026-09-06: at
   * equal depth a trunk and a walk retrieve the same claims (E49), so a trunk is not a retrieval
   * strategy; but narrating those claims instead of listing them as standalone records costs <b>33%
   * fewer tokens</b> for identical content (E50). So the walk keeps its budget and its
   * query-derived depth, and hands what it found to this.
   *
   * @param store where the claims live, read to date a closed claim by {@link #shownEnd}
   */
  public static String narrateClaims(
      MemoryStore store, String anchor, List<MemoryRecord> claims, Instant asOf) {
    Objects.requireNonNull(store, "store");
    Objects.requireNonNull(anchor, "anchor");
    Objects.requireNonNull(claims, "claims");
    Objects.requireNonNull(asOf, "asOf");
    return claims.isEmpty()
        ? ""
        : narrate(key(anchor), List.copyOf(claims), asOf, claim -> shownEnd(store, claim));
  }

  /**
   * Renders a trunk: one line per property, values in the order they were believed.
   *
   * <p>A property whose value changed reads as a history rather than as a contradiction, which is
   * the point — a retriever handing a model two claims that disagree has given it a puzzle, while
   * one line saying which held when has given it an answer.
   *
   * <p>A closed claim reads {@code [until t]} with the end {@code ends} gives it, or {@code [not
   * current]} when it gives none: a claim whose replacement was removed stays closed, and neither
   * the replacement nor when it took over is shown (#267).
   */
  private static String narrate(
      String anchor,
      List<MemoryRecord> claims,
      Instant asOf,
      java.util.function.Function<MemoryRecord, java.util.Optional<Instant>> ends) {
    // Grouped by the pair that identifies a claim, so a changed value lines up as a sequence.
    var byProperty = new LinkedHashMap<String, List<MemoryRecord>>();
    for (var claim : claims) {
      var subject = key(claim.metadata().get(ClaimGraph.SUBJECT_KEY));
      var predicate = claim.metadata().get(ClaimGraph.PREDICATE_KEY);
      byProperty.computeIfAbsent(subject + " | " + predicate, k -> new ArrayList<>()).add(claim);
    }

    // A header line naming everything the trunk covers, before the narration itself.
    //
    // Without it the inventory would be inert: BM25 indexes the content and the embedding is of
    // the content, so metadata nothing reads guides nothing. It also closes a real gap in what the
    // embedding is asked to do — "where did the spouse of Igor die" has to match a bulleted
    // history, and the far entity it needs may appear only as a value halfway down. Putting the
    // entities and relations in the first line gives both the lexical and the vector channel
    // something question-shaped to bite on.
    var out = new StringBuilder(readable(anchor));
    var mentioned = new LinkedHashSet<String>();
    var relations = new LinkedHashSet<String>();
    for (var claim : claims) {
      relations.add(claim.metadata().get(ClaimGraph.PREDICATE_KEY));
      var object = claim.metadata().get(ClaimGraph.OBJECT_KEY);
      if (object != null && !object.isBlank()) {
        mentioned.add(object);
      }
      var subject = key(claim.metadata().get(ClaimGraph.SUBJECT_KEY));
      if (!subject.equals(anchor)) {
        mentioned.add(readable(subject));
      }
    }
    if (!relations.isEmpty()) {
      out.append(" — ").append(String.join(", ", relations));
    }
    if (!mentioned.isEmpty()) {
      out.append("; mentions ").append(String.join(", ", mentioned));
    }
    out.append('\n');
    for (var property : byProperty.entrySet()) {
      var history = new ArrayList<>(property.getValue());
      history.sort(Comparator.comparing(claim -> claim.validity().validFrom()));
      var subject = property.getKey().substring(0, property.getKey().indexOf(" | "));
      var predicate = property.getKey().substring(property.getKey().indexOf(" | ") + 3);

      out.append("  ");
      if (!subject.equals(anchor)) {
        out.append(readable(subject)).append(' '); // a claim reached by a hop names its own subject
      }
      out.append(predicate).append(": ");
      for (var index = 0; index < history.size(); index++) {
        var claim = history.get(index);
        if (index > 0) {
          out.append(", then ");
        }
        out.append(claim.metadata().get(ClaimGraph.OBJECT_KEY));
        var validity = claim.validity();
        if (validity.isValidAt(asOf)) {
          out.append(" [current]");
        } else {
          var end = ends.apply(claim);
          if (end.isPresent()) {
            out.append(" [until ").append(day(end.get())).append(']');
          } else {
            out.append(" [not current]");
          }
        }
      }
      out.append('\n');
    }
    return out.toString().stripTrailing();
  }

  /** Entity keys are hyphenated for matching; a narration is read by a model, so undo that. */
  private static String readable(String entity) {
    return entity.replace('-', ' ');
  }

  private static String day(Instant instant) {
    return instant.truncatedTo(ChronoUnit.SECONDS).toString();
  }

  private static String key(String entity) {
    return entity == null ? "" : entity.trim().toLowerCase(java.util.Locale.ROOT).replace(' ', '-');
  }
}
