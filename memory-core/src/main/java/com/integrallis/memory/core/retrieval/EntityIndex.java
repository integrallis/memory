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
package com.integrallis.memory.core.retrieval;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.query.ScoredId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Which memories name which entities (#71), from the entities they were admitted with: the {@code
 * entities} metadata a REST write carries ({@code MemoryRequest.entities}) and session extraction
 * writes from {@code ExtractedMemory.entities}. No recogniser and no model run here; a memory
 * admitted without entities is not in the index.
 *
 * <p>A query's entities are the indexed names it contains, matched on whole words after
 * lower-casing and folding punctuation to spaces, longest first. A memory naming one of them
 * scores, per entity, {@code sim · 0.5 · 1 / (1 + 0.001 · (n − 1)²)}, where {@code n} is how many
 * indexed memories name that entity, so an entity on every memory boosts each one less. That is the
 * form the frozen protocol names ({@code experiments/fusion-inputs/README.md}); {@code sim} is 1
 * here because the match is exact: entity names are not embedded, so there is no graded similarity
 * to use.
 */
public final class EntityIndex {

  /** The metadata key admission writes a memory's entities under, comma-separated. */
  public static final String METADATA_KEY = "entities";

  private final Map<String, Set<String>> idsByEntity;

  private EntityIndex(Map<String, Set<String>> idsByEntity) {
    this.idsByEntity = idsByEntity;
  }

  /** The index over {@code records}' admitted entities. */
  public static EntityIndex of(Collection<MemoryRecord> records) {
    Objects.requireNonNull(records, "records");
    var ids = new LinkedHashMap<String, Set<String>>();
    for (var record : records) {
      var csv = record.metadata().get(METADATA_KEY);
      if (csv == null || csv.isBlank()) {
        continue;
      }
      for (var name : csv.split(",")) {
        var key = normalised(name);
        if (key.length() > 2) { // "a", "it", "us": not an entity worth matching in a question
          ids.computeIfAbsent(key, any -> new LinkedHashSet<>()).add(record.id());
        }
      }
    }
    return new EntityIndex(ids);
  }

  /** The indexed entities {@code text} names, longest first, as normalised keys. */
  public List<String> namedIn(String text) {
    var haystack = " " + normalised(Objects.requireNonNull(text, "text")) + " ";
    var named = new ArrayList<String>();
    for (var entity : idsByEntity.keySet()) {
      if (haystack.contains(" " + entity + " ")) {
        named.add(entity);
      }
    }
    named.sort(Comparator.comparingInt(String::length).reversed().thenComparing(e -> e));
    return List.copyOf(named);
  }

  /**
   * The memories naming an entity {@code text} names, best first, at most {@code limit}: each
   * scored by the sum of its named entities' boosts; ties by id.
   */
  public List<ScoredId> boost(String text, int limit) {
    if (limit < 1) {
      throw new IllegalArgumentException("limit must be positive: " + limit);
    }
    var scores = new HashMap<String, Double>();
    for (var entity : namedIn(text)) {
      var ids = idsByEntity.get(entity);
      var spread = ids.size() - 1.0;
      var boost = 0.5 / (1.0 + 0.001 * spread * spread);
      for (var id : ids) {
        scores.merge(id, boost, Double::sum);
      }
    }
    return scores.entrySet().stream()
        .sorted(
            Map.Entry.<String, Double>comparingByValue()
                .reversed()
                .thenComparing(Map.Entry::getKey))
        .limit(limit)
        .map(entry -> new ScoredId(entry.getKey(), entry.getValue().floatValue()))
        .toList();
  }

  private static String normalised(String name) {
    return name.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", " ").strip();
  }
}
