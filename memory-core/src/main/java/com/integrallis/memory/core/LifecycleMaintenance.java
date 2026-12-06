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

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.api.temporal.StaleAfter;
import com.integrallis.memory.api.types.ForgettingPolicy;
import com.integrallis.memory.api.types.MemoryTypeSpec;
import com.integrallis.memory.core.types.TypeRegistry;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Applies each type's lifecycle to a segment: TTL expiry, then relevance-based forgetting.
 *
 * <p>Every outcome is an invalidation claim, never a deletion. An expired or evicted memory stops
 * being current but remains readable as of when it was believed — retiring by claim is what keeps
 * maintenance reversible and auditable, where the reference system's native store TTLs simply made
 * data vanish. Erasure with certificates exists for the cases where vanishing is the point.
 *
 * <p>TTL is enforced here, at maintenance time, not at read time: an overdue memory that has not
 * been through maintenance yet is still readable, exactly as a store key with an expiry lives until
 * that expiry fires. Effective expiry is the later of the default lifetime and the last access plus
 * the extension (when the type extends on access), capped at the maximum lifetime, and a memory
 * whose metadata marks it pinned bypasses expiry when the type allows.
 *
 * <p><b>Authored staleness (#58)</b> runs first and on every record, whatever its type: a memory
 * whose {@link StaleAfter} date has come (from the start of that date, UTC) is closed by an {@link
 * InvalidationReason#STALE} claim at that instant, recorded at {@code now}. It is enforced here and
 * not at read time for the same reason TTL is: one path closes validity, so every reader (recall,
 * the claim graph, history, the projection, an export) sees the same answer. A pin does not exempt
 * a memory from it: a pin outranks the machine's decay arithmetic, but a stale date is the author's
 * own instruction, not the machine's. A deployment that needs the date honoured before maintenance
 * runs switches on {@link MemoryStore#excludeStale} (#58): recall then leaves the memory out from
 * the same instant, without writing, and this pass still journals the closure.
 */
public final class LifecycleMaintenance {

  /** Metadata key whose value {@code "true"} pins a memory. */
  public static final String PINNED_KEY = "pinned";

  private final TypeRegistry registry;
  private final String writerId;

  public LifecycleMaintenance(TypeRegistry registry, String writerId) {
    this.registry = Objects.requireNonNull(registry, "registry");
    this.writerId = Objects.requireNonNull(writerId, "writerId");
  }

  /** Per-type outcome of one maintenance pass. */
  public record TypeStats(int processed, int expiredByTtl, int evicted, int belowThreshold) {}

  /**
   * The whole pass: by type id, where types with no records report zeros, and the number of
   * memories retired as stale (#58), which is counted across all types because staleness is the
   * author's and applies whatever the type.
   */
  public record MaintenanceStats(Map<String, TypeStats> byType, int stale) {
    public MaintenanceStats {
      byType = Map.copyOf(byType);
    }

    public TypeStats forType(String typeId) {
      return byType.getOrDefault(typeId, new TypeStats(0, 0, 0, 0));
    }

    public int totalExpired() {
      return byType.values().stream().mapToInt(TypeStats::expiredByTtl).sum();
    }
  }

  public MaintenanceStats maintain(MemoryStore store, MemoryScope scope, Instant now) {
    return maintain(store, scope, now, id -> {});
  }

  /**
   * The whole pass, naming each memory it retires to {@code retired} as it retires it, so what was
   * derived from it, such as a consolidation tier's sections, can follow (#567).
   */
  public MaintenanceStats maintain(
      MemoryStore store,
      MemoryScope scope,
      Instant now,
      java.util.function.Consumer<String> retired) {
    Objects.requireNonNull(retired, "retired");
    var byType = new LinkedHashMap<String, TypeStats>();
    var records = store.records(scope);
    var stale = applyStaleness(store, records, now);
    stale.forEach(retired);

    for (var spec : registry.all()) {
      var ofType =
          records.stream()
              .filter(record -> record.typeId().equals(spec.typeId()))
              .filter(record -> record.validity().isValidAt(now))
              .filter(record -> !stale.contains(record.id()))
              .toList();
      if (ofType.isEmpty()) {
        continue;
      }

      var expired = applyTtl(store, spec, ofType, now);
      expired.forEach(retired);
      // Pinning exempts a memory from the whole lifecycle, not only TTL: a pin is a person's
      // judgment that this matters, and the machine's decay arithmetic does not outrank it. The
      // read-time validity fix surfaced this — a pinned memory was surviving expiry only to be
      // retired by the importance floor.
      var survivors =
          ofType.stream()
              .filter(record -> !expired.contains(record.id()))
              .filter(record -> !isPinned(spec, record))
              .toList();
      var forgotten = applyForgetting(store, spec, survivors, now, retired);

      byType.put(
          spec.typeId(),
          new TypeStats(
              ofType.size(), expired.size(), forgotten.evicted, forgotten.belowThreshold));
    }
    return new MaintenanceStats(byType, stale.size());
  }

  /**
   * The authored-lifecycle policy (#58, #367) as {@code /config} reports it: one string, so a
   * harness can assert it whole, and it changes when the policy does. It names the read-time rule
   * only when {@link MemoryStore#excludeStale} is on: recall then leaves a stale memory out from
   * its date, with no write, before maintenance closes it.
   */
  public static String describeAuthoredLifecycle(boolean excludeStaleAtRecall) {
    return "status=surfaced-not-filtered"
        + " staleAfter=closes-validity reason=STALE at=instant-or-start-of-date-UTC when=maintenance"
        + (excludeStaleAtRecall ? " recall=excludes-stale-at-read" : "")
        + " pinExempt=false reaffirm=re-assert-with-later-or-no-date identity=in-content-hash";
  }

  // --- authored staleness (#58) ------------------------------------------

  /**
   * Closes every still-open memory whose authored {@code stale_after} has come. The claim's {@code
   * at} is its instant (a datetime's own, a date's start, UTC: {@link StaleAfter#staleAt}), clamped
   * to the memory's own start: an instant before the memory began closes it where it begins, since
   * a claim may not precede {@code validFrom}.
   */
  private Set<String> applyStaleness(MemoryStore store, List<MemoryRecord> records, Instant now) {
    var stale = new HashSet<String>();
    for (var record : records) {
      if (!record.validity().isOpenValidity()) {
        continue;
      }
      var due = StaleAfter.staleAt(record.metadata()).orElse(null);
      if (due == null || due.isAfter(now)) {
        continue;
      }
      var from = record.validity().validFrom();
      var at = due.isBefore(from) ? from : due;
      store.invalidate(
          record.scope(),
          record.id(),
          InvalidationClaim.of(at, InvalidationReason.STALE, writerId, now));
      stale.add(record.id());
    }
    return stale;
  }

  private static boolean isPinned(MemoryTypeSpec spec, MemoryRecord record) {
    return spec.ttl().pinnedBypassesTtl() && isPinned(record);
  }

  /**
   * Whether the record carries a pin ({@value #PINNED_KEY}{@code =true}): the one reading of the
   * key, shared with compaction (#268), which keeps a pinned record whatever its type.
   */
  public static boolean isPinned(MemoryRecord record) {
    return "true".equals(record.metadata().get(PINNED_KEY));
  }

  // --- TTL ---------------------------------------------------------------

  private List<String> applyTtl(
      MemoryStore store, MemoryTypeSpec spec, List<MemoryRecord> records, Instant now) {
    var ttl = spec.ttl();
    if (ttl.defaultTtl().isEmpty()) {
      return List.of();
    }
    var expired = new ArrayList<String>();
    for (var record : records) {
      if (isPinned(spec, record)) {
        continue;
      }
      var expiry = effectiveExpiry(ttl, record).orElse(null);
      if (expiry != null && !expiry.isAfter(now)) {
        store.invalidate(
            record.scope(),
            record.id(),
            InvalidationClaim.of(expiry, InvalidationReason.EXPIRED, writerId, now));
        expired.add(record.id());
      }
    }
    return expired;
  }

  private static Optional<Instant> effectiveExpiry(
      com.integrallis.memory.api.types.TtlPolicy ttl, MemoryRecord record) {
    var born = record.validity().validFrom();
    return ttl.defaultTtl()
        .map(
            base -> {
              var expiry = born.plus(base);
              if (ttl.extendOnAccess()) {
                var extended = record.lastAccessedAt().plus(ttl.extensionAmount());
                if (extended.isAfter(expiry)) {
                  expiry = extended;
                }
              }
              if (ttl.maxTtl().isPresent()) {
                var cap = born.plus(ttl.maxTtl().get());
                if (expiry.isAfter(cap)) {
                  expiry = cap;
                }
              }
              return expiry;
            });
  }

  // --- forgetting --------------------------------------------------------

  private record Forgotten(int evicted, int belowThreshold) {}

  private Forgotten applyForgetting(
      MemoryStore store,
      MemoryTypeSpec spec,
      List<MemoryRecord> records,
      Instant now,
      java.util.function.Consumer<String> retired) {
    var policy = spec.forgetting();
    if (!policy.enabled() || records.isEmpty()) {
      return new Forgotten(0, 0);
    }

    var belowThreshold = 0;
    var alive = new ArrayList<MemoryRecord>();
    for (var record : records) {
      if (policy.minImportance() > 0 && score(policy, record, now) < policy.minImportance()) {
        retire(store, record, now);
        retired.accept(record.id());
        belowThreshold++;
      } else {
        alive.add(record);
      }
    }

    var evicted = 0;
    var overflow = alive.size() - policy.maxMemories();
    if (overflow > 0) {
      var victims = alive.stream().sorted(victimOrder(policy, now)).limit(overflow).toList();
      for (var victim : victims) {
        retire(store, victim, now);
        retired.accept(victim.id());
        evicted++;
      }
    }
    return new Forgotten(evicted, belowThreshold);
  }

  /** Worst first: lowest decayed score, or least recently used, by the policy's strategy. */
  private static Comparator<MemoryRecord> victimOrder(ForgettingPolicy policy, Instant now) {
    if (policy.eviction() == ForgettingPolicy.Eviction.DECAY_SCORE) {
      return Comparator.comparingDouble(record -> score(policy, record, now));
    }
    return Comparator.comparing(MemoryRecord::lastAccessedAt);
  }

  /**
   * Importance weighted by how long the memory has gone unused, under the type's decay curve. A
   * memory the repetition counter (#85) counted {@code n} repetitions on decays with {@code n + 1}
   * times the half-life, from the later of its last access and its last repetition; with no count
   * (the counter off, the default) this is the curve as configured, from the last access.
   */
  private static double score(ForgettingPolicy policy, MemoryRecord record, Instant now) {
    var repetitions = com.integrallis.memory.api.model.Repetitions.count(record.metadata());
    var since =
        com.integrallis.memory.api.model.Repetitions.lastRepeatedAt(record.metadata())
            .filter(at -> at.isAfter(record.lastAccessedAt()))
            .orElse(record.lastAccessedAt());
    var decay =
        policy
            .decay()
            .map(
                curve ->
                    repetitions == 0
                        ? curve
                        : new com.integrallis.memory.api.temporal.HalfLifeDecay(
                            strengthened(curve.halfLife(), repetitions)))
            .map(curve -> curve.between(since, now))
            .orElse(1.0);
    return record.importance() * decay;
  }

  /**
   * {@code halfLife} times {@code repetitions + 1}, saturating at the longest representable
   * duration rather than throwing (review of #601): one record's count must not abort the pass.
   */
  private static java.time.Duration strengthened(java.time.Duration halfLife, long repetitions) {
    try {
      return halfLife.multipliedBy(Math.addExact(repetitions, 1));
    } catch (ArithmeticException e) {
      return java.time.Duration.ofSeconds(Long.MAX_VALUE, 999_999_999);
    }
  }

  private void retire(MemoryStore store, MemoryRecord record, Instant now) {
    store.invalidate(
        record.scope(),
        record.id(),
        InvalidationClaim.of(now, InvalidationReason.EXPIRED, writerId, now));
  }
}
