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
import com.integrallis.memory.api.types.ForgettingPolicy;
import com.integrallis.memory.api.types.MemoryTypeSpec;
import com.integrallis.memory.core.types.TypeRegistry;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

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

  /** The whole pass, by type id; types with no records report zeros. */
  public record MaintenanceStats(Map<String, TypeStats> byType) {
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
    var byType = new LinkedHashMap<String, TypeStats>();
    var records = store.records(scope);

    for (var spec : registry.all()) {
      var ofType =
          records.stream()
              .filter(record -> record.typeId().equals(spec.typeId()))
              .filter(record -> record.validity().isValidAt(now))
              .toList();
      if (ofType.isEmpty()) {
        continue;
      }

      var expired = applyTtl(store, spec, ofType, now);
      // Pinning exempts a memory from the whole lifecycle, not only TTL: a pin is a person's
      // judgment that this matters, and the machine's decay arithmetic does not outrank it. The
      // read-time validity fix surfaced this — a pinned memory was surviving expiry only to be
      // retired by the importance floor.
      var survivors =
          ofType.stream()
              .filter(record -> !expired.contains(record.id()))
              .filter(record -> !isPinned(spec, record))
              .toList();
      var forgotten = applyForgetting(store, spec, survivors, now);

      byType.put(
          spec.typeId(),
          new TypeStats(
              ofType.size(), expired.size(), forgotten.evicted, forgotten.belowThreshold));
    }
    return new MaintenanceStats(byType);
  }

  private static boolean isPinned(MemoryTypeSpec spec, MemoryRecord record) {
    return spec.ttl().pinnedBypassesTtl() && "true".equals(record.metadata().get(PINNED_KEY));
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
      MemoryStore store, MemoryTypeSpec spec, List<MemoryRecord> records, Instant now) {
    var policy = spec.forgetting();
    if (!policy.enabled() || records.isEmpty()) {
      return new Forgotten(0, 0);
    }

    var belowThreshold = 0;
    var alive = new ArrayList<MemoryRecord>();
    for (var record : records) {
      if (policy.minImportance() > 0 && score(policy, record, now) < policy.minImportance()) {
        retire(store, record, now);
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

  /** Importance weighted by how long the memory has gone unused, under the type's decay curve. */
  private static double score(ForgettingPolicy policy, MemoryRecord record, Instant now) {
    var decay =
        policy.decay().map(curve -> curve.between(record.lastAccessedAt(), now)).orElse(1.0);
    return record.importance() * decay;
  }

  private void retire(MemoryStore store, MemoryRecord record, Instant now) {
    store.invalidate(
        record.scope(),
        record.id(),
        InvalidationClaim.of(now, InvalidationReason.EXPIRED, writerId, now));
  }
}
