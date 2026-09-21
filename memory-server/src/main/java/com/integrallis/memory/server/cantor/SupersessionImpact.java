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
package com.integrallis.memory.server.cantor;

import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.ScopedTemporalQuery;
import com.integrallis.memory.api.temporal.StructuredData;
import com.integrallis.memory.api.temporal.TemporalQuery;
import com.integrallis.memory.facade.GuardedMemorySession;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * What a proposed replacement would cost, computed before it is admitted.
 *
 * <p>Supersession is normally silent. A replacement arrives, the incumbent stops being current, and
 * nothing reports that facts reachable only through the retired value have just left the answerable
 * set. The loss is real and second-order: retiring {@code (Ann Druyan, spouse) = Carl Sagan} does
 * not only change that answer, it removes every fact about Carl Sagan from anything that reached
 * him through his spouse. A question about the employer of Ann Druyan's spouse stops being
 * answerable for a reason no single record shows.
 *
 * <p>This walks the store twice over the same durable snapshot — once from the value being retired
 * and once from the value proposed — and reports the difference. Nothing is admitted, nothing is
 * written, and no model is called; the walk follows only edges memory already holds, one declared
 * relation at a time, exactly as the answerer's neighbourhood walk does.
 *
 * <p>Two limits are worth stating because the number is easy to over-read. The walk is bounded by
 * depth and by work caps, so on a dense store it reports the impact it could see within those
 * bounds rather than the whole of it, and says which bound it hit. And reachability is not
 * importance: a fact that becomes unreachable from this entity may be reachable from another, so
 * {@code losing} counts what this edge carried, not what the store forgot.
 */
public final class SupersessionImpact {
  private static final int DEFAULT_DEPTH = 2;
  private static final int DEFAULT_ENTITIES_PER_ROUND = 32;
  private static final int DEFAULT_FACT_CAP = 512;

  private final CantorCatalog catalog;

  public SupersessionImpact(CantorCatalog catalog) {
    this.catalog = java.util.Objects.requireNonNull(catalog, "catalog");
  }

  /** A fact the walk reached: its identity, and the edge it was reached by. */
  private record Reached(String id, String entity, String relation, String value, String text) {
    Map<String, Object> describe() {
      var item = new LinkedHashMap<String, Object>();
      item.put("id", id);
      item.put("entity", entity);
      item.put("relation", relation);
      item.put("value", value);
      item.put("text", text);
      return item;
    }
  }

  private record Walk(Map<String, Reached> facts, boolean truncated) {}

  /**
   * Report what admitting {@code value} for {@code (entity, relation)} would retire and reach.
   *
   * <p>The declared cardinality decides whether anything is retired at all. Where the relation
   * admits many values the proposal is an addition, so there is nothing to lose and the report says
   * so rather than inventing a retirement to describe.
   */
  public Map<String, Object> preview(
      GuardedMemorySession session, Principal principal, Map<String, Object> request) {
    String entity = catalog.canonicalEntity(required(request, "entity"));
    String relation = catalog.canonicalRelation(required(request, "relation"));
    String proposed = catalog.canonicalEntity(required(request, "value"));
    String resource = optional(request, "resourceId");
    String environment = optional(request, "environment");
    long validAt = number(request.get("validAt"));
    long knownAt = number(request.get("knownAt"));
    int k = (int) Math.max(1, number(request.getOrDefault("k", 10L)));
    int candidateLimit = (int) Math.max(1, number(request.getOrDefault("candidateLimit", 40L)));
    int depth = (int) Math.max(1, number(request.getOrDefault("depth", (long) DEFAULT_DEPTH)));
    int factCap =
        (int) Math.max(1, number(request.getOrDefault("factCap", (long) DEFAULT_FACT_CAP)));

    var durable = session.snapshot(principal);
    String key = catalog.key(entity, relation, resource, environment);
    boolean many = "many".equals(object(catalog.settings().policies().get(key)).get("cardinality"));

    var incumbents = new LinkedHashSet<String>();
    for (var support :
        currentSupport(
            session,
            principal,
            entity,
            relation,
            resource,
            environment,
            validAt,
            knownAt,
            k,
            candidateLimit)) {
      if (support.value() != null && !support.value().isBlank()) {
        incumbents.add(catalog.canonicalEntity(support.value()));
      }
    }

    var report = new LinkedHashMap<String, Object>();
    report.put("entity", entity);
    report.put("relation", relation);
    report.put("proposedValue", proposed);
    report.put("declaredCardinality", many ? "many" : "one");
    report.put("incumbentValues", List.copyOf(incumbents));

    if (incumbents.isEmpty()) {
      return finish(
          report,
          "no_incumbent",
          "Nothing is currently held for this key; the proposal" + " adds rather than replaces.",
          List.of(),
          List.of(),
          false);
    }
    if (incumbents.contains(proposed) && incumbents.size() == 1) {
      return finish(
          report,
          "no_change",
          "The proposed value is already the current one.",
          List.of(),
          List.of(),
          false);
    }
    if (many) {
      return finish(
          report,
          "addition",
          "This relation admits many values, so the proposal is an"
              + " addition and retires nothing.",
          List.of(),
          List.of(),
          false);
    }

    var retiring = new LinkedHashSet<>(incumbents);
    retiring.remove(proposed);
    var before =
        walk(
            session,
            principal,
            durable,
            retiring,
            resource,
            environment,
            validAt,
            knownAt,
            k,
            candidateLimit,
            depth,
            factCap);
    var after =
        walk(
            session,
            principal,
            durable,
            List.of(proposed),
            resource,
            environment,
            validAt,
            knownAt,
            k,
            candidateLimit,
            depth,
            factCap);
    if (before == null || after == null) {
      return finish(
          report,
          "snapshot_moved",
          "The durable snapshot changed while the impact was"
              + " being computed; an impact assembled across two states describes neither.",
          List.of(),
          List.of(),
          false);
    }

    var losing = new ArrayList<Map<String, Object>>();
    for (var found : before.facts().entrySet()) {
      if (!after.facts().containsKey(found.getKey())) losing.add(found.getValue().describe());
    }
    var gaining = new ArrayList<Map<String, Object>>();
    for (var found : after.facts().entrySet()) {
      if (!before.facts().containsKey(found.getKey())) gaining.add(found.getValue().describe());
    }
    report.put("retiringValues", List.copyOf(retiring));
    report.put("depth", depth);
    return finish(
        report,
        losing.isEmpty() ? "no_reachable_loss" : "retires_reachable_facts",
        losing.isEmpty()
            ? "The retired value carried no further reachable facts within the searched depth."
            : "Facts below are reachable through the retired value and not through the proposed"
                + " one; within the searched depth they leave the answerable set.",
        losing,
        gaining,
        before.truncated() || after.truncated());
  }

