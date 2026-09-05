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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * A graph assembled from memories at query time, never stored.
 *
 * <p>Memories that carry {@code subject}, {@code predicate} and {@code object} metadata already
 * describe edges. This walks them — but only the ones believed at a given instant — so the graph is
 * a <em>view</em> over the claims rather than a second store to keep in step with them. Four
 * properties follow that a maintained graph cannot offer:
 *
 * <ul>
 *   <li><b>It cannot drift.</b> There is nothing to synchronise: erasure, retraction and
 *       re-extraction change the graph because they change the memories.
 *   <li><b>Validity is right by construction.</b> Assembly reads only records valid at {@code
 *       believedAt}, so a superseded claim cannot enter a walk. Two shipping systems get this wrong
 *       in opposite ways — one retrieves invalidated edges because nothing filters them, another
 *       writes superseded tags that no retriever reads — and both failures are unreachable here.
 *   <li><b>Time travel is free.</b> Assemble as of March and the walk sees what was believed in
 *       March; a stored graph needs per-edge versioning to imitate that.
 *   <li><b>Cost follows the neighbourhood, not the corpus.</b> No global ranking pass.
 * </ul>
 *
 * <p>What it costs: entity resolution happens at match time and relies on the normalisation the
 * extractor applied, so two spellings of one entity are two nodes. That is the honest weakness of
 * deriving rather than curating, and it is why the extractor normalises subjects and objects.
 */
public final class ClaimGraph {

  /** Metadata keys that make a memory an edge. */
  public static final String SUBJECT_KEY = "subject";

  public static final String PREDICATE_KEY = "predicate";
  public static final String OBJECT_KEY = "object";

  /**
   * One edge, and the memory it came from — so an answer can cite the claim it walked rather than a
   * node in a graph nobody can point at.
   */
  public record Edge(String subject, String predicate, String object, MemoryRecord source) {}

  /** A path through the claims: the edges walked, in order. */
  public record Path(List<Edge> edges) {

    public Path {
      // The walk extends a working list as it recurses, so a path that aliased it would rewrite
      // itself as the traversal continued.
      edges = List.copyOf(edges);
      if (edges.isEmpty()) {
        throw new IllegalArgumentException("a path needs at least one edge");
      }
    }

    public String start() {
      return edges.getFirst().subject();
    }

    public String end() {
      return edges.getLast().object();
    }

    /** The claims that justify this path, for citation. */
    public List<MemoryRecord> evidence() {
      return edges.stream().map(Edge::source).toList();
    }

    @Override
    public String toString() {
      var out = new StringBuilder(start());
      for (var edge : edges) {
        out.append(" -[").append(edge.predicate()).append("]-> ").append(edge.object());
      }
      return out.toString();
    }
  }

  private final Map<String, List<Edge>> bySubject = new LinkedHashMap<>();
  private final Map<String, List<Edge>> byObject = new LinkedHashMap<>();

  private ClaimGraph() {}

  /**
   * Assembles the graph of everything believed in {@code scope} at {@code believedAt}.
   *
   * <p>This is the whole-segment form, for spikes and small segments. A production path seeds from
   * an entity and expands, which is why {@link #neighbours} exists; the index this builds is what
   * that would come from.
   */
  public static ClaimGraph assemble(MemoryStore store, MemoryScope scope, Instant believedAt) {
    Objects.requireNonNull(store, "store");
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(believedAt, "believedAt");
    var graph = new ClaimGraph();
    for (var record : store.records(scope)) {
      if (!record.validity().isValidAt(believedAt)) {
        continue; // superseded claims cannot enter a walk — the point of deriving
      }
      var subject = record.metadata().get(SUBJECT_KEY);
      var predicate = record.metadata().get(PREDICATE_KEY);
      var object = record.metadata().get(OBJECT_KEY);
      if (subject == null || predicate == null || object == null || object.isBlank()) {
        continue; // not an edge: a memory without a claim shape is still a memory
      }
      var edge = new Edge(key(subject), predicate, object, record);
      graph.bySubject.computeIfAbsent(edge.subject(), k -> new ArrayList<>()).add(edge);
      graph.byObject.computeIfAbsent(key(object), k -> new ArrayList<>()).add(edge);
    }
    return graph;
  }

