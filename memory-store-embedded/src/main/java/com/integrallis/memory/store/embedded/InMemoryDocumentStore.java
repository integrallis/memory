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
package com.integrallis.memory.store.embedded;

import com.integrallis.memory.api.store.DocumentStore;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.function.Supplier;

/**
 * An in-memory {@link DocumentStore} backed by a sorted concurrent map.
 *
 * <p>Entries expire lazily: an expired entry stops being visible immediately but its slot is
 * reclaimed on the next write to that key, or in bulk by {@link #purgeExpired()} — which the
 * background consolidation pass calls, keeping expiry off the read path. Keys are held in ascending
 * order so prefix scans are a range view rather than a full sweep.
 *
 * <p>The time source is injected, so expiry is deterministic under test and this class never reads
 * a hidden clock.
 */
public final class InMemoryDocumentStore implements DocumentStore {

  private final ConcurrentSkipListMap<String, Entry> entries = new ConcurrentSkipListMap<>();
  private final Supplier<Instant> clock;

  /** Creates a store that reads the system clock. */
  public InMemoryDocumentStore() {
    this(Instant::now);
  }

  /** Creates a store that reads {@code clock} whenever it needs the current time. */
  public InMemoryDocumentStore(Supplier<Instant> clock) {
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  @Override
  public void put(String key, String value) {
    entries.put(requireKey(key), new Entry(requireValue(value), null));
  }

  @Override
  public void put(String key, String value, Duration ttl) {
    Objects.requireNonNull(ttl, "ttl");
    if (ttl.isZero() || ttl.isNegative()) {
      throw new IllegalArgumentException("ttl must be positive: " + ttl);
    }
    entries.put(requireKey(key), new Entry(requireValue(value), now().plus(ttl)));
  }

  @Override
  public boolean putIfAbsent(String key, String value) {
    var entry = new Entry(requireValue(value), null);
    var existing = entries.putIfAbsent(requireKey(key), entry);
    if (existing == null) {
      return true;
    }
    // An expired entry does not hold the key: replace it, but only if nothing else got there first.
    return existing.isExpiredAt(now()) && entries.replace(key, existing, entry);
  }

  @Override
  public Optional<String> get(String key) {
    var entry = entries.get(requireKey(key));
    return entry == null || entry.isExpiredAt(now())
        ? Optional.empty()
        : Optional.of(entry.value());
  }

  @Override
  public boolean contains(String key) {
    return get(key).isPresent();
  }

  @Override
  public boolean delete(String key) {
    var removed = entries.remove(requireKey(key));
    return removed != null && !removed.isExpiredAt(now());
  }

  @Override
  public List<String> keysWithPrefix(String prefix) {
    Objects.requireNonNull(prefix, "prefix");
    var asOf = now();
    return entries.tailMap(prefix).entrySet().stream()
        .takeWhile(e -> e.getKey().startsWith(prefix))
        .filter(e -> !e.getValue().isExpiredAt(asOf))
        .map(Map.Entry::getKey)
        .toList();
  }

  @Override
  public int size() {
    var asOf = now();
    return (int) entries.values().stream().filter(e -> !e.isExpiredAt(asOf)).count();
  }

  @Override
  public void clear() {
    entries.clear();
  }

  /** Nothing durable: a deleted entry is already gone from the map. */
  @Override
  public void compact() {}

  @Override
  public void close() {
    entries.clear();
  }

  /** Reclaims the slots of entries that have expired. Safe to call at any time. */
  public void purgeExpired() {
    var asOf = now();
    entries.entrySet().removeIf(e -> e.getValue().isExpiredAt(asOf));
  }

  /** The number of entries physically held, including any that have expired but not been purged. */
  public int entryCount() {
    return entries.size();
  }

  private Instant now() {
    return Objects.requireNonNull(clock.get(), "clock returned null");
  }

  private static String requireKey(String key) {
    return Objects.requireNonNull(key, "key");
  }

  private static String requireValue(String value) {
    return Objects.requireNonNull(value, "value");
  }

  /** A stored value with an optional expiry instant ({@code null} meaning it never expires). */
  private record Entry(String value, Instant expiresAt) {
    boolean isExpiredAt(Instant asOf) {
      return expiresAt != null && !asOf.isBefore(expiresAt);
    }
  }
}
