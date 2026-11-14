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

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.store.ClaimIndex;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;

/**
 * An in-memory {@link ClaimIndex} per segment. The default production implementation for small
 * segments; larger deployments replace it with a persistent or distributed index (#388).
 *
 * <p>Entity keys are normalised with the same rule as {@code
 * com.integrallis.memory.core.graph.ClaimGraph}: lowercased, trimmed, whitespace collapsed to a
 * single hyphen. This keeps the index consistent with the graph assembly it serves.
 */
public final class InMemoryClaimIndex implements ClaimIndex {

  private static final String SUBJECT_KEY = "subject";
  private static final String PREDICATE_KEY = "predicate";
  private static final String OBJECT_KEY = "object";

  // segmentKey -> { normalised entity -> list of record ids }
  private final ConcurrentHashMap<String, ConcurrentHashMap<String, List<String>>> bySubject =
      new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, ConcurrentHashMap<String, List<String>>> byObject =
      new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, ConcurrentHashMap<String, List<String>>> byPredicate =
      new ConcurrentHashMap<>();

  // The store that can resolve ids back to records; injected at construction.
  private final java.util.function.BiFunction<MemoryScope, String, MemoryRecord> resolver;

  public InMemoryClaimIndex(
      java.util.function.BiFunction<MemoryScope, String, MemoryRecord> resolver) {
    this.resolver = resolver;
  }

  @Override
  public void upsert(MemoryRecord record) {
    var seg = record.scope().segmentKey();
    var meta = record.metadata();
    var subject = meta.get(SUBJECT_KEY);
    var predicate = meta.get(PREDICATE_KEY);
    var object = meta.get(OBJECT_KEY);
    if (subject == null || predicate == null || object == null) {
      // Not a claim edge: nothing to index.
      return;
    }
    remove(record); // idempotent: clear any old entry first
    var id = record.id();
    bySubject
        .computeIfAbsent(seg, k -> new ConcurrentHashMap<>())
        .computeIfAbsent(key(subject), k -> new ArrayList<>())
        .add(id);
    byPredicate
        .computeIfAbsent(seg, k -> new ConcurrentHashMap<>())
        .computeIfAbsent(key(predicate), k -> new ArrayList<>())
        .add(id);
    byObject
        .computeIfAbsent(seg, k -> new ConcurrentHashMap<>())
        .computeIfAbsent(key(object), k -> new ArrayList<>())
        .add(id);
  }

  @Override
  public void remove(MemoryRecord record) {
    var seg = record.scope().segmentKey();
    var id = record.id();
    removeId(bySubject, seg, id);
    removeId(byPredicate, seg, id);
    removeId(byObject, seg, id);
  }

  @Override
  public List<MemoryRecord> bySubject(MemoryScope scope, String subject, Instant believedAt) {
    return lookup(scope, subject, bySubject, believedAt);
  }

  @Override
  public List<MemoryRecord> byObject(MemoryScope scope, String object, Instant believedAt) {
    return lookup(scope, object, byObject, believedAt);
  }

  @Override
  public List<MemoryRecord> byPredicate(MemoryScope scope, String predicate, Instant believedAt) {
    return lookup(scope, predicate, byPredicate, believedAt);
  }

  private List<MemoryRecord> lookup(
      MemoryScope scope,
      String raw,
      ConcurrentHashMap<String, ConcurrentHashMap<String, List<String>>> index,
      Instant believedAt) {
    var seg = scope.segmentKey();
    var map = index.get(seg);
    if (map == null) {
      return List.of();
    }
    var ids = map.get(key(raw));
    if (ids == null) {
      return List.of();
    }
    var out = new ArrayList<MemoryRecord>(ids.size());
    for (var id : ids) {
      var record = resolver.apply(scope, id);
      if (record != null && record.validity().isValidAt(believedAt)) {
        out.add(record);
      }
    }
    return List.copyOf(out);
  }

  private static void removeId(
      ConcurrentHashMap<String, ConcurrentHashMap<String, List<String>>> index,
      String segment,
      String id) {
    var map = index.get(segment);
    if (map == null) {
      return;
    }
    for (var bucket : map.values()) {
      bucket.remove(id);
    }
    // Purge empty buckets so a segment that once held claims does not leak id lists.
    map.entrySet().removeIf(e -> e.getValue().isEmpty());
  }

  /** Same normalisation as ClaimGraph. */
  private static String key(String entity) {
    return entity.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", "-");
  }
}