  /** Edges asserted about an entity. */
  public List<Edge> neighbours(String entity) {
    return bySubject.getOrDefault(key(entity), List.of());
  }

  /** Edges whose value is this entity — how a walk goes backwards, e.g. "who is married to X". */
  public List<Edge> incoming(String entity) {
    return byObject.getOrDefault(key(entity), List.of());
  }

  /**
   * The entities this graph mentions that also appear in {@code text} — how a walk finds its
   * starting points.
   *
   * <p>No entity recogniser and no model: the graph already knows its own vocabulary, so seeding is
   * "which of my entities does this question name?". That is narrower than general NER and better
   * for the job, because an entity we hold no claims about is not a useful seed however confidently
   * a recogniser finds it. Longest matches first, so "Igor of Kiev" wins over "Igor".
   *
   * @param text a question or passage
   * @param limit how many seeds to return at most
   */
  public List<String> seedsIn(String text, int limit) {
    Objects.requireNonNull(text, "text");
    if (limit < 1) {
      throw new IllegalArgumentException("limit must be positive: " + limit);
    }
    var haystack = key(text);
    var matches = new ArrayList<String>();
    for (var entity : entities()) {
      // Keys are hyphenated, so a match is a substring match on the normalised forms.
      if (entity.length() > 2 && haystack.contains(entity)) {
        matches.add(entity);
      }
    }
    matches.sort(Comparator.comparingInt(String::length).reversed());
    return List.copyOf(matches.subList(0, Math.min(limit, matches.size())));
  }

  /** Every entity the assembled view knows, as normalised keys. */
  public Set<String> entities() {
    var all = new LinkedHashSet<>(bySubject.keySet());
    all.addAll(byObject.keySet());
    return all;
  }

  /** How many edges the assembled view holds. */
  public int size() {
    return bySubject.values().stream().mapToInt(List::size).sum();
  }

  /**
   * Every path of at most {@code maxHops} edges starting at {@code entity}, following an edge's
   * value into the next entity.
   *
   * <p>Undirected in effect: a hop may follow an outgoing edge (X's spouse is Y) or an incoming one
   * (someone whose spouse is X), because a question like "the spouse of the author of this book"
   * needs both directions. Cycles are cut by never revisiting an entity within one path.
   */
  public List<Path> walk(String entity, int maxHops) {
    if (maxHops < 1) {
      throw new IllegalArgumentException("maxHops must be positive: " + maxHops);
    }
    var paths = new ArrayList<Path>();
    extend(
        key(entity), new ArrayList<>(), new LinkedHashSet<>(Set.of(key(entity))), maxHops, paths);
    return List.copyOf(paths);
  }

  private void extend(
      String entity, List<Edge> sofar, Set<String> visited, int remaining, List<Path> out) {
    if (remaining == 0) {
      return;
    }
    for (var edge : neighbours(entity)) {
      var next = key(edge.object());
      if (!visited.add(next)) {
        continue;
      }
      var extended = new ArrayList<>(sofar);
      extended.add(edge);
      out.add(new Path(List.copyOf(extended)));
      extend(next, extended, visited, remaining - 1, out);
      visited.remove(next);
    }
    for (var edge : incoming(entity)) {
      var next = edge.subject();
      if (!visited.add(next)) {
        continue;
      }
      // Reversed for readability: the path reads from where the walk is standing.
      var reversed = new Edge(entity, "inverse-" + edge.predicate(), next, edge.source());
      var extended = new ArrayList<>(sofar);
      extended.add(reversed);
      out.add(new Path(List.copyOf(extended)));
      extend(next, extended, visited, remaining - 1, out);
      visited.remove(next);
    }
  }

  /** Entity identity is string identity after normalisation — the weakness of deriving. */
  private static String key(String entity) {
    return entity.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", "-");
  }
}
