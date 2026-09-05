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

  private ClaimTrunk() {}

  /**
   * One entity's neighbourhood: the claims that belong to it, and their narration.
   *
   * @param anchor the entity this trunk is about, as a normalised key
   * @param claims every claim the trunk covers, current and superseded alike
   * @param narrative the compacted rendering — what retrieval returns instead of the claims
   */
  public record Trunk(String anchor, List<MemoryRecord> claims, String narrative) {

    public Trunk {
      Objects.requireNonNull(anchor, "anchor");
      Objects.requireNonNull(narrative, "narrative");
      claims = List.copyOf(claims);
      if (claims.isEmpty()) {
        throw new IllegalArgumentException("a trunk needs at least one claim");
      }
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
   * @param asOf the instant "current" is judged against in the narration
   */
  public static List<Trunk> compact(
      MemoryStore store, MemoryScope scope, int maxHops, int maxClaims, Instant asOf) {
    Objects.requireNonNull(store, "store");
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(asOf, "asOf");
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

    var spokenFor = new LinkedHashSet<String>();
    var trunks = new ArrayList<Trunk>();
    for (var anchor : anchors) {
      var claims = new ArrayList<MemoryRecord>();
      for (var entity : neighbourhood(anchor, edges, maxHops)) {
        for (var claim : bySubject.getOrDefault(entity, List.of())) {
          if (claims.size() >= maxClaims) {
            break;
          }
          if (spokenFor.add(claim.id())) {
            claims.add(claim);
          }
        }
      }
      if (!claims.isEmpty()) {
        trunks.add(new Trunk(anchor, claims, narrate(anchor, claims, asOf)));
      }
    }
    return List.copyOf(trunks);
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
   * Renders a trunk: one line per property, values in the order they were believed.
   *
   * <p>A property whose value changed reads as a history rather than as a contradiction, which is
   * the point — a retriever handing a model two claims that disagree has given it a puzzle, while
   * one line saying which held when has given it an answer.
   */
  private static String narrate(String anchor, List<MemoryRecord> claims, Instant asOf) {
    // Grouped by the pair that identifies a claim, so a changed value lines up as a sequence.
    var byProperty = new LinkedHashMap<String, List<MemoryRecord>>();
    for (var claim : claims) {
      var subject = key(claim.metadata().get(ClaimGraph.SUBJECT_KEY));
      var predicate = claim.metadata().get(ClaimGraph.PREDICATE_KEY);
      byProperty.computeIfAbsent(subject + " | " + predicate, k -> new ArrayList<>()).add(claim);
    }

    var out = new StringBuilder(readable(anchor)).append('\n');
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
          out.append(" [until ").append(day(validity.validTo())).append(']');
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
