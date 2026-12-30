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
import com.integrallis.memory.api.store.ClaimIndex;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Rebuilt from durable records on startup; stores IDs and vocabulary, never copied record bodies.
 */
public final class InMemoryClaimIndex implements ClaimIndex {
  private record Claim(String subject, String predicate, String object) {}

  private static final class Segment {
    final Map<String, Claim> records = new HashMap<>();
    final Map<String, Set<String>> entities = new HashMap<>();
    final Map<String, Set<String>> predicates = new HashMap<>();

    void remove(String id) {
      Claim old = records.remove(id);
      if (old == null) return;
      drop(entities, old.subject(), id);
      drop(entities, old.object(), id);
      drop(predicates, old.predicate(), id);
    }

    private static void drop(Map<String, Set<String>> map, String key, String id) {
      var ids = map.get(key);
      if (ids == null) return;
      ids.remove(id);
      if (ids.isEmpty()) map.remove(key);
    }
  }

  private final Map<String, Segment> segments = new HashMap<>();

  @Override
  public synchronized void index(MemoryRecord record) {
    String scope = record.scope().segmentKey();
    var segment = segments.computeIfAbsent(scope, any -> new Segment());
    segment.remove(record.id());
    String subject = record.metadata().get(ClaimGraph.SUBJECT_KEY);
    String predicate = record.metadata().get(ClaimGraph.PREDICATE_KEY);
    String object = record.metadata().get(ClaimGraph.OBJECT_KEY);
    if (subject != null && predicate != null && object != null && !object.isBlank()) {
      var claim =
          new Claim(ClaimGraph.key(subject), ClaimGraph.key(predicate), ClaimGraph.key(object));
      segment.records.put(record.id(), claim);
      segment.entities.computeIfAbsent(claim.subject(), any -> new TreeSet<>()).add(record.id());
      segment.entities.computeIfAbsent(claim.object(), any -> new TreeSet<>()).add(record.id());
      segment
          .predicates
          .computeIfAbsent(claim.predicate(), any -> new TreeSet<>())
          .add(record.id());
    }
    if (segment.records.isEmpty()) segments.remove(scope);
  }

  @Override
  public synchronized void remove(MemoryScope scope, Set<String> ids) {
    var segment = segments.get(scope.segmentKey());
    if (segment == null) return;
    ids.forEach(segment::remove);
    if (segment.records.isEmpty()) segments.remove(scope.segmentKey());
  }

  @Override
  public synchronized List<String> matching(MemoryScope scope, String query) {
    var segment = segments.get(scope.segmentKey());
    if (segment == null) return List.of();
    String text = ClaimGraph.key(query);
    var ids = new TreeSet<String>();
    segment.entities.forEach(
        (entity, found) -> {
          if (entity.length() > 2 && text.contains(entity)) ids.addAll(found);
        });
    segment.predicates.forEach(
        (predicate, found) -> {
          if (predicate.length() > 3 && text.contains(predicate)) ids.addAll(found);
        });
    return List.copyOf(ids);
  }

  @Override
  public synchronized void clear(MemoryScope scope) {
    segments.remove(scope.segmentKey());
  }

  @Override
  public synchronized List<String> incident(MemoryScope scope, String entity) {
    var segment = segments.get(scope.segmentKey());
    return segment == null
        ? List.of()
        : List.copyOf(segment.entities.getOrDefault(ClaimGraph.key(entity), Set.of()));
  }
}
