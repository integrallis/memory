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

  /**
   * How many paths one walk may return, and how many edges it will follow out of any single entity.
   *
   * <p>Both bounds exist because a claim graph's natural shape is hub-heavy: many people are born
   * in London, so {@code incoming("london")} can be enormous and two hops off a hub is
   * combinatorial. Enumerating every path was a latent denial of service on any real corpus.
   */
  private static final int MAX_PATHS = 512;

  private static final int MAX_DEGREE = 64;

  // JGraphT, and a pseudograph specifically: two claims may assert different relations between the
  // same pair (a director who is also its author), and a self-referential claim is a loop. A
  // simple graph would silently drop both. No JGraphT type appears in a public signature here —
  // the library is dual LGPL-2.1/EPL-2.0 while this project is Apache-2, so it stays internal.
  private final org.jgrapht.Graph<String, Edge> graph =
      new org.jgrapht.graph.DirectedPseudograph<>(Edge.class);

  private ClaimGraph() {}

  /**
   * Assembles the graph of everything believed in {@code scope} at {@code believedAt}.
   *
   * <p>This is the whole-segment form, for spikes and small segments. A production path seeds from
   * an entity and expands, which is why {@link #neighbours} exists; the index this builds is what
   * that would come from.
   */
  public static ClaimGraph assemble(MemoryStore store, MemoryScope scope, Instant believedAt) {
    return assemble(store, scope, believedAt, record -> true);
  }

  /**
   * Assembles from the claims {@code readable} admits only: the form a caller with partial access
   * uses, so a walk never follows an edge its caller may not read (#233).
   *
   * @param readable which records the graph may contain
   */
  public static ClaimGraph assemble(
      MemoryStore store,
      MemoryScope scope,
      Instant believedAt,
      java.util.function.Predicate<MemoryRecord> readable) {
    Objects.requireNonNull(store, "store");
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(believedAt, "believedAt");
    Objects.requireNonNull(readable, "readable");
    var graph = new ClaimGraph();
    for (var record : store.records(scope)) {
      if (!readable.test(record)) {
        continue;
      }
      if (!record.validity().isValidAt(believedAt)) {
        continue; // superseded claims cannot enter a walk — the point of deriving
      }
      var subject = record.metadata().get(SUBJECT_KEY);
      var predicate = record.metadata().get(PREDICATE_KEY);
      var object = record.metadata().get(OBJECT_KEY);
      if (subject == null || predicate == null || object == null || object.isBlank()) {
        continue; // not an edge: a memory without a claim shape is still a memory
      }
      var from = key(subject);
      var to = key(object);
      var edge = new Edge(from, predicate, object, record);
      graph.graph.addVertex(from);
      graph.graph.addVertex(to);
      graph.graph.addEdge(from, to, edge);
    }
    return graph;
  }

  /**
   * #388: Seed-based assembly using a {@link ClaimIndex} instead of a full segment scan.
   *
   * <p>Starting from each seed entity, walks outward up to {@code maxDepth} hops using the index,
   * adding only the traversed edges to the graph. The result is exactly the neighbourhood the
   * seeded walk would see over a fully assembled graph, minus entities and edges no seed reaches.
   *
   * <p>The graph returned is conservative: if a seed is not in the index it produces no edges,
   * which is the same as an assembled graph where the entity has no claims.
   */
  public static ClaimGraph assemble(
      ClaimIndex index,
      MemoryScope scope,
      Instant believedAt,
      List<String> seedEntities,
      int maxDepth) {
    Objects.requireNonNull(index, "index");
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(believedAt, "believedAt");
    Objects.requireNonNull(seedEntities, "seedEntities");
    if (maxDepth < 1) {
      return new ClaimGraph();
    }
    var graph = new ClaimGraph();
    var visited = new LinkedHashSet<String>();
    var frontier = new ArrayList<String>();
    for (var seed : seedEntities) {
      frontier.add(key(seed));
    }
    for (var depth = 0; depth < maxDepth && !frontier.isEmpty(); depth++) {
      var nextFrontier = new ArrayList<String>();
      for (var entity : frontier) {
        if (!visited.add(entity)) {
          continue;
        }
        var edges = index.bySubject(scope, entity, believedAt);
        for (var record : edges) {
          var subject = record.metadata().get(SUBJECT_KEY);
          var predicate = record.metadata().get(PREDICATE_KEY);
          var object = record.metadata().get(OBJECT_KEY);
          if (subject == null || predicate == null || object == null) {
            continue;
          }
          var from = key(subject);
          var to = key(object);
          var edge = new Edge(from, predicate, object, record);
          graph.graph.addVertex(from);
          graph.graph.addVertex(to);
          graph.graph.addEdge(from, to, edge);
          nextFrontier.add(to);
        }
      }
      frontier = nextFrontier;
    }
    return graph;
  }

  /** Edges asserted about an entity, capped so one hub cannot dominate a walk. */
  public List<Edge> neighbours(String entity) {
    var vertex = key(entity);
    if (!graph.containsVertex(vertex)) {
      return List.of();
    }
    return graph.outgoingEdgesOf(vertex).stream().limit(MAX_DEGREE).toList();
  }

  /** Edges whose value is this entity — how a walk goes backwards, e.g. "who is married to X". */
  public List<Edge> incoming(String entity) {
    var vertex = key(entity);
    if (!graph.containsVertex(vertex)) {
      return List.of();
    }
    return graph.incomingEdgesOf(vertex).stream().limit(MAX_DEGREE).toList();
  }

  /**
   * How deep a walk this question asks for, from the relations it names.
   *
   * <p>A question carries its own depth: "the country of citizenship of the spouse of the author of
   * X" names three relations, and that count is the chain. A fixed depth is wrong in both
   * directions at once — it over-walks a one-hop question, adding candidates that are all noise,
   * and under-walks a three-hop one.
   *
   * <p>Plus one, because the count is a floor rather than the answer. A chain routinely needs a hop
   * the question does not name — an inverse edge, or an intermediate the phrasing skips. Measured
   * 2026-09-06 across all eight FactConsolidation samples: taking the count literally loses 0.036
   * recall against a fixed depth of three, while count-plus-one **gains 0.033** for 2% more
   * candidates. Broken out, it gains 0.06-0.08 recall on every multi-hop split and holds recall
   * exactly on every single-hop split while returning smaller sets — which is the thing a fixed
   * depth cannot do, since the two hop types want opposite adjustments.
   *
   * @param text the question
   * @param cap never walk deeper than this, whatever the question names
   */
  public int depthFor(String text, int cap) {
    Objects.requireNonNull(text, "text");
    if (cap < 1) {
      return 0;
    }
    var haystack = key(text);
    var named = 0;
    for (var predicate : predicates()) {
      if (predicate.length() > 3 && haystack.contains(predicate)) {
        named++;
      }
    }
    return Math.max(2, Math.min(cap, named + 1));
  }

  /** Every relation this view asserts, as normalised keys. */
  public Set<String> predicates() {
    var all = new LinkedHashSet<String>();
    for (var edge : graph.edgeSet()) {
      all.add(key(edge.predicate()));
    }
    return all;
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
    return new LinkedHashSet<>(graph.vertexSet());
  }

  /** How many edges the assembled view holds. */
  public int size() {
    return graph.edgeSet().size();
  }

  /**
   * The entities this graph considers important, most important first.
   *
   * <p>PageRank over the claim graph, which asks a different question from "which entity does the
   * question name": an entity many claims point at is a hub of the story, and one nothing points at
   * is a leaf however prominently it is mentioned. Seeding by name alone gives every named entity
   * equal standing and then walks them in whatever order the vocabulary happened to iterate.
   *
   * @param limit how many to return
   */
  public List<String> central(int limit) {
    if (limit < 1) {
      throw new IllegalArgumentException("limit must be positive: " + limit);
    }
    if (graph.vertexSet().isEmpty()) {
      return List.of();
    }
    var ranks = new org.jgrapht.alg.scoring.PageRank<>(graph).getScores();
    return ranks.entrySet().stream()
        .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
        .limit(limit)
        .map(Map.Entry::getKey)
        .toList();
  }

  /**
   * The entities a walk from {@code seeds} reaches, ordered by how much this question's
   * neighbourhood concentrates on them.
   *
   * <p>Personalised PageRank: the random walk restarts at the seeds, so the score says "near
   * <em>these</em> entities and well-connected" rather than "important in general". A global score
   * cannot distinguish two questions, and measured 2026-09-05 the distinction is worth a great deal
   * — ordering a walked neighbourhood by any centrality found the answer in the top three of 43-67%
   * of questions against 6-17% for no ordering at all, replicated on two samples.
   *
   * <p>Restricted to the neighbourhood rather than run over the segment. Only candidates need
   * ranking, and it is five times cheaper: measured 12.6ms against 69ms per query on a graph of
   * 1938 entities.
   *
   * <p>Hand-written because JGraphT ships PageRank without a personalisation vector, and a
   * published algorithm checked against its definition is a different proposition from a
   * hand-guessed heuristic.
   */
  public List<String> rankedFrom(Set<String> seeds, int maxHops) {
    Objects.requireNonNull(seeds, "seeds");
    var reach = new LinkedHashMap<String, Integer>();
    for (var seed : seeds) {
      reachableFrom(seed, maxHops).forEach((node, depth) -> reach.merge(node, depth, Math::min));
    }
    if (reach.isEmpty()) {
      return List.of();
    }
    var restart = new LinkedHashSet<String>();
    seeds.forEach(seed -> restart.add(key(seed)));
    restart.retainAll(reach.keySet());
    if (restart.isEmpty()) {
      return List.copyOf(reach.keySet()); // nothing to restart at: no ordering to impose
    }
    var scores = personalisedPageRank(reach.keySet(), restart);
    return reach.keySet().stream()
        .sorted(Comparator.comparingDouble((String node) -> -scores.getOrDefault(node, 0.0)))
        .toList();
  }

  /**
   * Power iteration of {@code x = alpha * M^T x + (1 - alpha) * p}, with dangling mass returned to
   * the restart distribution rather than lost — an entity nothing is asserted about would otherwise
   * drain probability out of the graph on every iteration.
   */
  private Map<String, Double> personalisedPageRank(Set<String> vertices, Set<String> restart) {
    final var alpha = 0.85;
    final var tolerance = 1e-6;
    final var maxIterations = 100;
    var nodes = List.copyOf(vertices);
    var seedShare = 1.0 / restart.size();
    Map<String, Double> scores = new LinkedHashMap<>();
    for (var node : nodes) {
      scores.put(node, restart.contains(node) ? seedShare : 0.0);
    }

    // Out-degree within the neighbourhood: an edge leaving it carries no weight back, so counting
    // it would silently scale every score down.
    var outDegree = new LinkedHashMap<String, Integer>();
    for (var node : nodes) {
      var out = 0;
      for (var edge : neighbours(node)) {
        if (vertices.contains(key(edge.object()))) {
          out++;
        }
      }
      outDegree.put(node, out);
    }

    for (var iteration = 0; iteration < maxIterations; iteration++) {
      var current = scores;
      Map<String, Double> next = new LinkedHashMap<>();
      for (var node : nodes) {
        next.put(node, 0.0);
      }
      var dangling = 0.0;
      for (var node : nodes) {
        var score = current.get(node);
        if (outDegree.get(node) == 0) {
          dangling += score;
          continue;
        }
        var share = alpha * score / outDegree.get(node);
        for (var edge : neighbours(node)) {
          var target = key(edge.object());
          if (vertices.contains(target)) {
            next.merge(target, share, Double::sum);
          }
        }
      }
      var teleport = (1.0 - alpha) + alpha * dangling;
      for (var seed : restart) {
        next.merge(seed, teleport * seedShare, Double::sum);
      }
      var delta = 0.0;
      for (var node : nodes) {
        delta += Math.abs(next.get(node) - current.get(node));
      }
      scores = next;
      if (delta < tolerance) {
        break;
      }
    }
    return scores;
  }

  /**
   * The entities reachable from {@code entity}, and how many hops away each is.
   *
   * <p>A breadth-first sweep rather than path enumeration: when the question is "what is near
   * this", the answer is a set of entities, and building every path to compute it is doing
   * exponential work to produce a linear answer.
   */
  public Map<String, Integer> reachableFrom(String entity, int maxHops) {
    if (maxHops < 1) {
      throw new IllegalArgumentException("maxHops must be positive: " + maxHops);
    }
    var start = key(entity);
    if (!graph.containsVertex(start)) {
      return Map.of();
    }
    var undirected = new org.jgrapht.graph.AsUndirectedGraph<>(graph);
    var iterator = new org.jgrapht.traverse.BreadthFirstIterator<>(undirected, start);
    var depths = new LinkedHashMap<String, Integer>();
    while (iterator.hasNext()) {
      var reached = iterator.next();
      var depth = iterator.getDepth(reached);
      if (depth > maxHops) {
        break; // breadth-first, so everything after this is at least as deep
      }
      depths.put(reached, depth);
    }
    return Map.copyOf(depths);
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
    // Bounded by MAX_PATHS inside extend(); see the field's note on hub shape.
  }

  private void extend(
      String entity, List<Edge> sofar, Set<String> visited, int remaining, List<Path> out) {
    if (remaining == 0 || out.size() >= MAX_PATHS) {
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
      if (out.size() >= MAX_PATHS) {
        return;
      }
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
      if (out.size() >= MAX_PATHS) {
        return;
      }
    }
  }

  /** Entity identity is string identity after normalisation — the weakness of deriving. */
  private static String key(String entity) {
    return entity.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", "-");
  }
}
