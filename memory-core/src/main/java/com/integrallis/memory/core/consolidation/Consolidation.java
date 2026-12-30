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
package com.integrallis.memory.core.consolidation;

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.core.MemoryStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The consolidation tier: long-range understanding built incrementally as memories, not searched
 * for after the fact.
 *
 * <p>Top-k retrieval cannot answer "what is this whole story about" — no k chunks of a novel are
 * its plot. What can answer it is a hierarchy constructed while the material streams in: every
 * {@code sectionSize} source memories condense into a section summary; every {@code arcSize}
 * section summaries condense into an arc summary; and a single global summary is re-derived from
 * the arcs whenever they change, its previous revision retiring under a SUPERSEDED claim — so the
 * global understanding is versioned, time-travelable, and never overwritten.
 *
 * <p>The hierarchy is kept per access group (owner decision on #630): a section condenses only
 * sources that share one access policy, an arc only sections of one group, and each group has its
 * own global. A summary restates its sources, so it is readable only by whoever could read every
 * one of them ({@link com.integrallis.memory.api.security.AccessPolicy#narrowest}, #628); one
 * owner-private record among a segment's records would otherwise make every level above it readable
 * by no one. Within a group, the section size, the order ({@link Order}, #282) and the session rule
 * apply as before.
 *
 * <p>Every derived record names its sources in {@code derivedFrom} metadata (CSV of memory ids).
 * That derivation trail is what makes the tier auditable ("which chunks say this?"), and it is the
 * hook a verifying pipeline attaches to: a summary that cites its sources can be checked against
 * them, sentence by sentence. Erasure's derivation-closure obligation also hangs off it.
 *
 * <p>Tier state is serialized: sources arrive from concurrent store workers, and an unsynchronized
 * pending list would silently drop or duplicate ids in derivation trails — found in review while a
 * parallel harness was mid-run. Serializing here also means at most one summarizer call is in
 * flight per tier, which is the correct budget posture as well as the correct ordering one.
 *
 * <p>An erasure never waits for that serialization (#317): {@link #erase} takes no tier lock, so it
 * returns while a summarizer call is in flight. A derivation captures the segment's erasure epoch
 * before it reads its sources and its write is refused if an erasure ran since; the tier's state is
 * then rebuilt from the store before the next derivation. A derivation the tier runs on its own (an
 * admission or a retirement handed to it, {@link #onAdmission}, {@link #onSourceStored}, {@link
 * #onSourcesRetired}) is dropped quietly when refused, counted ({@link
 * #derivationsDroppedByErasure}), so the write or delete that offered it still succeeds; {@link
 * #flush}, which a caller asks for, propagates the refusal.
 *
 * <p>The summary types are registered by {@link ConsolidationMemoryTypes} (timeless; retirement
 * happens by supersession, not decay). Summaries are admitted through the normal pipeline like any
 * other memory — deduplicated, embedded, secured by the caller's own arrangements.
 */
public final class Consolidation {

  public static final String SECTION_TYPE = "summary.section";
  public static final String ARC_TYPE = "summary.arc";
  public static final String GLOBAL_TYPE = "summary.global";

  /**
   * Metadata key holding the CSV of source memory ids a derived record was built from.
   *
   * <p>An alias for {@link com.integrallis.memory.api.model.Derivation#DERIVED_FROM_KEY}; see the
   * note on {@code Compaction.DERIVED_FROM_KEY}. One literal, several names.
   */
  public static final String DERIVED_FROM_KEY =
      com.integrallis.memory.api.model.Derivation.DERIVED_FROM_KEY;

  /** Metadata key holding the tier level: 1 = section, 2 = arc, 3 = global. */
  public static final String LEVEL_KEY = "summaryLevel";

  private static final String SECTION_INSTRUCTION =
      "Summarize these passages faithfully in 200-300 words. Keep every named character and"
          + " concrete event; never invent names or events not present in the passages.";
  private static final String ARC_INSTRUCTION =
      "Condense these section summaries into a 300-400 word account of this stretch of the story:"
          + " who did what, and what changed. Keep exact character names; never invent.";
  private static final String GLOBAL_INSTRUCTION =
      "Write an account of the whole story so far from these summaries, at most 700 words: plot"
          + " and characters, in order, with exact names. Never invent events or names.";

  private static final String COMPRESS_INSTRUCTION =
      "Compress this summary to at most 600 words. Keep every character name and every major"
          + " event; drop only elaboration.";

  /**
   * The minimal store surface the tier needs, so it runs equally over the raw engine (library
   * assembly) or a secured facade with a service principal (server assembly). Implementations own
   * embedding: a summary handed to {@link #admit} arrives as text, and how it becomes a vector is
   * the backend's business.
   */
  public interface Backend {
    java.util.Optional<MemoryRecord> get(String id);

    /**
     * The segment's erasure epoch now (#317, #340): a derivation captures it before it reads its
     * sources and hands it to {@link #admit}.
     */
    long erasureEpoch();

    /**
     * Stores the record and answers with the id that now holds the content — the candidate's own,
     * or an existing record's when the content already lives there. "Already stored" is success.
     *
     * @param readEpoch {@link #erasureEpoch()} as captured before the summary's sources were read;
     *     the write is refused ({@code MemoryStore.StaleErasureEpochException}) if the segment was
     *     erased since, so a summary never restates what an erasure removed
     */
    String admit(MemoryRecord record, long readEpoch);

    void invalidate(String id, InvalidationClaim claim);

    /**
     * Every record of the tier's segment, retired ones included. A tier is rebuilt from these when
     * it is constructed (#228): the derivation trail says which global and arcs are current and
     * which sources and sections no summary has condensed yet.
     */
    List<MemoryRecord> records();

    /**
     * Whether any record or permanent erasure tombstone in the tier's segment holds {@code id},
     * whoever owns it. Checked before a new summary takes an id, under the system's own view of the
     * segment, never as a principal a read can be refused to: another agent's summary holding the
     * id is a reason to pick another id, not a failure (review of #477). A backend supporting
     * selected erasure must also check its permanently reserved IDs. The default checks only live
     * and historical records through {@link #get}.
     */
    default boolean idTaken(String id) {
      return get(id).isPresent();
    }
  }

  /**
   * The order sources are cut into sections (#282, ledger C14). {@link #ARRIVAL}, the default, cuts
   * a section every {@code sectionSize} arrivals, as the tier always has. The other two hold a
   * reorder window of {@code sectionSize x arcSize} sources: when the window is full it is sorted
   * by event time ({@code validity().validFrom()}, ties by arrival) and the earliest sources become
   * a section, so a section's sources lie close together in time even when they arrive out of date
   * order; {@link #flush} cuts whatever waits the same way. {@link #SESSION} also keeps a section
   * inside one session: the section takes, from the window's head, up to {@code sectionSize}
   * sources of the head's session ({@code scope().sessionId()}, else the {@code sessionId} metadata
   * the REST write path sets; a source with neither belongs to one "no session" group). The cost of
   * both: up to {@code sectionSize x arcSize - 1} sources wait unsummarised instead of {@code
   * sectionSize - 1}, and a source arriving after a later-dated section was cut cannot be placed
   * before it. Unmeasured beyond the deterministic leg of C14; arrival stays the default. {@link
   * #rebuildPending} cuts what waits the same way under these two orders (review of #602).
   */
  public enum Order {
    ARRIVAL,
    EVENT_TIME,
    SESSION;

    /** The name a configuration uses: {@code arrival}, {@code event-time} or {@code session}. */
    public String configName() {
      return name().toLowerCase(java.util.Locale.ROOT).replace('_', '-');
    }

    /** The order a configuration names; an unknown name is refused, never read as arrival. */
    public static Order parse(String name) {
      Objects.requireNonNull(name, "name");
      for (var order : values()) {
        if (order.configName().equals(name.trim())) {
          return order;
        }
      }
      throw new IllegalArgumentException(
          "unknown consolidation order '" + name + "'; expected arrival, event-time or session");
    }
  }

  /** The metadata key a source's session is read from when its scope names none (#282). */
  public static final String SESSION_ID_KEY = "sessionId";

  private volatile Order order = Order.ARRIVAL;

  private final Backend backend;
  private final Summarizer summarizer;
  private final MemoryScope scope;
  private final int sectionSize;
  private final int arcSize;
  private final String writerId;

  /**
   * The id namespace of this tier's summaries: {@code sum-} for a tier over a whole segment, as
   * before, and {@code sum-<agent>-} for a tier over one agent's records (review of #477). Agent
   * names are sanitized, so a prefix can collide: allocation skips stored ids and ownership also
   * checks the full agent identity.
   */
  private final String idPrefix;

  /** The ids this tier mints ({@link #owns}). */
  private final java.util.regex.Pattern ownIds;

  /**
   * One access group's chain (owner decision on #630): the sources waiting for a section, the
   * sections waiting for an arc, the arcs, and the global over them. The tier condenses only
   * records that share one access policy, at every level, as compaction folds do after #627, so a
   * single owner-private record never meets the segment's records in a summary no one can read
   * (#628), and each group's summaries stay readable by whoever reads that group.
   */
  private static final class Lane {
    final com.integrallis.memory.api.security.AccessPolicy access;
    final List<String> pendingSources = new ArrayList<>();
    final List<String> pendingSections = new ArrayList<>();
    final List<String> arcIds = new ArrayList<>();
    String globalId;

    Lane(com.integrallis.memory.api.security.AccessPolicy access) {
      this.access = access;
    }
  }

  /** The access groups in the order the tier first met them. */
  private final Map<com.integrallis.memory.api.security.AccessPolicy, Lane> lanes =
      new LinkedHashMap<>();

  /** The lane of each section, arc and global the tier holds. */
  private final Map<String, Lane> laneOf = new java.util.HashMap<>();

  /**
   * The current section that condensed each source, and the current arc over each section: what a
   * retirement looks up (#276). Scanning every section's derivation trail per correction cost two
   * store reads per section, which on MemoryAgentBench's 262k context (2,300 sections, 5,300
   * corrections) did not finish in an hour.
   */
  private final Map<String, String> sectionOfSource = new java.util.HashMap<>();

  private final Map<String, String> arcOfSection = new java.util.HashMap<>();
  private int sectionCount;
  private int arcCount;

  private static final System.Logger LOG = System.getLogger(Consolidation.class.getName());

  /** Serializes derivations; {@link #erase} never takes it (#317). */
  private final java.util.concurrent.locks.ReentrantLock lock =
      new java.util.concurrent.locks.ReentrantLock();

  /** Set by an erasure: the tier's state is rebuilt from the store before it is used again. */
  private volatile boolean resetPending;

  private final java.util.concurrent.atomic.AtomicLong droppedByErasure =
      new java.util.concurrent.atomic.AtomicLong();

  /** Runs {@code body} holding the tier's lock, rebuilding the state an erasure invalidated. */
  private <T> T locked(java.util.function.Supplier<T> body) {
    lock.lock();
    try {
      if (resetPending && lock.getHoldCount() == 1) {
        reset();
      }
      return body.get();
    } catch (com.integrallis.memory.core.MemoryStore.StaleErasureEpochException
        | com.integrallis.memory.core.MemoryStore.SelectedSourceErasedException erased) {
      // Whatever the derivation changed in the tier's state is no longer true of the store.
      resetPending = true;
      throw erased;
    } finally {
      try {
        if (resetPending && lock.getHoldCount() == 1) {
          reset();
        }
      } finally {
        lock.unlock();
      }
    }
  }

  /**
   * A derivation the tier runs on its own behalf: refused by an erasure (#317, #340), it is
   * dropped, counted and logged at DEBUG, and the caller whose write offered it is not failed.
   */
  private List<String> background(java.util.function.Supplier<List<String>> body) {
    return locked(
        () -> {
          try {
            return body.get();
          } catch (com.integrallis.memory.core.MemoryStore.StaleErasureEpochException
              | com.integrallis.memory.core.MemoryStore.SelectedSourceErasedException erased) {
            resetPending = true;
            droppedByErasure.incrementAndGet();
            LOG.log(
                System.Logger.Level.DEBUG,
                "consolidation of {0} dropped: the segment was erased while it ran ({1})",
                scope.segmentKey(),
                erased.getMessage());
            return List.of();
          }
        });
  }

  /**
   * Drops the tier's state and reads it back from the store now (#317): for a host that registers
   * the tier where erasures reach it only after it was built, so an erasure in between is not
   * missed.
   */
  public void resync() {
    resetPending = true;
    locked(() -> null);
  }

  /** How many tier derivations an erasure refused and the tier dropped (#317). */
  public long derivationsDroppedByErasure() {
    return droppedByErasure.get();
  }

  /** Drops the tier's state and reads it back from the store. Called holding the lock. */
  private void reset() {
    resetPending = false;
    lanes.clear();
    laneOf.clear();
    sectionOfSource.clear();
    arcOfSection.clear();
    sectionCount = 0;
    arcCount = 0;
    // Read back from the store as a new tier would: nothing after a completed erasure, and the
    // segment as it still stands if the erasure failed part way.
    rebuildFromStore();
  }

  public Consolidation(
      Backend backend,
      Summarizer summarizer,
      MemoryScope scope,
      int sectionSize,
      int arcSize,
      String writerId) {
    this.backend = Objects.requireNonNull(backend, "backend");
    this.summarizer = Objects.requireNonNull(summarizer, "summarizer");
    this.scope = Objects.requireNonNull(scope, "scope");
    if (sectionSize < 2 || arcSize < 2) {
      throw new IllegalArgumentException("sectionSize and arcSize must be at least 2");
    }
    this.sectionSize = sectionSize;
    this.arcSize = arcSize;
    this.writerId = Objects.requireNonNull(writerId, "writerId");
    this.idPrefix =
        scope
            .agentId()
            .map(agent -> "sum-" + agent.replaceAll("[^A-Za-z0-9_.-]", "_") + "-")
            .orElse("sum-");
    this.ownIds =
        java.util.regex.Pattern.compile(
            java.util.regex.Pattern.quote(idPrefix) + "(?:s\\d+|a\\d+|g\\d+-\\d+)(?:r\\d+)?");
    rebuildFromStore();
  }

  /**
   * Restores the tier's progress from the derivation trail (#228). Tiers are built lazily per
   * segment, so after a restart a tier starts over a store that already holds its summaries;
   * without this it forgot the current global (and derived a second one beside it) and every source
   * and section pending at shutdown.
   *
   * <ul>
   *   <li>The global is the current {@code summary.global}: the newest when, from before this fix,
   *       there are several.
   *   <li>The arcs are every {@code summary.arc}, in the order the global names them, then any it
   *       does not name.
   *   <li>The pending sections are the {@code summary.section} records no arc names.
   *   <li>The pending sources are the other records no section names. On a store that held memories
   *       before consolidation was switched on, those memories are pending as well.
   * </ul>
   *
   * <p>Only current records count (#276): a source a correction superseded is never pending again,
   * and a summary re-derived without it is not restored beside its replacement.
   */
  private void rebuildFromStore() {
    var records = new ArrayList<>(backend.records());
    records.sort(IN_ORDER);
    var allSections = new ArrayList<MemoryRecord>();
    var allArcs = new ArrayList<MemoryRecord>();
    var allGlobals = new ArrayList<MemoryRecord>();
    var sources = new ArrayList<MemoryRecord>();
    for (var record : records) {
      if (!isCurrent(record)) {
        continue;
      }
      switch (record.typeId()) {
        case SECTION_TYPE -> allSections.add(record);
        case ARC_TYPE -> allArcs.add(record);
        case GLOBAL_TYPE -> allGlobals.add(record);
        default -> {
          if (!record.typeId().startsWith("summary.")) {
            sources.add(record);
          }
        }
      }
    }
    // Each summary is filed under its sources' access group (#630), worked out from what it
    // condenses, never from the access it was written with: that may be narrower (a summary whose
    // own text raised its sensitivity), or, from a tier before #630, wider. A summary whose
    // sources span groups, or whose access is wider than they share, is swept: retired, and what
    // it held condensed again within its own groups (review 2 of #630).
    var keyOf = new java.util.HashMap<String, com.integrallis.memory.api.security.AccessPolicy>();
    var swept = new ArrayList<MemoryRecord>();
    var byId = new java.util.HashMap<String, MemoryRecord>();
    records.forEach(record -> byId.put(record.id(), record));
    var leafGroups =
        new java.util.HashMap<
            String, java.util.Set<com.integrallis.memory.api.security.AccessPolicy>>();
    // Every summary in the segment is judged, whoever wrote it (review of #646): one wider than its
    // sources is a leak whichever tier holds it, and with agent privacy turned off, or over ids
    // from before #477, no running tier owns it. Of those that pass, only this tier's own are
    // filed in its lanes (#633): another tier's summary over the same segment (a library host may
    // run several with no agent privacy) is left to that tier, never superseded here, and what its
    // sections condense is not pending here.
    var keptSections = keep(allSections, keyOf, swept, byId, leafGroups);
    var keptArcs = keep(allArcs, keyOf, swept, byId, leafGroups);
    var keptGlobals = keep(allGlobals, keyOf, swept, byId, leafGroups);
    sweep(swept, records);
    var sections = new ArrayList<MemoryRecord>();
    var foreignSections = new ArrayList<MemoryRecord>();
    keptSections.forEach(section -> (owns(section) ? sections : foreignSections).add(section));
    var arcs = new ArrayList<>(keptArcs.stream().filter(this::owns).toList());
    var globals = new ArrayList<>(keptGlobals.stream().filter(this::owns).toList());
    // A swept summary's sources are pending again, whoever wrote it: only kept sections count.
    var condensedSources = namedBy(sections);
    condensedSources.addAll(namedBy(foreignSections));
    for (var source : sources) {
      if (!condensedSources.contains(source.id())) {
        laneFor(source).pendingSources.add(source.id());
      }
    }
    var arcedSections = namedBy(arcs);
    for (var section : sections) {
      var lane = lane(keyOf.get(section.id()));
      laneOf.put(section.id(), lane);
      if (!arcedSections.contains(section.id())) {
        lane.pendingSections.add(section.id());
      }
    }
    // Each lane's global is its newest current one (records are in order, so the last wins).
    var globalOf = new LinkedHashMap<Lane, MemoryRecord>();
    for (var global : globals) {
      globalOf.put(lane(keyOf.get(global.id())), global);
    }
    globalOf.forEach(
        (lane, global) -> {
          lane.globalId = global.id();
          laneOf.put(global.id(), lane);
          for (var arcId : derivedFrom(global)) {
            if (arcs.stream()
                .anyMatch(arc -> arc.id().equals(arcId) && lane(keyOf.get(arc.id())) == lane)) {
              lane.arcIds.add(arcId);
            }
          }
        });
    for (var arc : arcs) {
      var lane = lane(keyOf.get(arc.id()));
      laneOf.put(arc.id(), lane);
      if (!lane.arcIds.contains(arc.id())) {
        lane.arcIds.add(arc.id());
      }
    }
    for (var section : sections) {
      derivedFrom(section).forEach(source -> sectionOfSource.put(source, section.id()));
    }
    for (var arc : arcs) {
      derivedFrom(arc).forEach(section -> arcOfSection.put(section, arc.id()));
    }
  }

  /**
   * Whether a record belongs to this tier's agent and id namespace: {@code <prefix>s<n>}, {@code
   * <prefix>a<n>} or {@code <prefix>g<arcs>-<sections>}, with an {@code r<n>} revision suffix
   * ({@link #unusedId}, {@link #freshGlobalId}). Matched whole, so the segment tier's {@code sum-}
   * never claims an agent tier's {@code sum-<agent>-} ids. The full agent id must also match:
   * sanitization maps distinct names such as {@code alpha:beta} and {@code alpha_beta} to the same
   * prefix (#633).
   */
  private boolean owns(MemoryRecord record) {
    return record.scope().agentId().equals(scope.agentId())
        && ownIds.matcher(record.id()).matches();
  }

  /** The lane of a record's access group, made when the tier first meets that group (#630). */
  private Lane laneFor(MemoryRecord record) {
    return lane(groupOf(record.access()));
  }

  private Lane lane(com.integrallis.memory.api.security.AccessPolicy group) {
    return lanes.computeIfAbsent(group, Lane::new);
  }

  /**
   * A policy's access group ({@link com.integrallis.memory.api.security.AccessPolicy#group}): two
   * policies that admit the same principals share one lane (#633), where their meet with themselves
   * kept about 1,170 such pairs apart.
   */
  private com.integrallis.memory.api.security.AccessPolicy groupOf(
      com.integrallis.memory.api.security.AccessPolicy access) {
    return com.integrallis.memory.api.security.AccessPolicy.group(access, scope.scopeId());
  }

  /**
   * The summaries of one level that hold one access group and are no wider than it, each filed in
   * {@code keyOf} under that group; the rest go to {@code swept}. A summary's group is the group of
   * the sources it condenses, followed down through the summaries it names whether or not they are
   * still current (review 3 of #630): an arc whose section a sweep stopped part way already retired
   * is still judged by that section's sources. A summary naming a member swept at this start is
   * swept too. Members the store no longer holds are left out; a summary none of whose sources it
   * holds keeps the group of its own access.
   */
  private ArrayList<MemoryRecord> keep(
      List<MemoryRecord> summaries,
      Map<String, com.integrallis.memory.api.security.AccessPolicy> keyOf,
      List<MemoryRecord> swept,
      Map<String, MemoryRecord> byId,
      Map<String, java.util.Set<com.integrallis.memory.api.security.AccessPolicy>> leafGroups) {
    var sweptIds = new java.util.HashSet<String>();
    swept.forEach(record -> sweptIds.add(record.id()));
    var kept = new ArrayList<MemoryRecord>();
    for (var summary : summaries) {
      var mixed = derivedFrom(summary).stream().anyMatch(sweptIds::contains);
      var groups = groupsUnder(summary, byId, leafGroups, new java.util.HashSet<>());
      var group = groups.size() == 1 ? groups.iterator().next() : groupOf(summary.access());
      // Wider than the group: meeting it with the group narrows it.
      var stored = groupOf(summary.access());
      var wider =
          !groupOf(
                  com.integrallis.memory.api.security.AccessPolicy.narrowest(
                      List.of(summary.access(), group), scope.scopeId()))
              .equals(stored);
      if (mixed || groups.size() > 1 || wider) {
        swept.add(summary);
      } else {
        keyOf.put(summary.id(), group);
        kept.add(summary);
      }
    }
    return kept;
  }

  /** The access groups of the sources {@code summary} condenses, through every level below it. */
  private java.util.Set<com.integrallis.memory.api.security.AccessPolicy> groupsUnder(
      MemoryRecord summary,
      Map<String, MemoryRecord> byId,
      Map<String, java.util.Set<com.integrallis.memory.api.security.AccessPolicy>> memo,
      java.util.Set<String> visiting) {
    var known = memo.get(summary.id());
    if (known != null) {
      return known;
    }
    var groups = new java.util.LinkedHashSet<com.integrallis.memory.api.security.AccessPolicy>();
    if (visiting.add(summary.id())) {
      for (var memberId : derivedFrom(summary)) {
        var member = byId.get(memberId);
        if (member == null) {
          continue;
        }
        if (member.typeId().startsWith("summary.")) {
          groups.addAll(groupsUnder(member, byId, memo, visiting));
        } else {
          groups.add(groupOf(member.access()));
        }
      }
      visiting.remove(summary.id());
    }
    memo.put(summary.id(), groups);
    return groups;
  }

  /**
   * Retires the summaries {@link #keep} swept, the highest level first, so a sweep that stops part
   * way never leaves an arc or a global over a summary it already retired (review 3 of #630). Each
   * closes at the latest instant the store recorded anything, and never before it opened (#279); a
   * record's own valid-from, which may lie in the future, is not a clock.
   */
  private void sweep(List<MemoryRecord> swept, List<MemoryRecord> records) {
    if (swept.isEmpty()) {
      return;
    }
    var latest = Instant.EPOCH;
    for (var record : records) {
      if (record.validity().recordedAt().isAfter(latest)) {
        latest = record.validity().recordedAt();
      }
    }
    for (var summary : swept.reversed()) {
      var at =
          latest.isBefore(summary.validity().validFrom()) ? summary.validity().validFrom() : latest;
      backend.invalidate(
          summary.id(),
          InvalidationClaim.of(at, InvalidationReason.CORRECTED, writerId, at)
              .withProvenance(
                  "condensed records of more than one access group, or was readable more widely"
                      + " than they share (#630); condensed again within each group"));
    }
  }

  /** The lane holding {@code memoryId} pending, or null when no lane does. */
  private Lane pendingLaneOf(String memoryId) {
    for (var lane : lanes.values()) {
      if (lane.pendingSources.contains(memoryId)) {
        return lane;
      }
    }
    return null;
  }

  private boolean isPending(String memoryId) {
    return pendingLaneOf(memoryId) != null;
  }

  /** Oldest first, then by id with its trailing number compared as a number. */
  private static final java.util.Comparator<MemoryRecord> IN_ORDER =
      java.util.Comparator.<MemoryRecord, Instant>comparing(r -> r.validity().recordedAt())
          .thenComparing(MemoryRecord::id, Consolidation::compareIds);

  private static int compareIds(String a, String b) {
    var aStem = a.replaceFirst("\\d+$", "");
    var bStem = b.replaceFirst("\\d+$", "");
    if (aStem.equals(bStem) && aStem.length() < a.length() && bStem.length() < b.length()) {
      var aNumber = new java.math.BigInteger(a.substring(aStem.length()));
      var bNumber = new java.math.BigInteger(b.substring(bStem.length()));
      return aNumber.compareTo(bNumber);
    }
    return a.compareTo(b);
  }

  private static java.util.Set<String> namedBy(List<MemoryRecord> summaries) {
    var named = new java.util.HashSet<String>();
    for (var summary : summaries) {
      named.addAll(derivedFrom(summary));
    }
    return named;
  }

  private static List<String> derivedFrom(MemoryRecord summary) {
    var csv = summary.metadata().get(DERIVED_FROM_KEY);
    return csv == null || csv.isBlank() ? List.of() : List.of(csv.split(","));
  }

  /** The tier over the raw engine — library assembly, embedding done here with the embedder. */
  public static Consolidation over(
      MemoryStore store,
      Summarizer summarizer,
      Embedder embedder,
      MemoryScope scope,
      int sectionSize,
      int arcSize,
      String writerId) {
    Objects.requireNonNull(store, "store");
    Objects.requireNonNull(embedder, "embedder");
    var backend =
        new Backend() {
          @Override
          public java.util.Optional<MemoryRecord> get(String id) {
            return store.get(scope, id);
          }

          @Override
          public long erasureEpoch() {
            return store.erasureEpoch(scope);
          }

          @Override
          public String admit(MemoryRecord record, long readEpoch) {
            var decision =
                store.admit(
                    record,
                    embedder.embed(record.content()),
                    AdmissionSettings.defaults(),
                    MemoryGovernor.none(),
                    record.validity().recordedAt(),
                    readEpoch,
                    com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                        "consolidation: a tier writes its own summaries"));
            return decision instanceof AdmissionDecision.ExactDuplicate duplicate
                ? duplicate.existingId()
                : record.id();
          }

          @Override
          public void invalidate(String id, InvalidationClaim claim) {
            store.invalidate(scope, id, claim);
          }

          @Override
          public List<MemoryRecord> records() {
            return store.records(scope);
          }
        };
    return new Consolidation(backend, summarizer, scope, sectionSize, arcSize, writerId);
  }

  /**
   * Routes one admission decision to the tier: the single place that decides which writes reach it,
   * shared by the server and by any harness that measures the tier, so that a measurement takes the
   * product's route. Returns the ids of any summaries derived or re-derived by this call.
   *
   * <p>Every decision that changes what is current reaches the tier (#276):
   *
   * <ul>
   *   <li>{@link AdmissionDecision.Contradicts} retired the reading it names. That reading is
   *       retired from the tier first ({@link #onSourcesRetired}): dropped if still pending, and
   *       every summary that condensed it re-derived without it.
   *   <li>The candidate of {@link AdmissionDecision.Admitted}, {@link
   *       AdmissionDecision.NearDuplicate} (written under its own id) and {@link
   *       AdmissionDecision.Contradicts} is then offered as a source, if it is current. A claim
   *       true from before the reading it contradicts is written already closed, as history, and is
   *       not offered.
   *   <li>{@link AdmissionDecision.ContradictsUntrusted}, {@link
   *       AdmissionDecision.SupersessionDenied} and {@link AdmissionDecision.SpeakerPrecedenceHeld}
   *       change nothing current (the incumbent keeps its validity), and {@link
   *       AdmissionDecision.ExactDuplicate} and {@link AdmissionDecision.Refused} wrote nothing:
   *       none of them reaches the tier.
   * </ul>
   */
  public List<String> onAdmission(AdmissionDecision decision, Instant now) {
    Objects.requireNonNull(decision, "decision");
    Objects.requireNonNull(now, "now");
    return background(() -> onAdmissionLocked(decision, now));
  }

  private List<String> onAdmissionLocked(AdmissionDecision decision, Instant now) {
    var derived = new ArrayList<String>();
    var offers =
        switch (decision) {
          case AdmissionDecision.Admitted admitted -> true;
          case AdmissionDecision.NearDuplicate near -> true;
          case AdmissionDecision.Contradicts contradicts -> {
            // Every reading the contradiction closed (#269): a user's correction under
            // speaker-precedence closes the held assistant claim beside the incumbent.
            derived.addAll(onSourcesRetired(contradicts.closedIds(), now));
            yield true;
          }
          case AdmissionDecision.ContradictsUntrusted untrusted -> false;
          case AdmissionDecision.SupersessionDenied denied -> false;
          case AdmissionDecision.SpeakerPrecedenceHeld held -> false;
          case AdmissionDecision.RoleOutranked held -> false;
          case AdmissionDecision.PossibleUpdate p -> true;
          case AdmissionDecision.ExactDuplicate duplicate -> false;
          case AdmissionDecision.Refused refused -> false;
        };
    var candidate = decision.candidate().id();
    if (offers && isCurrent(candidate)) {
      derived.addAll(onSourceStored(candidate, now));
    }
    return List.copyOf(derived);
  }

  /**
   * Retires sources from the tier (#276): memories that were current when offered and no longer
   * are, such as a reading a correction superseded or a version an update replaced. A pending
   * source is dropped. A section that condensed one is re-derived from its sources that are still
   * current and the old section retires under a SUPERSEDED claim naming its replacement, or under
   * SOURCE_RETIRED when none is left; every arc over a re-derived section is re-derived the same
   * way, and the global refreshes. Nothing is deleted: the retired summaries stay readable as they
   * were.
   *
   * <p>This composes with the store's derived-source policy (#267, {@code DerivedSourcePolicy}),
   * which reacts first, inside the admission that retired the source: under {@code
   * retire-exclusive} a summary whose sources are all retired is already closed and is only dropped
   * here; under {@code flag} a summary marked {@code staleSource} is the one replaced here, and the
   * mark and its review item stay on the closed version.
   *
   * <p>A copy a duplicate merge retired ({@link MemoryStore#mergeSurvivorOf}, deduplication or a
   * dreamed merge, #567) leaves the tier the same way, so no section keeps condensing a restatement
   * beside its survivor. Under the merge's stand-in rule (#532) the merge changes nothing derived:
   * the survivor holds the copy's content, so when the tier held the copy and does not already hold
   * the survivor, the survivor, when current, is offered in its place as {@link #onSourceStored}
   * offers a source. A survivor the tier holds already is not offered again, so it stays in at most
   * one current section.
   *
   * <p>Costs one summariser call per re-derived section and arc, and one for the global. Returns
   * the ids of the summaries derived.
   */
  public List<String> onSourcesRetired(java.util.Collection<String> memoryIds, Instant now) {
    Objects.requireNonNull(memoryIds, "memoryIds");
    Objects.requireNonNull(now, "now");
    return background(() -> onSourcesRetiredLocked(memoryIds, now));
  }

  /**
   * Closes every current summary that still restates a record of {@code memoryIds} that is no
   * longer current, then reads the tier back from the store (#609). For a host whose {@link
   * #onSourcesRetired} (or {@link #onFolded}, {@link #onUnfolded}) failed part way, typically the
   * summariser failing while a section, arc or global was re-derived: the removal has committed,
   * but a section over the removed record may still be current, or a section was replaced and the
   * arc or global over the old one was not. Nothing here calls the summariser.
   *
   * <p>A summary restates a record when the record is among its {@code derivedFrom}, or among the
   * {@code derivedFrom} of a summary it names, followed down whether or not that summary is still
   * current: an arc over a section a failed re-derivation already replaced still carries the old
   * section's text. Each is closed {@code SOURCE_RETIRED}, the highest level first (globals, then
   * arcs, then sections), as the start-up sweep closes (#630), so a retirement that stops part way
   * never leaves a summary current over one it already closed. The tier's state is then rebuilt
   * from the store, which puts what the closed summaries held, and is still current, back in
   * pending, to be condensed again by the next derivation.
   *
   * @return the ids of the summaries closed, highest level first
   */
  public List<String> retireCiting(java.util.Collection<String> memoryIds, Instant now) {
    Objects.requireNonNull(memoryIds, "memoryIds");
    Objects.requireNonNull(now, "now");
    return locked(
        () -> {
          var removed = new java.util.HashSet<String>();
          for (var id : memoryIds) {
            if (!isCurrent(id)) {
              removed.add(id);
            }
          }
          var closed = new ArrayList<String>();
          if (!removed.isEmpty()) {
            var records = backend.records();
            var byId = new java.util.HashMap<String, MemoryRecord>();
            records.forEach(record -> byId.put(record.id(), record));
            var memo = new java.util.HashMap<String, Boolean>();
            for (var level : List.of(GLOBAL_TYPE, ARC_TYPE, SECTION_TYPE)) {
              for (var record : records) {
                if (record.typeId().equals(level)
                    && isCurrent(record)
                    && restates(record, removed, byId, memo, new java.util.HashSet<>())) {
                  closed.add(record.id());
                }
              }
            }
            for (var id : closed) {
              backend.invalidate(
                  id,
                  InvalidationClaim.of(now, InvalidationReason.SOURCE_RETIRED, writerId, now)
                      .withProvenance(
                          "restated a retired record its re-derivation failed to leave out (#609)"));
            }
          }
          // Rebuilt from the store when the lock is released, as after an erasure.
          resetPending = true;
          return List.copyOf(closed);
        });
  }

  /**
   * {@link #retireCiting(java.util.Collection, Instant)} without a tier (#657): closes, over the
   * store, every current section, arc and global of the segment that restates a record of {@code
   * memoryIds} that is no longer current, highest level first, under {@code SOURCE_RETIRED}. For a
   * removal that finds no live tier over the segment, as when a library embedder let the facade's
   * weakly held tier be garbage-collected: nothing else would close those summaries under the
   * default derived-source policy. Nothing here calls a summariser; a tier built later reads what
   * the closed summaries held, and is still current, back into pending.
   *
   * <p>A summary restates a removed record when the record, or a copy a duplicate merge retired in
   * its favour (it stands in for the record, #532; {@link MemoryStore#standInsOf}), is among its
   * {@code derivedFrom}, or among the {@code derivedFrom} of a section or arc it names. A copy a
   * duplicate merge retired is not itself a removal: its survivor holds its content, and the store
   * leaves what was derived from it alone.
   *
   * <p>The walk runs upward through the store's source-to-derived index ({@link
   * MemoryStore#derivedOf}), never a scan, and follows only what can lead to a current summary: a
   * current section or arc, and a closed one only directly above a removed record or a current
   * summary (an arc over a section a failed re-derivation replaced). A closed summary above another
   * closed one is not followed, so the cost is the versions that named the removed record and what
   * is current above them, not their whole history. A current summary reachable only through two
   * closed levels exists only where a tier's own retirement after a failed re-derivation also
   * failed, and that removal failed its call (#609).
   *
   * @return the ids of the summaries closed, highest level first
   */
  public static List<String> retireCiting(
      MemoryStore store,
      MemoryScope segment,
      java.util.Collection<String> memoryIds,
      Instant now,
      String writerId) {
    Objects.requireNonNull(store, "store");
    Objects.requireNonNull(segment, "segment");
    Objects.requireNonNull(memoryIds, "memoryIds");
    Objects.requireNonNull(now, "now");
    var removed = new java.util.LinkedHashSet<String>();
    for (var id : memoryIds) {
      var record = store.get(segment, id).orElse(null);
      if (record == null || (!isCurrent(record) && MemoryStore.mergeSurvivorOf(record) == null)) {
        removed.add(id);
      }
    }
    // Each step: an id whose derived summaries are read, and whether it was reached through a
    // closed summary (then only current ones above it are followed).
    record Step(String id, boolean throughClosed) {}
    var frontier = new java.util.ArrayDeque<Step>();
    var visited = new java.util.HashSet<String>();
    for (var id : removed) {
      if (visited.add(id)) {
        frontier.add(new Step(id, false));
      }
      for (var standIn : store.standInsOf(segment, id, removed)) {
        if (visited.add(standIn.id())) {
          frontier.add(new Step(standIn.id(), false));
        }
      }
    }
    var restating = new java.util.LinkedHashMap<String, MemoryRecord>();
    while (!frontier.isEmpty()) {
      var step = frontier.poll();
      for (var derived : store.derivedOf(segment, step.id())) {
        var type = derived.typeId();
        // Only the tier's own levels: a compaction summary over the record is a source a section
        // condenses, and restating what it folded is what it is for.
        if (!type.equals(SECTION_TYPE) && !type.equals(ARC_TYPE) && !type.equals(GLOBAL_TYPE)) {
          continue;
        }
        var current = isCurrent(derived);
        if (!current && step.throughClosed()) {
          continue;
        }
        if (current) {
          restating.putIfAbsent(derived.id(), derived);
        }
        if (!type.equals(GLOBAL_TYPE) && visited.add(derived.id())) {
          frontier.add(new Step(derived.id(), !current));
        }
      }
    }
    var closed = new ArrayList<String>();
    for (var level : List.of(GLOBAL_TYPE, ARC_TYPE, SECTION_TYPE)) {
      for (var summary : restating.values()) {
        if (!summary.typeId().equals(level)) {
          continue;
        }
        var from = summary.validity().validFrom();
        var claim =
            InvalidationClaim.of(
                    now.isBefore(from) ? from : now,
                    InvalidationReason.SOURCE_RETIRED,
                    writerId,
                    now)
                .withProvenance("restated a removed record no live tier was told of (#657)");
        if (store.invalidate(summary.scope(), summary.id(), claim)) {
          closed.add(summary.id());
        }
      }
    }
    return List.copyOf(closed);
  }

  /** Whether {@code summary} restates one of {@code removed}, through the summaries it names. */
  private static boolean restates(
      MemoryRecord summary,
      java.util.Set<String> removed,
      Map<String, MemoryRecord> byId,
      Map<String, Boolean> memo,
      java.util.Set<String> visiting) {
    var known = memo.get(summary.id());
    if (known != null) {
      return known;
    }
    var found = false;
    if (visiting.add(summary.id())) {
      for (var memberId : derivedFrom(summary)) {
        if (removed.contains(memberId)) {
          found = true;
          break;
        }
        var member = byId.get(memberId);
        // Only the tier's own levels are followed: a compaction summary a section condenses is a
        // source, and restating what it folded is what it is for.
        if (member != null
            && (member.typeId().equals(SECTION_TYPE) || member.typeId().equals(ARC_TYPE))
            && restates(member, removed, byId, memo, visiting)) {
          found = true;
          break;
        }
      }
      visiting.remove(summary.id());
    }
    memo.put(summary.id(), found);
    return found;
  }

  private List<String> onSourcesRetiredLocked(java.util.Collection<String> memoryIds, Instant now) {
    // Read before the retirement drops the copies from the tier: the survivors the tier must hold
    // in their place (#532, #567).
    var standIns = new java.util.LinkedHashSet<String>();
    for (var id : memoryIds) {
      if (isPending(id) || sectionOfSource.containsKey(id)) {
        currentSurvivorOf(id).ifPresent(standIns::add);
      }
    }
    var derived = new ArrayList<>(retireSources(memoryIds, now));
    for (var survivor : standIns) {
      if (!memoryIds.contains(survivor)
          && !isPending(survivor)
          && !sectionOfSource.containsKey(survivor)) {
        derived.addAll(onSourceStoredLocked(survivor, now));
      }
    }
    return List.copyOf(derived);
  }

  /**
   * The current record a duplicate merge retired {@code id} in favour of, following a survivor that
   * was merged in turn, or empty when {@code id} is not a merged copy or its survivor is no longer
   * current.
   */
  private java.util.Optional<String> currentSurvivorOf(String id) {
    var seen = new java.util.HashSet<String>();
    var record = backend.get(id).orElse(null);
    while (record != null && !isCurrent(record) && seen.add(record.id())) {
      var survivor = MemoryStore.mergeSurvivorOf(record);
      if (survivor == null) {
        return java.util.Optional.empty();
      }
      record = backend.get(survivor).orElse(null);
    }
    return record != null && isCurrent(record) && !record.id().equals(id)
        ? java.util.Optional.of(record.id())
        : java.util.Optional.empty();
  }

  /**
   * Retires sources as {@link #onSourcesRetired} describes, the stand-ins aside, within each access
   * group (#630). A section is re-derived only from live sources of its own group, and an arc only
   * from sections of its own group; a summary a store wrote before the tier split by access, whose
   * live sources span groups, is retired instead and what it held goes back to the lanes of its own
   * groups, pending, so it is condensed again only with its own kind.
   */
  private List<String> retireSources(java.util.Collection<String> memoryIds, Instant now) {
    var retired = new java.util.LinkedHashSet<>(memoryIds);
    // Only what is no longer current: a source still current is not retired by being named.
    retired.removeIf(this::isCurrent);
    for (var lane : lanes.values()) {
      lane.pendingSources.removeAll(retired);
    }
    if (retired.isEmpty()) {
      return List.of();
    }
    var derived = new ArrayList<String>();
    // The sections that condensed a retired source, in the order the sources were named.
    var affected = new java.util.LinkedHashSet<String>();
    for (var source : retired) {
      var section = sectionOfSource.remove(source);
      if (section != null) {
        affected.add(section);
      }
    }
    // Old section id -> its replacement, or null when nothing of its group is left to condense.
    var replaced = new LinkedHashMap<String, String>();
    // Lanes a retired mixed summary returned sources to: a full section there is condensed now.
    var repended = new java.util.LinkedHashSet<Lane>();
    for (var sectionId : affected) {
      var lane = laneOfSummary(sectionId);
      var live = sourcesOf(sectionId).stream().filter(this::isCurrent).toList();
      var ownGroup =
          live.stream()
              .allMatch(source -> backend.get(source).map(this::laneFor).orElse(null) == lane);
      String replacement = null;
      if (!live.isEmpty() && ownGroup) {
        replacement =
            write(
                lane,
                unusedId(idPrefix + "s", () -> ++sectionCount),
                SECTION_TYPE,
                "1",
                live,
                SECTION_INSTRUCTION,
                now);
        laneOf.put(replacement, lane);
      }
      retire(sectionId, replacement, now);
      replaced.put(sectionId, replacement);
      if (replacement != null) {
        derived.add(replacement);
        var held = replacement;
        live.forEach(source -> sectionOfSource.put(source, held));
      } else {
        for (var source : live) {
          sectionOfSource.remove(source);
          backend
              .get(source)
              .map(this::laneFor)
              .ifPresent(
                  own -> {
                    insertInOrder(own.pendingSources, source);
                    repended.add(own);
                  });
        }
      }
    }
    if (replaced.isEmpty()) {
      return List.copyOf(derived);
    }
    for (var lane : lanes.values()) {
      replaceAll(lane.pendingSections, replaced);
    }
    for (var lane : repended) {
      derived.addAll(deriveReady(lane, now));
    }
    // The arcs over a replaced section, in the order each lane holds them.
    var arcsAffected = new java.util.HashSet<String>();
    for (var sectionId : replaced.keySet()) {
      var arc = arcOfSection.remove(sectionId);
      if (arc != null) {
        arcsAffected.add(arc);
      }
    }
    var lanesTouched = new java.util.LinkedHashSet<Lane>();
    for (var lane : List.copyOf(lanes.values())) {
      var arcsReplaced = new LinkedHashMap<String, String>();
      for (var arcId : lane.arcIds) {
        if (!arcsAffected.contains(arcId)) {
          continue;
        }
        var rewritten = new ArrayList<>(sourcesOf(arcId));
        replaceAll(rewritten, replaced);
        var ownGroup = rewritten.stream().allMatch(section -> laneOfSummary(section) == lane);
        String replacement = null;
        if (!rewritten.isEmpty() && ownGroup) {
          replacement =
              write(
                  lane,
                  unusedId(idPrefix + "a", () -> ++arcCount),
                  ARC_TYPE,
                  "2",
                  rewritten,
                  ARC_INSTRUCTION,
                  now);
          laneOf.put(replacement, lane);
        }
        retire(arcId, replacement, now);
        arcsReplaced.put(arcId, replacement);
        if (replacement != null) {
          derived.add(replacement);
          var held = replacement;
          rewritten.forEach(section -> arcOfSection.put(section, held));
        } else {
          for (var section : rewritten) {
            arcOfSection.remove(section);
            var own = laneOfSummary(section);
            if (own != null) {
              insertInOrder(own.pendingSections, section);
            }
          }
        }
      }
      if (!arcsReplaced.isEmpty()) {
        replaceAll(lane.arcIds, arcsReplaced);
        lanesTouched.add(lane);
      }
    }
    for (var lane : lanesTouched) {
      if (lane.arcIds.isEmpty()) {
        if (lane.globalId != null) {
          retire(lane.globalId, null, now);
          lane.globalId = null;
        }
      } else {
        derived.add(refreshGlobal(lane, now, freshGlobalId()));
      }
    }
    return List.copyOf(derived);
  }

  /**
   * The lane of a section or arc: the one the tier filed it in, else the lane of the access it was
   * written with, or null when the store no longer reads it.
   */
  private Lane laneOfSummary(String summaryId) {
    var lane = laneOf.get(summaryId);
    if (lane != null) {
      return lane;
    }
    return backend.get(summaryId).map(this::laneFor).orElse(null);
  }

  /**
   * Hands the tier a compaction fold (#561, review of #565): {@code folded} were retired into the
   * summary {@code summaryId}. They are retired from the tier as {@link #onSourcesRetired} retires
   * them, so no section keeps condensing them beside the summary that restates them; then, if the
   * tier condensed or held pending every one of them, the summary is offered in their place as
   * {@link #onSourceStored} offers a source, so what the tier covered it still covers. A tier that
   * held only some of them is not offered it, since the summary restates records that tier never
   * held (the rule #558's review set for an un-fold); whoever offers that tier its admissions
   * decides, as the server's governor does. Offering it again later is harmless, since a source
   * already pending or condensed is not condensed again.
   *
   * @return the ids of the summaries derived
   */
  public List<String> onFolded(java.util.Collection<String> folded, String summaryId, Instant now) {
    Objects.requireNonNull(folded, "folded");
    Objects.requireNonNull(summaryId, "summaryId");
    Objects.requireNonNull(now, "now");
    return background(
        () -> {
          var held =
              !folded.isEmpty()
                  && folded.stream()
                      .allMatch(id -> isPending(id) || sectionOfSource.containsKey(id));
          var derived = new ArrayList<>(onSourcesRetiredLocked(folded, now));
          if (held && isCurrent(summaryId)) {
            derived.addAll(onSourceStoredLocked(summaryId, now));
          }
          return List.copyOf(derived);
        });
  }

  /**
   * Hands the tier what forgetting a session turn did when it un-folded a compaction summary (#530,
   * #553). Everything in {@code retired} and in {@code unfolded} is retired from the tier as {@link
   * #onSourcesRetired} retires it, so a section that condensed the summary, or condensed a folded
   * episode directly, is re-derived without it. Then each version in {@code reinstated} is offered
   * as {@link #onSourceStored} offers a source when the tier condensed, or held pending, what it
   * reinstates: the folded version its {@code unfoldedFrom} names, or a summary that version was
   * folded into (named by id on its fold claim, and on up through a summary folded in turn). A
   * version whose original the tier never saw is not offered (review of #558).
   *
   * @param retired what the forget retired, the un-folded summaries among them
   * @param unfolded the un-folded summaries and every version folded into them
   * @param reinstated the new versions of the folded episodes that carry no forgotten turn
   * @return the ids of the summaries derived
   */
  public List<String> onUnfolded(
      java.util.Collection<String> retired,
      java.util.Collection<String> unfolded,
      java.util.Collection<String> reinstated,
      Instant now) {
    Objects.requireNonNull(retired, "retired");
    Objects.requireNonNull(unfolded, "unfolded");
    Objects.requireNonNull(reinstated, "reinstated");
    Objects.requireNonNull(now, "now");
    return background(
        () -> {
          // Read before the retirement below drops them from the tier.
          var offered = reinstated.stream().filter(this::heldWhatItReinstates).toList();
          var all = new java.util.LinkedHashSet<String>(unfolded);
          all.addAll(retired);
          var derived = new ArrayList<>(onSourcesRetiredLocked(all, now));
          for (var id : offered) {
            if (isCurrent(id)) {
              derived.addAll(onSourceStoredLocked(id, now));
            }
          }
          return List.copyOf(derived);
        });
  }

  /**
   * Whether the tier condensed or holds pending the folded version {@code versionId} reinstates
   * ({@code unfoldedFrom}), or a summary that version was folded into, followed up by the
   * summaries' own fold claims. Only fold claims are followed ({@link
   * com.integrallis.memory.core.MemoryStore#isFoldClaim}, #562), never a caller's claim citing an
   * id.
   */
  private boolean heldWhatItReinstates(String versionId) {
    var from =
        backend
            .get(versionId)
            .map(
                record ->
                    record
                        .metadata()
                        .get(com.integrallis.memory.api.provenance.EngineProvenance.UNFOLDED_FROM))
            .orElse(null);
    if (from == null) {
      return false;
    }
    var seen = new java.util.HashSet<String>();
    var frontier = new java.util.ArrayDeque<String>(List.of(from));
    while (!frontier.isEmpty()) {
      var id = frontier.poll();
      if (!seen.add(id)) {
        continue;
      }
      if (isPending(id) || sectionOfSource.containsKey(id)) {
        return true;
      }
      backend
          .get(id)
          .ifPresent(
              record ->
                  record.validity().invalidations().stream()
                      // Only a fold's own claim (#562): a caller's claim may cite any id.
                      .filter(com.integrallis.memory.core.MemoryStore::isFoldClaim)
                      .map(InvalidationClaim::provenanceRef)
                      .flatMap(java.util.Optional::stream)
                      .forEach(frontier::add));
    }
    return false;
  }

  /**
   * The id the next global takes, one the store does not hold. Built from the counters as {@link
   * #refreshGlobal(Instant)} builds it; when the arcs only shrank, no counter moved, so a suffix
   * keeps the new revision from landing on the id of the one it supersedes.
   */
  private String freshGlobalId() {
    var base = idPrefix + "g" + arcCount + "-" + sectionCount;
    if (!backend.idTaken(base)) {
      return base;
    }
    var revision = new int[1];
    return unusedId(base + "r", () -> ++revision[0]);
  }

  /** Replaces ids in place by the map, dropping those mapped to null; order is kept. */
  private static void replaceAll(List<String> ids, Map<String, String> replacements) {
    var out = new ArrayList<String>(ids.size());
    for (var id : ids) {
      if (!replacements.containsKey(id)) {
        out.add(id);
      } else if (replacements.get(id) != null) {
        out.add(replacements.get(id));
      }
    }
    ids.clear();
    ids.addAll(out);
  }

  /**
   * Closes a summary the tier re-derived: SUPERSEDED naming its replacement, or SOURCE_RETIRED, the
   * reason the store's own derived-source policy uses (#267), when no source it condensed is left.
   * A summary the store already closed under that policy ({@code retire-exclusive}) is left as it
   * is, so it does not carry a second claim for the same retirement.
   */
  private void retire(String summaryId, String replacementId, Instant now) {
    if (summaryId.equals(replacementId) || !isCurrent(summaryId)) {
      return;
    }
    var claim =
        replacementId == null
            ? InvalidationClaim.of(now, InvalidationReason.SOURCE_RETIRED, writerId, now)
                .withProvenance("every source it condensed is retired (#276)")
            : InvalidationClaim.causedBy(
                now, InvalidationReason.SUPERSEDED, contentHashOf(replacementId), writerId, now);
    backend.invalidate(summaryId, claim);
  }

  private List<String> sourcesOf(String summaryId) {
    return backend.get(summaryId).map(Consolidation::derivedFrom).orElse(List.of());
  }

  private boolean isCurrent(String memoryId) {
    return backend.get(memoryId).map(Consolidation::isCurrent).orElse(false);
  }

  private static boolean isCurrent(MemoryRecord record) {
    return record.validity().isOpenValidity() && record.validity().isCurrentRecord();
  }

  /**
   * Offers one newly stored source memory to the tier. When enough accumulate, a section summary is
   * derived; sections roll into arcs; arcs refresh the global summary. Returns the ids of any
   * summaries derived by this call, in derivation order.
   */
  public List<String> onSourceStored(String memoryId, Instant now) {
    Objects.requireNonNull(memoryId, "memoryId");
    return background(() -> onSourceStoredLocked(memoryId, now));
  }

  /** Sets the order sources are cut into sections (#282); {@link Order#ARRIVAL} by default. */
  public Consolidation order(Order order) {
    this.order = Objects.requireNonNull(order, "order");
    return this;
  }

  /** The order sources are cut into sections; hosts report the order they configured. */
  Order order() {
    return order;
  }

  private List<String> onSourceStoredLocked(String memoryId, Instant now) {
    // Already pending: the record whose offer built this tier is in the store, so the rebuild
    // found it pending before the offer arrived. Adding it again condensed it twice. It still
    // counts toward the section (#561): a host that offers after the write, such as the server
    // after a promotion admitted several records, builds the tier over all of them, and a section
    // the rebuild filled was otherwise derived only at some later, unrelated offer. For the same
    // reason a source a section already condenses is offered again after that section was derived
    // from it, and is not condensed a second time.
    if (sectionOfSource.containsKey(memoryId)) {
      return List.of();
    }
    var lane = pendingLaneOf(memoryId);
    if (lane == null) {
      // A source the backend cannot read (absent, or outside the reading principal's reach, which
      // the backend answers as absent) is not pending (#469 review): a summary over it would carry
      // nothing of it but its id, naming a memory the principal may not know exists.
      var record = backend.get(memoryId);
      if (record.isEmpty()) {
        return List.of();
      }
      // It waits in its own access group's lane (#630), and is condensed only with that group.
      lane = laneFor(record.get());
      lane.pendingSources.add(memoryId);
    }
    return deriveReady(lane, now);
  }

  /**
   * Condenses what a lane holds ready: under {@link Order#ARRIVAL} every full section, under the
   * other orders every full window of sectionSize x arcSize sources (#282), each followed by an arc
   * and the global when the sections waiting reach the arc size.
   */
  private List<String> deriveReady(Lane lane, Instant now) {
    if (order != Order.ARRIVAL) {
      // #282: a window of sectionSize x arcSize sources, cut in order.
      dropStalePending(lane);
      var cut = new ArrayList<String>();
      while (lane.pendingSources.size() >= sectionSize * arcSize) {
        cut.add(deriveSection(lane, nextOrderedSection(lane), now));
        if (lane.pendingSections.size() >= arcSize) {
          cut.add(deriveArc(lane, now));
          cut.add(refreshGlobal(lane, now));
        }
      }
      return List.copyOf(cut);
    }
    if (lane.pendingSources.size() < sectionSize) {
      return List.of();
    }
    return List.copyOf(deriveFullSections(lane, now));
  }

  /** Inserts {@code id} where arrival order puts it ({@link #IN_ORDER}), not at the end. */
  private void insertInOrder(List<String> ids, String id) {
    var record = backend.get(id).orElse(null);
    if (record == null) {
      ids.add(id);
      return;
    }
    var at = ids.size();
    for (var i = 0; i < ids.size(); i++) {
      var other = backend.get(ids.get(i)).orElse(null);
      if (other != null && IN_ORDER.compare(record, other) < 0) {
        at = i;
        break;
      }
    }
    ids.add(at, id);
  }

  /**
   * Condenses the pending sources in sections of exactly the section size, oldest first, each
   * followed by an arc and the global when the sections waiting reach the arc size; fewer than a
   * section's worth stay pending (review of #565). A tier built over a backlog, as the server's is
   * when it is built after a promotion admitted several records, otherwise put the whole backlog
   * into one section. Sources no longer current are dropped first ({@link #dropStalePending}).
   */
  private List<String> deriveFullSections(Lane lane, Instant now) {
    dropStalePending(lane);
    var derived = new ArrayList<String>();
    while (lane.pendingSources.size() >= sectionSize) {
      derived.add(deriveSection(lane, now, sectionSize));
      if (lane.pendingSections.size() >= arcSize) {
        derived.add(deriveArc(lane, now));
        derived.add(refreshGlobal(lane, now));
      }
    }
    return derived;
  }

  /**
   * Drops the pending sources that are no longer current (review of #565): retired by a path the
   * tier was not told of, they would be condensed beside whatever replaced them, such as a
   * compaction summary that already restates them.
   */
  private void dropStalePending(Lane lane) {
    lane.pendingSources.removeIf(source -> !isCurrent(source));
  }

  /**
   * Flushes whatever is pending — the end of a document is a section boundary regardless of size,
   * and the global summary must cover the tail. Returns derived ids.
   */
  public List<String> flush(Instant now) {
    return locked(() -> flushLocked(now));
  }

  private List<String> flushLocked(Instant now) {
    var derived = new ArrayList<String>();
    // Each access group flushes on its own (#630): its tail, its arc, its global.
    for (var lane : List.copyOf(lanes.values())) {
      if (order == Order.ARRIVAL) {
        derived.addAll(deriveFullSections(lane, now));
      } else {
        // The window's tail, cut in order into sections of sectionSize (#282); arcs follow at the
        // tier's cadence; what is left becomes an arc, and the global, below.
        dropStalePending(lane);
        while (!lane.pendingSources.isEmpty()) {
          derived.add(deriveSection(lane, nextOrderedSection(lane), now));
          if (lane.pendingSections.size() >= arcSize) {
            derived.add(deriveArc(lane, now));
          }
        }
      }
      if (!lane.pendingSources.isEmpty()) {
        derived.add(deriveSection(lane, now, lane.pendingSources.size()));
      }
      if (!lane.pendingSections.isEmpty()) {
        derived.add(deriveArc(lane, now));
      }
      if (!lane.arcIds.isEmpty()) {
        derived.add(refreshGlobal(lane, now));
      }
    }
    return List.copyOf(derived);
  }

  /**
   * Reads the tier back from the store and condenses the sources it finds pending (#488): sources
   * no summary the tier can read condenses. Used after summaries the tier cannot read (another
   * owner's, or a segment summary restating agents under agent privacy) are set aside, so their
   * sources are condensed by the tier that owns them. The pending sources become one section, as a
   * flush makes of a tail; an arc and the global follow only at the tier's own cadence (when the
   * sections waiting reach the arc size), not forced as {@link #flush} forces them, so a rebuild
   * costs one summariser call per tier in the common case. Under {@link Order#EVENT_TIME} and
   * {@link Order#SESSION} the pending sources are cut as that order cuts them instead. Derives
   * nothing when no source is pending, so a second call writes nothing. Returns derived ids.
   */
  public List<String> rebuildPending(Instant now) {
    Objects.requireNonNull(now, "now");
    return background(
        () -> {
          reset();
          var derived = new ArrayList<String>();
          // Each access group's pending sources on their own (#630).
          for (var lane : List.copyOf(lanes.values())) {
            dropStalePending(lane);
            if (lane.pendingSources.isEmpty()) {
              continue;
            }
            if (order != Order.ARRIVAL) {
              // Under event-time or session (review of #602) the pending window is cut as the
              // order cuts it: sections of at most sectionSize, in event order, never across a
              // session under SESSION. One section of the whole window would hold up to
              // sectionSize x arcSize - 1 sources and break both.
              while (!lane.pendingSources.isEmpty()) {
                derived.add(deriveSection(lane, nextOrderedSection(lane), now));
                if (lane.pendingSections.size() >= arcSize) {
                  derived.add(deriveArc(lane, now));
                  derived.add(refreshGlobal(lane, now));
                }
              }
              continue;
            }
            // The group's whole pending tail, as documented above (#488): one summariser call.
            derived.add(deriveSection(lane, now, lane.pendingSources.size()));
            if (lane.pendingSections.size() >= arcSize) {
              derived.add(deriveArc(lane, now));
              derived.add(refreshGlobal(lane, now));
            }
          }
          return List.copyOf(derived);
        });
  }

  /**
   * Runs an erasure, then drops everything the tier held (#309): its pending sources and sections,
   * its arcs, its global and its indexes, and resets its counters, so it stands as a tier rebuilt
   * over the surviving segment would. For whole-segment erasure, {@code storeErasure} removes the
   * summaries themselves, every version, with the rest of the segment; nothing of the tier is
   * journalled, since an erasure leaves only its own content-free line.
   *
   * <p>Takes no tier lock (#317), so it never waits for a summarizer call in flight: a derivation
   * that read before the erasure is refused at its write by its read epoch, and the tier's state is
   * rebuilt from the store now, or, when a derivation holds the tier, as soon as it lets go and
   * before any other derivation runs. Selected erasure uses the permanent source-ID barrier instead
   * of advancing the segment epoch. Returns what {@code storeErasure} returns.
   */
  public <T> T erase(java.util.function.Supplier<T> storeErasure) {
    Objects.requireNonNull(storeErasure, "storeErasure");
    try {
      return storeErasure.get();
    } finally {
      resetPending = true;
      if (!lock.isHeldByCurrentThread() && lock.tryLock()) {
        try {
          if (resetPending) {
            reset();
          }
        } finally {
          lock.unlock();
        }
      }
    }
  }

  /**
   * The current global summary's id, if one has been derived. With records of several access
   * policies (#630) there is a global per policy, and this is the same one however the tier was
   * built (review 2 of #630): a group the segment reads (TENANT or SEGMENT visibility) before one
   * it does not, then the lower sensitivity, then the policy's text.
   */
  public String globalSummaryId() {
    return locked(
        () ->
            lanes.values().stream()
                .filter(lane -> lane.globalId != null)
                .min(LANE_ORDER)
                .map(lane -> lane.globalId)
                .orElse(null));
  }

  private static final java.util.Comparator<Lane> LANE_ORDER =
      java.util.Comparator.<Lane>comparingInt(
              lane ->
                  switch (lane.access.visibility()) {
                    case TENANT, SEGMENT -> 0;
                    case PRIVATE, SHARED -> 1;
                  })
          .thenComparingInt(lane -> lane.access.sensitivity().ordinal())
          .thenComparing(lane -> lane.access.toString());

  /** Condenses the first {@code size} of a lane's pending sources into one section. */
  private String deriveSection(Lane lane, Instant now, int size) {
    return deriveSection(
        lane,
        List.copyOf(lane.pendingSources.subList(0, Math.min(size, lane.pendingSources.size()))),
        now);
  }

  /** Derives a section over {@code members}, which leave the lane's pending sources. */
  private String deriveSection(Lane lane, List<String> members, Instant now) {
    var id =
        write(
            lane,
            unusedId(idPrefix + "s", () -> ++sectionCount),
            SECTION_TYPE,
            "1",
            members,
            SECTION_INSTRUCTION,
            now);
    lane.pendingSections.add(id);
    laneOf.put(id, lane);
    members.forEach(source -> sectionOfSource.put(source, id));
    lane.pendingSources.removeAll(members);
    return id;
  }

  /**
   * The next section under {@link #order} (#282): the pending sources sorted by event time, ties by
   * arrival, then the first {@code sectionSize} of them, or under {@link Order#SESSION} the first
   * {@code sectionSize} of the head's session. A source the backend no longer reads sorts last.
   */
  private List<String> nextOrderedSection(Lane lane) {
    var pendingSources = lane.pendingSources;
    var time = new java.util.HashMap<String, Instant>();
    var session = new java.util.HashMap<String, String>();
    for (var id : pendingSources) {
      var record = backend.get(id);
      time.put(id, record.map(r -> r.validity().validFrom()).orElse(Instant.MAX));
      session.put(id, record.map(Consolidation::sessionOf).orElse(""));
    }
    var arrival = new java.util.HashMap<String, Integer>();
    for (var i = 0; i < pendingSources.size(); i++) {
      arrival.put(pendingSources.get(i), i);
    }
    var sorted = new ArrayList<>(pendingSources);
    sorted.sort(
        java.util.Comparator.comparing((String id) -> time.get(id)).thenComparing(arrival::get));
    if (order != Order.SESSION) {
      return List.copyOf(sorted.subList(0, Math.min(sectionSize, sorted.size())));
    }
    var head = session.get(sorted.getFirst());
    return sorted.stream().filter(id -> session.get(id).equals(head)).limit(sectionSize).toList();
  }

  /** A source's session: its scope's, else its {@code sessionId} metadata, else none. */
  static String sessionOf(MemoryRecord record) {
    return record
        .scope()
        .sessionId()
        .orElseGet(() -> record.metadata().getOrDefault(SESSION_ID_KEY, ""));
  }

  private String deriveArc(Lane lane, Instant now) {
    var id =
        write(
            lane,
            unusedId(idPrefix + "a", () -> ++arcCount),
            ARC_TYPE,
            "2",
            lane.pendingSections,
            ARC_INSTRUCTION,
            now);
    lane.arcIds.add(id);
    laneOf.put(id, lane);
    lane.pendingSections.forEach(section -> arcOfSection.put(section, id));
    lane.pendingSections.clear();
    return id;
  }

  /**
   * The next counter-numbered id the store does not already hold (#227). A tier is rebuilt with its
   * counters at 0 after a restart, over a store that already holds {@code sum-s1} and on; the
   * counter skips past every id that exists, so a new summary never replaces an earlier one and its
   * derivation trail. The global id is built from both counters, so it is new as well.
   */
  private String unusedId(String prefix, java.util.function.IntSupplier next) {
    while (true) {
      var id = prefix + next.getAsInt();
      if (!backend.idTaken(id)) {
        return id;
      }
    }
  }

  private String refreshGlobal(Lane lane, Instant now) {
    return refreshGlobal(lane, now, freshGlobalId());
  }

  private String refreshGlobal(Lane lane, Instant now, String candidateId) {
    var globalId = lane.globalId;
    // #279: a tier offered an instant earlier than the current global's (sources whose event times
    // arrive out of order) wrote the revision at that instant and then failed to supersede the
    // current global, whose validity cannot close before it opened. The revision is written at
    // the later of the two, so the global's history stays in order and the supersession holds.
    if (globalId != null) {
      var current = backend.get(globalId);
      if (current.isPresent() && current.get().validity().validFrom().isAfter(now)) {
        now = current.get().validity().validFrom();
      }
    }
    var id = write(lane, candidateId, GLOBAL_TYPE, "3", lane.arcIds, GLOBAL_INSTRUCTION, now);
    if (id.equals(globalId)) {
      // The re-derived understanding is byte-identical to the current one: nothing to supersede.
      return id;
    }
    if (globalId != null) {
      // The previous global understanding was true until this revision: supersede, never delete.
      backend.invalidate(
          globalId,
          InvalidationClaim.causedBy(
              now, InvalidationReason.SUPERSEDED, contentHashOf(id), writerId, now));
    }
    lane.globalId = id;
    laneOf.put(id, lane);
    return id;
  }

  /**
   * Derives one summary record in {@code lane}; answers with the id that holds it.
   *
   * <p>A section is readable only as widely as the meet of its sources. An arc or a global is
   * readable as widely as its lane's sources, every one of which admits exactly the lane's group
   * (#633), and not as the meet of the sections under it: a section whose own text PII annotation
   * raised to CONFIDENTIAL otherwise made its arc and every later global of the lane CONFIDENTIAL,
   * whatever their own text held. The admission path still raises an arc or a global for PII in its
   * own text, as it raises a section.
   */
  private String write(
      Lane lane,
      String id,
      String typeId,
      String level,
      List<String> sourceIds,
      String instruction,
      Instant now) {
    // Captured before the sources are read (#317, #340).
    var readEpoch = backend.erasureEpoch();
    var texts = new ArrayList<String>(sourceIds.size());
    // A summary restates its sources, so it is readable only as widely as the narrowest of them
    // (review of #477): their highest sensitivity, their narrowest visibility (narrowest).
    var policies = new ArrayList<com.integrallis.memory.api.security.AccessPolicy>();
    for (var sourceId : sourceIds) {
      var source = backend.get(sourceId);
      if (source.isPresent()) {
        texts.add(source.get().content());
        policies.add(source.get().access());
      }
    }
    var access =
        SECTION_TYPE.equals(typeId)
            ? com.integrallis.memory.api.security.AccessPolicy.narrowest(policies, scope.scopeId())
            : lane.access;
    var summary = summarizer.summarize(List.copyOf(texts), instruction);
    if (summary == null || summary.isBlank()) {
      // One retry, then fail loudly: silently dropping a summary caps recall for reasons
      // unrelated to what is measured, which this codebase has been burned by before.
      summary = summarizer.summarize(List.copyOf(texts), instruction);
      if (summary == null || summary.isBlank()) {
        throw new IllegalStateException(
            "summarizer returned blank output twice for " + id + " over " + sourceIds);
      }
    }
    Map<String, String> metadata = new LinkedHashMap<>();
    metadata.put(DERIVED_FROM_KEY, String.join(",", sourceIds));
    metadata.put(LEVEL_KEY, level);
    // A summary is only as trustworthy as its weakest source. Without this the tier is a
    // laundering path: untrusted chunks go in, an unmarked memory comes out, and the taint is gone
    // because a summariser was in the way -- nobody decided it should be, and no reader can tell.
    // The ceiling rides on the derived record so it survives further consolidation, since an arc
    // built from laundered sections would otherwise launder them a second time.
    metadata.put(Trust.TRUST_KEY, weakestSourceTrust(sourceIds).declared());
    try {
      return backend.admit(
          MemoryRecord.create(id, scope, typeId, summary, metadata, now).withAccess(access),
          readEpoch);
    } catch (IllegalArgumentException maybeTooLong) {
      var message = String.valueOf(maybeTooLong.getMessage());
      // Both refusals the pure-Java backends give an over-long input (models 0.5.22 has no typed
      // exception for it): BERT-style "context length", EmbeddingGemma 2's "sequence length".
      if (!message.contains("context length")
          && !message.startsWith("sequence length must be in [1, ")) {
        throw maybeTooLong;
      }
      // The summary outgrew the embedder's window (found live: an uncapped global at 2350 tokens
      // against a 2048-token embedder). Compress through the summarizer rather than truncate —
      // a silent cut would drop the tail of the story from the vector while the text kept it.
      var compressed = summarizer.summarize(List.of(summary), COMPRESS_INSTRUCTION);
      if (compressed == null || compressed.isBlank()) {
        throw maybeTooLong;
      }
      return backend.admit(
          MemoryRecord.create(id, scope, typeId, compressed, metadata, now).withAccess(access),
          readEpoch);
    }
  }

  /**
   * The weakest trust among a derivation's sources, and the ceiling on what it produces.
   *
   * <p>A source that can no longer be read is treated as untrusted rather than ignored: it was
   * summarised into this text and its absence now is not evidence it was safe then.
   */
  private Trust weakestSourceTrust(List<String> sourceIds) {
    var weakest = Trust.AUTHORITATIVE;
    for (var sourceId : sourceIds) {
      var source = backend.get(sourceId);
      weakest =
          weakest.and(source.map(record -> Trust.of(record.metadata())).orElse(Trust.UNTRUSTED));
    }
    return weakest;
  }

  private String contentHashOf(String id) {
    return backend.get(id).map(MemoryRecord::contentHash).orElse(id);
  }
}