  private Map<String, Object> finish(
      LinkedHashMap<String, Object> report,
      String outcome,
      String explanation,
      List<Map<String, Object>> losing,
      List<Map<String, Object>> gaining,
      boolean truncated) {
    report.put("outcome", outcome);
    report.put("explanation", explanation);
    report.put("losingCount", losing.size());
    report.put("gainingCount", gaining.size());
    report.put("losing", List.copyOf(losing));
    report.put("gaining", List.copyOf(gaining));
    report.put("truncated", truncated);
    if (truncated) {
      report.put(
          "truncationNote",
          "A work cap was reached, so this is the impact visible within the bounds searched and"
              + " not necessarily all of it.");
    }
    return StructuredData.copyMap(report);
  }

  /**
   * Facts reachable from the seeds, one declared relation at a time over a fixed snapshot.
   *
   * <p>Returns null if the durable snapshot moves, for the same reason the answerer does: a walk
   * assembled across two states is a walk over neither.
   */
  private Walk walk(
      GuardedMemorySession session,
      Principal principal,
      Map<String, Object> durable,
      Collection<String> seeds,
      String resource,
      String environment,
      long validAt,
      long knownAt,
      int k,
      int candidateLimit,
      int depth,
      int factCap) {
    var facts = new LinkedHashMap<String, Reached>();
    var visited = new LinkedHashSet<String>();
    var frontier = new ArrayList<>(seeds);
    boolean truncated = false;
    for (int round = 0; round < depth && !frontier.isEmpty(); round++) {
      var next = new LinkedHashSet<String>();
      int considered = 0;
      for (String node : frontier) {
        if (considered++ >= DEFAULT_ENTITIES_PER_ROUND) {
          truncated = true;
          break;
        }
        if (!visited.add(node)) continue;
        for (String relation : catalog.relationsOf(node, resource, environment)) {
          if (facts.size() >= factCap) {
            truncated = true;
            break;
          }
          if (!durable.equals(session.snapshot(principal))) return null;
          for (var support :
              currentSupport(
                  session,
                  principal,
                  node,
                  relation,
                  resource,
                  environment,
                  validAt,
                  knownAt,
                  k,
                  candidateLimit)) {
            facts.put(support.id(), support);
            if (support.value() != null && !support.value().isBlank()) {
              next.add(catalog.canonicalEntity(support.value()));
            }
          }
        }
      }
      frontier = new ArrayList<>(next);
      frontier.removeAll(visited);
    }
    return new Walk(facts, truncated);
  }

  /** The store's current support for one key, read through the guarded scoped path. */
  private List<Reached> currentSupport(
      GuardedMemorySession session,
      Principal principal,
      String entity,
      String relation,
      String resource,
      String environment,
      long validAt,
      long knownAt,
      int k,
      int candidateLimit) {
    String key = catalog.key(entity, relation, resource, environment);
    var descriptor = catalog.settings().contract().descriptors().get(key);
    if (descriptor == null) return List.of();
    var query =
        new TemporalQuery(
            entity + " " + relation, validAt, knownAt, k, candidateLimit, "alias_bm25");
    var packet =
        session.retrieveScoped(
            principal,
            new ScopedTemporalQuery(
                query, catalog.settings().contract().catalogVersion(), descriptor));
    if (!"support_available".equals(packet.get("status"))) return List.of();
    var found = new ArrayList<Reached>();
    if (!(packet.get("current_support") instanceof List<?> support)) return List.of();
    for (Object element : support) {
      var item = object(element);
      String id = string(item.get("id"));
      if (id == null) continue;
      found.add(
          new Reached(id, entity, relation, string(item.get("value")), string(item.get("text"))));
    }
    return List.copyOf(found);
  }

  private static Map<String, Object> object(Object value) {
    return value instanceof Map<?, ?> map
        ? map.entrySet().stream()
            .filter(e -> e.getKey() instanceof String)
            .collect(
                LinkedHashMap::new,
                (m, e) -> m.put((String) e.getKey(), e.getValue()),
                LinkedHashMap::putAll)
        : Map.of();
  }

  private static String string(Object value) {
    return value instanceof String text && !text.isBlank() ? text.strip() : null;
  }

  private static String required(Map<String, Object> request, String field) {
    String value = string(request.get(field));
    if (value == null) throw new IllegalArgumentException("Required nonempty field: " + field);
    return value;
  }

  private static String optional(Map<String, Object> request, String field) {
    return string(request.get(field));
  }

  private static long number(Object value) {
    return value instanceof Number found ? found.longValue() : 0L;
  }
}
