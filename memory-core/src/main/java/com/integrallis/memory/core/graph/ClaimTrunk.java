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
   * Retires every current trunk of the segment whose {@code derivedFrom} names one of {@code
   * removedIds}, under a {@code SOURCE_RETIRED} claim (E127), whatever the store's derived-source
   * policy; nothing is deleted. Found through the source-to-derived index, not a scan. Returns the
   * ids retired, in the order found.
   */
  public static List<String> retireCiting(
      MemoryStore store,
      MemoryScope scope,
      java.util.Collection<String> removedIds,
      Instant at,
      String writerId) {
    return retireCiting(
        store,
        scope,
        removedIds,
        at,
        writerId,
        source -> "compacted claim " + source + " was removed");
  }

  private static List<String> retireCiting(
      MemoryStore store,
      MemoryScope scope,
      java.util.Collection<String> sourceIds,
      Instant at,
      String writerId,
      java.util.function.Function<String, String> provenance) {
    Objects.requireNonNull(store, "store");
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(at, "at");
    var retired = new LinkedHashSet<String>();
    for (var source : sourceIds) {
      for (var derived : store.currentDerivedOf(scope, source)) {
        if (!TRUNK_TYPE.equals(derived.typeId()) || retired.contains(derived.id())) {
          continue;
        }
        var from = derived.validity().validFrom();
        var claim =
            com.integrallis.memory.api.temporal.InvalidationClaim.of(
                    at.isBefore(from) ? from : at,
                    com.integrallis.memory.api.temporal.InvalidationReason.SOURCE_RETIRED,
                    writerId,
                    at)
                .withProvenance(provenance.apply(source));
        if (store.invalidate(derived.scope(), derived.id(), claim)) {
          retired.add(derived.id());
        }
      }
    }
    return List.copyOf(retired);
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
   * {@code derivedFrom} names one is retired ({@link #retireCiting}), and then written again under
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
   * @param at when the removal happened: the retirement's time and the narration's "now"
   * @param writerId who the retirement claims name
   * @param mayWrite whether the caller may write a re-derived trunk; one it may not is left out and
   *     counted as not admitted (review 2 of #630)
   * @param admit how a re-derived trunk is stored (the facade's secured admission)
   */
  public static Rederived rederiveCiting(
      MemoryStore store,
      MemoryScope scope,
      java.util.Collection<String> ids,
      Instant at,
      String writerId,
      java.util.function.Predicate<MemoryRecord> mayWrite,
      java.util.function.Function<
              MemoryRecord, com.integrallis.memory.api.admission.AdmissionDecision>
          admit) {
    Objects.requireNonNull(store, "store");
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(ids, "ids");
    Objects.requireNonNull(at, "at");
    Objects.requireNonNull(admit, "admit");
    Objects.requireNonNull(mayWrite, "mayWrite");
    var removedIds = new ArrayList<String>();
    for (var id : ids) {
      store.get(scope, id).filter(ClaimTrunk::removed).ifPresent(r -> removedIds.add(r.id()));
    }
    if (removedIds.isEmpty()) {
      return Rederived.NONE;
    }
    var retired = new ArrayList<>(retireCiting(store, scope, removedIds, at, writerId));
    var undated = new LinkedHashSet<String>();
    for (var id : removedIds) {
      for (var closed : closedBy(store, store.get(scope, id).orElseThrow())) {
        undated.add(closed.id());
      }
    }
    var forEndTime =
        retireCiting(
            store,
            scope,
            undated,
            at,
            writerId,
            source -> "compacted claim " + source + " lost the end time a removed claim gave it");
    retired.addAll(forEndTime);
    var written = new ArrayList<String>();
    var leftOut = new ArrayList<String>();
    var notAdmitted = 0;
    var claimsRead = 0;
    for (var trunkId : retired) {
      var trunk = store.get(scope, trunkId).orElseThrow();
      var kept = new ArrayList<MemoryRecord>();
      for (var source : com.integrallis.memory.api.model.Derivation.sourceIdsOf(trunk)) {
        claimsRead++;
        store.get(scope, source).filter(ClaimTrunk::notRemoved).ifPresent(kept::add);
      }
      if (kept.isEmpty()) {
        continue;
      }
      var anchor = key(trunk.metadata().getOrDefault(ANCHOR_KEY, ""));
      // The re-derived trunk restates the claims it keeps, partitioned by access as a rebuild
      // partitions them (review of #630): one trunk per group, each carrying that group's access
      // (AccessPolicy.narrowest, #477, #451, #628).
      var byGroup =
          new LinkedHashMap<com.integrallis.memory.api.security.AccessPolicy, List<MemoryRecord>>();
      for (var claim : kept) {
        byGroup
            .computeIfAbsent(
                // By audience (#633), as a rebuild groups them.
                com.integrallis.memory.api.security.AccessPolicy.group(
                    claim.access(), trunk.scope().scopeId()),
                group -> new ArrayList<>())
            .add(claim);
      }
      for (var entry : byGroup.entrySet()) {
        var group = entry.getValue();
        var access =
            com.integrallis.memory.api.security.AccessPolicy.narrowest(
                group.stream().map(MemoryRecord::access).toList(), trunk.scope().scopeId());
        if (access.admitsNoOne()) {
          // A group no one can read: counted as not admitted, as a refused replacement is.
          notAdmitted++;
          continue;
        }
        var replacement =
            toRecord(
                    describe(anchor, group, at, claim -> shownEnd(store, claim)),
                    trunk.scope(),
                    "trunk-" + java.util.UUID.randomUUID(),
                    at)
                .withAccess(access);
        if (!mayWrite.test(replacement)) {
          leftOut.add(
              "trunk "
                  + trunkId
                  + ": claims "
                  + group.stream().map(MemoryRecord::id).toList()
                  + " of access "
                  + access
                  + " got no replacement, since its admission would refuse it for the caller"
                  + " (access, attachment, ownership or PII policy)");
          // A group the caller may not write (a trunk from before #630 over its claims and
          // another owner's): left out, counted as not admitted, never refused part way. The
          // trunk citing the removed claim is still retired, since it restates what was removed.
          notAdmitted++;
          continue;
        }
        if (admit.apply(replacement)
            instanceof com.integrallis.memory.api.admission.AdmissionDecision.Admitted) {
          written.add(replacement.id());
        } else {
          notAdmitted++;
        }
      }
    }
    return new Rederived(retired, forEndTime.size(), written, notAdmitted, claimsRead, leftOut);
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
