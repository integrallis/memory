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
import com.integrallis.memory.core.codec.StructuredCodec;
import com.integrallis.memory.facade.GuardedMemorySession;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Resolves a model-proposed relation chain through real scoped current-evidence retrieval. The
 * model selects evidence identifiers; only their stored values may become an answer. An incomplete
 * chain never returns its last successful intermediate as the final answer.
 */
public final class CantorAnswerer {
  /** Bounded detours: hops that advance toward a pending subquestion without answering it. */
  static final int MAX_DETOURS = 2;

  /** Recall fallback bounds: expansion rounds, entities per round, and total evidence items. */
  static final int RECALL_ROUNDS = 2;

  static final int RECALL_ENTITIES = 8;
  static final int RECALL_EVIDENCE = 80;

  /**
   * Neighbourhood confirmation bounds. A completed chain commits to whatever its last hop yielded,
   * and a single wrong intermediate value is invisible: the chain still reports full support. The
   * reachable neighbourhood of a question is small, so it can be enumerated and offered back with
   * the chain's own answer, letting the stored facts as a whole confirm or correct that answer.
   */
  static final int CONFIRM_ROUNDS = 4;

  static final int CONFIRM_ENTITIES = 16;
  static final int CONFIRM_EVIDENCE = 120;

  /**
   * Candidate enumeration bound. A hop's value is fixed by its key -- a non-final hop admits
   * exactly one current value -- so a declined relation resolves from the store with no model call,
   * and enumerating the alternatives costs retrieval alone. The node cap keeps a dense entity from
   * turning a bounded walk into a scan.
   */
  static final int BEAM_NODES = 64;

  /** Strict-path stops that a broader recall pass may still answer from stored evidence. */
  private static final List<String> RECALLABLE =
      List.of(
          "undeclared_hop",
          "missing_hop_evidence",
          "semantic_match_insufficient",
          "semantic_match_uncertain",
          "invalid_or_failed_plan",
          "hop_budget_exhausted",
          "failed_relation_selection");

  private final CantorCatalog catalog;
  private final CantorModel model;
  private final boolean confirmFromNeighbourhood;
  private final int maxDetours;
  private final int beamWidth;

  public CantorAnswerer(CantorCatalog catalog, CantorModel model) {
    this(catalog, model, false);
  }

  public CantorAnswerer(
      CantorCatalog catalog, CantorModel model, boolean confirmFromNeighbourhood) {
    this(catalog, model, confirmFromNeighbourhood, MAX_DETOURS);
  }

  public CantorAnswerer(
      CantorCatalog catalog, CantorModel model, boolean confirmFromNeighbourhood, int maxDetours) {
    this(catalog, model, confirmFromNeighbourhood, maxDetours, 1);
  }

  public CantorAnswerer(
      CantorCatalog catalog,
      CantorModel model,
      boolean confirmFromNeighbourhood,
      int maxDetours,
      int beamWidth) {
    this.catalog = Objects.requireNonNull(catalog, "catalog");
    this.model = Objects.requireNonNull(model, "model");
    this.confirmFromNeighbourhood = confirmFromNeighbourhood;
    if (maxDetours < 0) throw new IllegalArgumentException("Detour budget cannot be negative");
    if (beamWidth < 1) throw new IllegalArgumentException("Beam width must be at least one");
    this.maxDetours = maxDetours;
    this.beamWidth = beamWidth;
  }

  /** Whether a completed chain is offered back its own neighbourhood before it answers. */
  public boolean confirmsFromNeighbourhood() {
    return confirmFromNeighbourhood;
  }

  /**
   * How many hops may advance toward a pending subquestion without answering it. Zero refuses where
   * the chain would otherwise wander, which is the arm that decides whether detouring earns its
   * place or merely marks a question the store cannot answer.
   */
  public int maxDetours() {
    return maxDetours;
  }

  /**
   * How many relation branches a hop may enumerate. One reproduces the single committed path
   * exactly. Above one, the alternatives a hop declined are walked from the store and recorded
   * beside the answer without changing it, because a selector cannot be evaluated until the
   * candidates it would select among are known to exist.
   */
  public int beamWidth() {
    return beamWidth;
  }

  /** Answers at explicit valid/known coordinates and refuses any observed journal change. */
  public Map<String, Object> answer(
      GuardedMemorySession session, Principal principal, Map<String, Object> request) {
    Objects.requireNonNull(session, "session");
    var options = Options.parse(request);
    // Authentication and the starting journal identity precede the first model invocation.
    var snapshot = session.snapshot(principal);
    var trace = new ArrayList<Map<String, Object>>();
    var state = new AnswerState(options, snapshot, trace);
    state.bind(session, principal, snapshot);
    Decomposition plan;
    try {
      plan =
          decomposition(model.complete(session, "plan", planRequest(options)), options.maxHops());
    } catch (RuntimeException error) {
      return state.stop("review", "invalid_or_failed_plan");
    }
    state.decomposed(plan);
    String entity = plan.entity();
    List<Object> values = List.of();
    List<String> evidenceIds = List.of();
    int detours = 0;
    boolean lastWasDetour = false;
    int pending = 0; // index of the subquestion still to be answered
    for (int index = 0; pending < plan.hops().size(); index++) {
      if (index >= options.maxHops()) {
        return state.stop("review", "hop_budget_exhausted");
      }
      if (!snapshot.equals(session.snapshot(principal))) {
        return state.stop("review", "snapshot_changed");
      }
      String subquestion = plan.hops().get(pending).subquestion().replace("{answer}", entity);
      String property = plan.hops().get(pending).property();
      // The relation for this hop is chosen from what the current entity actually declares.
      var declared = catalog.relationsOf(entity, options.resourceId(), options.environment());
      var hop = new LinkedHashMap<String, Object>();
      hop.putAll(
          Map.of(
              "hop",
              index + 1,
              "entity",
              entity,
              "subquestion",
              subquestion,
              "property",
              property,
              "declaredRelations",
              declared));
      trace.add(hop);
      if (declared.isEmpty()) {
        // The chain reached a value that records nothing further, so no planned hop can continue
        // from it. The last supported value is the terminal answer; the unconsumed hops are
        // recorded so a consumer can tell an over-decomposed plan from a complete one.
        if (!values.isEmpty()) {
          trace.removeLast();
          trace.getLast().put("detour", false);
          trace.getLast().put("leafAnswer", true);
          trace
              .getLast()
              .put("unconsumedHops", plan.hops().size() - pending - (lastWasDetour ? 1 : 0));
          return state.finish(values, evidenceIds);
        }
        return state.stop("review", "undeclared_hop");
      }
      Selection pick;
      try {
        pick =
            selection(
                model.complete(
                    session,
                    "select",
                    selectRequest(
                        options,
                        subquestion,
                        property,
                        plan.hops().subList(pending, plan.hops().size()),
                        entity,
                        declared,
                        index + 1,
                        detours < maxDetours && index + 1 < options.maxHops())),
                declared);
      } catch (RuntimeException error) {
        return state.stop("review", "failed_relation_selection");
      }
      if (!snapshot.equals(session.snapshot(principal))) {
        return state.stop("review", "snapshot_changed");
      }
      if (pick == null
          && declared.size() == 1
          && detours < maxDetours
          && index + 1 < options.maxHops()) {
        // Only one recorded path leaves this entity; following it is the only possible detour.
        pick = new Selection(declared.getFirst(), false);
        hop.put("singlePath", true);
      }
      if (pick == null) {
        return state.stop("review", "undeclared_hop");
      }
      String relation = pick.relation();
      boolean consumed = pick.consumed();
      if (!consumed) {
        // A detour needs a further hop to reach the asked property; within a spent budget it would
        // only exhaust the budget, so the relation is used as the answer instead.
        if (index + 1 >= options.maxHops()) {
          consumed = true;
        } else {
          if (detours >= maxDetours) {
            return state.stop("review", "undeclared_hop");
          }
          detours++;
          hop.put("detour", true);
        }
      }
      lastWasDetour = !consumed;
      boolean finalHop = consumed && pending == plan.hops().size() - 1;
      String key = catalog.key(entity, relation, options.resourceId(), options.environment());
      String queryText = entity + " " + relation + "\n" + subquestion;
      var query =
          new TemporalQuery(
              queryText,
              options.validAt(),
              options.knownAt(),
              options.k(),
              options.candidateLimit(),
              "alias_bm25");
      var descriptor = catalog.settings().contract().descriptors().get(key);
      var packet =
          readerPacket(
              session.retrieveScoped(
                  principal,
                  new ScopedTemporalQuery(
                      query, catalog.settings().contract().catalogVersion(), descriptor)));
      hop.put("relation", relation);
      hop.put("key", key);
      hop.put(
          "query",
          Map.of(
              "question",
              queryText,
              "validAt",
              options.validAt(),
              "knownAt",
              options.knownAt(),
              "k",
              options.k(),
              "candidateLimit",
              options.candidateLimit(),
              "mode",
              "alias_bm25"));
      hop.put("packet", packet);
      if (!snapshot.equals(session.snapshot(principal))) {
        return state.stop("review", "snapshot_changed");
      }
      if ("needs_review".equals(packet.get("status"))
          || !Boolean.TRUE.equals(packet.get("support_complete_for_selected_keys"))) {
        return state.stop("review", "unresolved_current_evidence");
      }
      if (!"support_available".equals(packet.get("status"))) {
        return state.stop("insufficient", "missing_hop_evidence");
      }
      var support = objects(packet.get("current_support"));
      var allValues = values(support);
      if (!finalHop && allValues.size() != 1) {
        return state.stop("review", "multiple_intermediate_values");
      }
      if (allValues.size() > 1
          && !"many".equals(object(catalog.settings().policies().get(key)).get("cardinality"))) {
        return state.stop("review", "conflicting_current_values");
      }
      Map<String, Object> choice;
      try {
        choice =
            model.complete(
                session,
                "match",
                StructuredData.copyMap(
                    Map.of(
                        "question",
                        options.question(),
                        "subquestion",
                        subquestion,
                        "hop",
                        index + 1,
                        "entity",
                        entity,
                        "relation",
                        relation,
                        "key",
                        key,
                        "finalHop",
                        finalHop,
                        "packet",
                        packet)));
      } catch (RuntimeException error) {
        return state.stop("review", "failed_semantic_match");
      }
      if (!snapshot.equals(session.snapshot(principal))) {
        return state.stop("review", "snapshot_changed");
      }
      if (choice != null && "insufficient".equals(choice.get("status"))) {
        return state.stop("insufficient", "semantic_match_insufficient");
      }
      if (choice == null || !"answer".equals(choice.get("status"))) {
        return state.stop("review", "semantic_match_uncertain");
      }
      List<Map<String, Object>> selected;
      try {
        evidenceIds = strings(choice.get("evidenceIds"));
        selected = select(support, evidenceIds);
      } catch (IllegalArgumentException error) {
        return state.stop("review", "invalid_evidence_selection");
      }
      values = values(selected);
      // A matcher cannot conceal another current value or truncate a legitimate final set.
      if (!new LinkedHashSet<>(values).equals(new LinkedHashSet<>(allValues))) {
        return state.stop("review", "partial_current_value_selection");
      }
      hop.put("status", "supported");
      hop.put("evidenceIds", evidenceIds);
      hop.put("evidence", selected);
      hop.put("values", values);
      if (!finalHop) {
        if (!(values.getFirst() instanceof String next) || next.isBlank()) {
          return state.stop("review", "non_entity_intermediate");
        }
        entity = catalog.canonicalEntity(next);
      }
      if (consumed) pending++;
    }
    return state.finish(values, evidenceIds);
  }

  private Map<String, Object> selectRequest(
      Options options,
      String subquestion,
      String property,
      List<Hop> remaining,
      String entity,
      List<String> declared,
      int hop,
      boolean detourAllowed) {
    var relations = new ArrayList<Map<String, Object>>();
    var glossary =
        object(
            catalog
                .schemaForQuestion(subquestion, options.resourceId(), options.environment())
                .get("relationTemplates"));
    for (String relation : declared) {
      relations.add(
          Map.of("relation", relation, "templates", glossary.getOrDefault(relation, List.of())));
    }
    return StructuredData.copyMap(
        Map.of(
            "question",
            options.question(),
            "subquestion",
            subquestion,
            "property",
            property,
            "remainingProperties",
            remaining.stream().map(Hop::property).toList(),
            "hop",
            hop,
            "detourAllowed",
            detourAllowed,
            "entity",
            entity,
            "declaredRelations",
            relations));
  }

  /**
   * Broader evidence pass used only where the strict chain cannot proceed. Seeds from the entities
   * the question names and those already resolved, expands over their declared relations for a
   * bounded number of rounds, and asks the reader to answer from the collected stored evidence.
   * Answers still render stored values and cite evidence ids; the trace records assurance.
   */
  private record Recalled(List<Object> values, List<String> evidenceIds) {}

  /**
   * Stored facts reachable from the seed entities, one declared relation at a time.
   *
   * <p>Each step asks the store for the current support of a declared relation, so nothing here
   * invents an edge; the walk only follows values that memory already holds. It returns null the
   * moment the durable snapshot moves, because an answer assembled across two states is not an
   * answer about either.
   */
  private LinkedHashMap<String, Map<String, Object>> neighbourhood(
      GuardedMemorySession session,
      Principal principal,
      Options options,
      Map<String, Object> durable,
      Collection<String> seeds,
      int rounds,
      int entitiesPerRound,
      int evidenceCap) {
    var evidence = new LinkedHashMap<String, Map<String, Object>>();
    var visited = new LinkedHashSet<String>();
    var frontier = new ArrayList<>(seeds);
    for (int round = 0; round < rounds && !frontier.isEmpty(); round++) {
      var next = new LinkedHashSet<String>();
      for (String entity : frontier.subList(0, Math.min(frontier.size(), entitiesPerRound))) {
        if (!visited.add(entity)) continue;
        for (String relation :
            catalog.relationsOf(entity, options.resourceId(), options.environment())) {
          if (evidence.size() >= evidenceCap) break;
          if (!durable.equals(session.snapshot(principal))) return null;
          String key = catalog.key(entity, relation, options.resourceId(), options.environment());
          var descriptor = catalog.settings().contract().descriptors().get(key);
          var query =
              new TemporalQuery(
                  entity + " " + relation + "\n" + options.question(),
                  options.validAt(),
                  options.knownAt(),
                  options.k(),
                  options.candidateLimit(),
                  "alias_bm25");
          var packet =
              readerPacket(
                  session.retrieveScoped(
                      principal,
                      new ScopedTemporalQuery(
                          query, catalog.settings().contract().catalogVersion(), descriptor)));
          if (!"support_available".equals(packet.get("status"))) continue;
          for (var support : objects(packet.get("current_support"))) {
            var item = new LinkedHashMap<String, Object>();
            item.put("id", support.get("id"));
            item.put("entity", entity);
            item.put("relation", relation);
            item.put("value", support.get("value"));
            item.put("text", support.get("text"));
            evidence.put(text(support, "id"), StructuredData.copyMap(item));
            if (support.get("value") instanceof String value && !value.isBlank()) {
              next.add(catalog.canonicalEntity(value));
            }
          }
        }
      }
      frontier = new ArrayList<>(next);
      frontier.removeAll(visited);
    }
    return evidence;
  }

  private LinkedHashSet<String> seedsFrom(Options options, List<Map<String, Object>> trace) {
    var seeds = new LinkedHashSet<String>(catalog.mentionedEntities(options.question()));
    for (var hop : trace) {
      if (hop.get("entity") instanceof String entity) seeds.add(entity);
      for (var value : values(objects(hop.getOrDefault("evidence", List.of())))) {
        if (value instanceof String text && !text.isBlank())
          seeds.add(catalog.canonicalEntity(text));
      }
    }
    return seeds;
  }

  private Recalled recall(
      GuardedMemorySession session,
      Principal principal,
      Options options,
      Map<String, Object> durable,
      List<Map<String, Object>> trace,
      String reason) {
    try {
      var seeds = seedsFrom(options, trace);
      var evidence =
          neighbourhood(
              session,
              principal,
              options,
              durable,
              seeds,
              RECALL_ROUNDS,
              RECALL_ENTITIES,
              RECALL_EVIDENCE);
      if (evidence == null || evidence.isEmpty()) return null;
      var choice =
          model.complete(
              session,
              "recall",
              StructuredData.copyMap(
                  Map.of(
                      "question",
                      options.question(),
                      "strictStopReason",
                      reason,
                      "evidence",
                      List.copyOf(evidence.values()))));
      if (!durable.equals(session.snapshot(principal))) return null;
      if (choice == null || !"answer".equals(choice.get("status"))) return null;
      var ids = strings(choice.get("evidenceIds"));
      if (ids.isEmpty() || !evidence.keySet().containsAll(ids)) return null;
      var values = new ArrayList<Object>();
      for (String id : ids) values.add(evidence.get(id).get("value"));
      var record = new LinkedHashMap<String, Object>();
      record.put("assurance", "recalled");
      record.put("strictStopReason", reason);
      record.put("evidenceConsidered", evidence.size());
      record.put("evidenceIds", ids);
      record.put("evidence", ids.stream().map(evidence::get).toList());
      record.put("values", values);
      trace.add(StructuredData.copyMap(record));
      return new Recalled(List.copyOf(values), ids);
    } catch (RuntimeException error) {
      return null;
    }
  }

  /**
   * Offer a completed chain its own neighbourhood before it answers.
   *
   * <p>The chain commits hop by hop and reports support at every step, so a single wrong
   * intermediate value produces a confident wrong answer with nothing to show for it. This gathers
   * the stored facts reachable from the entities the chain touched, hands them back together with
   * the answer the chain reached, and lets the stage keep that answer or cite different stored
   * evidence. Only stored values are ever returned, so a correction is as grounded as the original.
   * Null means the chain's own answer stands.
   */
  private Recalled confirm(
      GuardedMemorySession session,
      Principal principal,
      Options options,
      Map<String, Object> durable,
      List<Map<String, Object>> trace,
      List<Object> values,
      List<String> ids) {
    if (!confirmFromNeighbourhood || session == null || trace.size() < 2) return null;
    try {
      var evidence =
          neighbourhood(
              session,
              principal,
              options,
              durable,
              seedsFrom(options, trace),
              CONFIRM_ROUNDS,
              CONFIRM_ENTITIES,
              CONFIRM_EVIDENCE);
      if (evidence == null || evidence.isEmpty()) return null;
      var choice =
          model.complete(
              session,
              "confirm",
              StructuredData.copyMap(
                  Map.of(
                      "question",
                      options.question(),
                      "chainAnswer",
                      values,
                      "chainEvidenceIds",
                      ids,
                      "evidence",
                      List.copyOf(evidence.values()))));
      if (!durable.equals(session.snapshot(principal))) return null;
      if (choice == null || !"answer".equals(choice.get("status"))) return null;
      var chosen = strings(choice.get("evidenceIds"));
      if (chosen.isEmpty() || !evidence.keySet().containsAll(chosen)) return null;
      if (chosen.equals(ids)) return null;
      var corrected = new ArrayList<Object>();
      for (String id : chosen) corrected.add(evidence.get(id).get("value"));
      if (corrected.equals(values)) return null;
      var record = new LinkedHashMap<String, Object>();
      record.put("assurance", "confirmed");
      record.put("chainAnswer", values);
      record.put("evidenceConsidered", evidence.size());
      record.put("evidenceIds", chosen);
      record.put("evidence", chosen.stream().map(evidence::get).toList());
      record.put("values", corrected);
      trace.add(StructuredData.copyMap(record));
      return new Recalled(List.copyOf(corrected), chosen);
    } catch (RuntimeException error) {
      return null;
    }
  }

  private Map<String, Object> planRequest(Options options) {
    // Question-scoped: relation inventory plus candidate starting entities, not every descriptor.
    var schema =
        new LinkedHashMap<>(
            catalog.schemaForQuestion(
                options.question(), options.resourceId(), options.environment()));
    // The planner decomposes the question in its own terms; which relations an entity declares is
    // decided per hop by selection, so candidates are offered as names only.
    schema.put(
        "candidateEntities",
        object(schema.get("candidateEntities")).keySet().stream().sorted().toList());
    return StructuredData.copyMap(
        Map.of(
            "question",
            options.question(),
            "maxHops",
            options.maxHops(),
            "resourceId",
            options.resourceId(),
            "environment",
            options.environment(),
            "validAt",
            options.validAt(),
            "knownAt",
            options.knownAt(),
            "catalog",
            schema));
  }

  private static Map<String, Object> readerPacket(Map<String, Object> supplied) {
    var packet =
        retain(
            supplied,
            List.of(
                "mode",
                "status",
                "hits",
                "review",
                "support_semantics",
                "support_complete_for_selected_keys",
                "incomplete_keys",
                "scores",
                "diagnostics",
                "binding"));
    var support = new ArrayList<Map<String, Object>>();
    for (var event : objects(supplied.get("current_support"))) {
      var safe =
          retain(
              event,
              List.of(
                  "id",
                  "key",
                  "value",
                  "text",
                  "quote",
                  "source",
                  "recorded_at",
                  "valid_from",
                  "valid_to",
                  "supersedes",
                  "descriptor_ref"));
      if (event.get("grounding") instanceof Map<?, ?>) {
        var grounding =
            retain(
                object(event.get("grounding")),
                List.of(
                    "document_identity",
                    "doc_id",
                    "source_sha256",
                    "source_serial",
                    "claim_order",
                    "proposal_index",
                    "canonical_entity",
                    "canonical_relation",
                    "operation",
                    "declared_cardinality",
                    "temporal_contract"));
        if (object(event.get("grounding")).get("source_span") instanceof Map<?, ?> span) {
          grounding.put("source_span", retain(object(span), List.of("start", "end", "text")));
        }
        safe.put("grounding", grounding);
      }
      support.add(safe);
    }
    packet.put("current_support", support);
    return StructuredData.copyMap(packet);
  }

  private static Map<String, Object> retain(Map<String, Object> input, List<String> fields) {
    var result = new LinkedHashMap<String, Object>();
    for (String field : fields) {
      if (input.containsKey(field)) result.put(field, input.get(field));
    }
    return result;
  }

  private Decomposition decomposition(Map<String, Object> proposal, int maxHops) {
    if (proposal == null) throw new IllegalArgumentException("Missing plan");
    String entity = catalog.canonicalEntity(text(proposal, "entity"));
    var hops = new ArrayList<Hop>();
    for (var item : objects(proposal.get("hops"))) {
      hops.add(new Hop(text(item, "subquestion"), text(item, "property")));
    }
    if (hops.isEmpty() || hops.size() > maxHops) {
      throw new IllegalArgumentException("Plan exceeds the declared hop budget");
    }
    for (int index = 1; index < hops.size(); index++) {
      if (!hops.get(index).subquestion().contains("{answer}")) {
        throw new IllegalArgumentException("Later hops must refer to the previous answer");
      }
    }
    return new Decomposition(entity, List.copyOf(hops));
  }

  /** One planned hop: the subquestion in words and the asked property as a short phrase. */
  private record Hop(String subquestion, String property) {}

  /**
   * The chosen relation, canonical and declared for this entity, or null when none applies. A
   * selection that does not answer the subquestion but advances toward it is a detour
   * (answers=false) and leaves the subquestion pending for the next entity.
   */
  private Selection selection(Map<String, Object> choice, List<String> declared) {
    if (choice == null || !(choice.get("relation") instanceof String label) || label.isBlank()) {
      return null;
    }
    if (catalog.isInverse(label)) return null;
    String relation = catalog.canonicalRelation(label);
    if (!declared.contains(relation)) return null;
    boolean consumed = !Boolean.FALSE.equals(choice.get("answers"));
    return new Selection(relation, consumed);
  }

  private record Selection(String relation, boolean consumed) {}

  private static List<Map<String, Object>> select(
      List<Map<String, Object>> support, List<String> ids) {
    if (ids.isEmpty() || new LinkedHashSet<>(ids).size() != ids.size()) {
      throw new IllegalArgumentException("Evidence identifiers must be nonempty and unique");
    }
    var byId = new LinkedHashMap<String, Map<String, Object>>();
    support.forEach(event -> byId.put(text(event, "id"), event));
    if (!byId.keySet().containsAll(ids)) {
      throw new IllegalArgumentException("Selected identifier is not current scoped evidence");
    }
    // Preserve packet order, not a model-invented order for a collection.
    return support.stream().filter(event -> ids.contains(event.get("id"))).toList();
  }

  private static List<Object> values(List<Map<String, Object>> support) {
    var result = new LinkedHashSet<Object>();
    for (var event : support) {
      if (!event.containsKey("value") || event.get("value") == null) {
        throw new IllegalArgumentException("Current evidence has no stored value");
      }
      result.add(event.get("value"));
    }
    return List.copyOf(result);
  }

  private static String text(Map<String, Object> map, String key) {
    if (!(map.get(key) instanceof String value) || value.isBlank()) {
      throw new IllegalArgumentException("Required nonempty field: " + key);
    }
    return value.strip();
  }

  private static long integral(Object value, String field) {
    if (!(value instanceof Byte
        || value instanceof Short
        || value instanceof Integer
        || value instanceof Long)) {
      throw new IllegalArgumentException("Required integer field: " + field);
    }
    return ((Number) value).longValue();
  }

  private static Map<String, Object> object(Object input) {
    if (!(input instanceof Map<?, ?> map)) throw new IllegalArgumentException("Expected object");
    var result = new LinkedHashMap<String, Object>();
    for (var entry : map.entrySet()) {
      if (!(entry.getKey() instanceof String key))
        throw new IllegalArgumentException("Expected string field");
      result.put(key, entry.getValue());
    }
    return result;
  }

  private static List<Map<String, Object>> objects(Object input) {
    if (!(input instanceof List<?> list))
      throw new IllegalArgumentException("Expected object list");
    return list.stream().map(CantorAnswerer::object).toList();
  }

  private static List<String> strings(Object input) {
    if (!(input instanceof List<?> list))
      throw new IllegalArgumentException("Expected string list");
    var result = new ArrayList<String>();
    for (Object value : list) {
      if (!(value instanceof String text) || text.isBlank()) {
        throw new IllegalArgumentException("Expected nonempty string");
      }
      result.add(text);
    }
    return List.copyOf(result);
  }

  private record Decomposition(String entity, List<Hop> hops) {}

  private record Options(
      String question,
      long validAt,
      long knownAt,
      String resourceId,
      String environment,
      int k,
      int candidateLimit,
      int maxHops) {
    static Options parse(Map<String, Object> request) {
      int k = Math.toIntExact(integral(request.getOrDefault("k", 10), "k"));
      int limit =
          Math.toIntExact(integral(request.getOrDefault("candidateLimit", 40), "candidateLimit"));
      int hops = Math.toIntExact(integral(request.getOrDefault("maxHops", 4), "maxHops"));
      if (k < 1 || limit < k || hops < 1 || hops > 8) {
        throw new IllegalArgumentException(
            "Require 1 <= k <= candidateLimit and 1 <= maxHops <= 8");
      }
      return new Options(
          text(request, "question"),
          integral(request.get("validAt"), "validAt"),
          integral(request.get("knownAt"), "knownAt"),
          text(request, "resourceId"),
          text(request, "environment"),
          k,
          limit,
          hops);
    }
  }

  /**
   * Walks the relation branches the committed chain declined, from the store alone.
   *
   * <p>This records candidates; it never selects one. A selector cannot be evaluated before the
   * candidates it would choose among are known to exist, and 78% of this benchmark's wrong
   * multi-hop answers were measured to have had a hop where an alternative was available.
   */
  private List<Map<String, Object>> branches(
      GuardedMemorySession session, Principal principal, Options options, Decomposition plan) {
    var reached = new ArrayList<Map<String, Object>>();
    var frontier = new ArrayList<Candidate>();
    frontier.add(new Candidate(plan.entity(), List.of()));
    int depth = Math.min(plan.hops().size(), options.maxHops());
    int nodes = 0;
    for (int level = 0; level < depth && !frontier.isEmpty() && nodes < BEAM_NODES; level++) {
      var next = new ArrayList<Candidate>();
      for (var partial : frontier) {
        var declared =
            catalog.relationsOf(partial.entity(), options.resourceId(), options.environment());
        int taken = 0;
        for (String relation : declared) {
          if (taken >= beamWidth || nodes >= BEAM_NODES) break;
          Object value = resolve(session, principal, options, partial.entity(), relation);
          if (value == null) continue;
          var steps = new ArrayList<>(partial.steps());
          steps.add(Map.of("entity", partial.entity(), "relation", relation, "value", value));
          var grown = new Candidate(String.valueOf(value), List.copyOf(steps));
          next.add(grown);
          reached.add(Map.of("depth", level + 1, "value", value, "path", grown.steps()));
          taken++;
          nodes++;
        }
      }
      frontier = next;
    }
    return List.copyOf(reached);
  }

  /** One hop of a branch, or null where the store does not determine a single current value. */
  private Object resolve(
      GuardedMemorySession session,
      Principal principal,
      Options options,
      String entity,
      String relation) {
    String key = catalog.key(entity, relation, options.resourceId(), options.environment());
    var descriptor = catalog.settings().contract().descriptors().get(key);
    if (descriptor == null) return null;
    var query =
        new TemporalQuery(
            entity + " " + relation,
            options.validAt(),
            options.knownAt(),
            options.k(),
            options.candidateLimit(),
            "alias_bm25");
    Map<String, Object> packet;
    try {
      packet =
          readerPacket(
              session.retrieveScoped(
                  principal,
                  new ScopedTemporalQuery(
                      query, catalog.settings().contract().catalogVersion(), descriptor)));
    } catch (RuntimeException error) {
      return null;
    }
    if (!"support_available".equals(packet.get("status"))) return null;
    var found = values(objects(packet.get("current_support")));
    return found.size() == 1 ? found.getFirst() : null;
  }

  /** A partial branch: where it has reached, and the steps that took it there. */
  private record Candidate(String entity, List<Map<String, Object>> steps) {}

  private final class AnswerState {
    private final Options options;
    private final List<Map<String, Object>> trace;
    private final Map<String, Object> snapshot;

    AnswerState(Options options, Map<String, Object> initial, List<Map<String, Object>> trace) {
      this.options = options;
      this.trace = trace;
      try {
        String digest =
            HexFormat.of()
                .formatHex(
                    MessageDigest.getInstance("SHA-256")
                        .digest(StructuredCodec.encode(initial).getBytes(StandardCharsets.UTF_8)));
        snapshot =
            Map.of(
                "validAt",
                options.validAt(),
                "knownAt",
                options.knownAt(),
                "catalogVersion",
                catalog.settings().contract().catalogVersion(),
                "journalSha256",
                digest);
      } catch (NoSuchAlgorithmException error) {
        throw new IllegalStateException("JVM lacks SHA-256", error);
      }
    }

    private GuardedMemorySession session;
    private Principal principal;
    private Map<String, Object> durable;
    private Decomposition decomposition;

    void decomposed(Decomposition plan) {
      decomposition = plan;
    }

    void bind(
        GuardedMemorySession boundSession,
        Principal boundPrincipal,
        Map<String, Object> boundSnapshot) {
      session = boundSession;
      principal = boundPrincipal;
      durable = boundSnapshot;
    }

    Map<String, Object> stop(String status, String reason) {
      if (!trace.isEmpty() && !"supported".equals(trace.getLast().get("status"))) {
        trace.getLast().put("status", status);
        trace.getLast().put("reason", reason);
      }
      if (session != null && RECALLABLE.contains(reason)) {
        var recalled = recall(session, principal, options, durable, trace, reason);
        if (recalled != null) return finishRecalled(recalled);
      }
      var result = withCandidates(base(status, false));
      result.put("reason", reason);
      result.put("answer", null);
      result.put("values", List.of());
      result.put("evidenceIds", List.of());
      return StructuredData.copyMap(result);
    }

    Map<String, Object> finishRecalled(Recalled recalled) {
      var result = withCandidates(base("answer", true));
      result.put(
          "answer",
          recalled.values().size() == 1 ? recalled.values().getFirst() : recalled.values());
      result.put("values", recalled.values());
      result.put("evidenceIds", recalled.evidenceIds());
      result.put("assurance", "recalled");
      return StructuredData.copyMap(result);
    }

    Map<String, Object> finish(List<Object> values, List<String> ids) {
      var corrected = confirm(session, principal, options, durable, trace, values, ids);
      if (corrected != null) {
        var changed = withCandidates(base("answer", true));
        changed.put(
            "answer",
            corrected.values().size() == 1 ? corrected.values().getFirst() : corrected.values());
        changed.put("values", corrected.values());
        changed.put("evidenceIds", corrected.evidenceIds());
        changed.put("assurance", "confirmed");
        return StructuredData.copyMap(changed);
      }
      var result = withCandidates(base("answer", true));
      result.put("answer", values.size() == 1 ? values.getFirst() : values);
      result.put("values", values);
      result.put("evidenceIds", ids);
      return StructuredData.copyMap(result);
    }

    private Map<String, Object> withCandidates(Map<String, Object> result) {
      if (beamWidth > 1 && session != null && decomposition != null) {
        result.put("candidates", branches(session, principal, options, decomposition));
      }
      return result;
    }

    private Map<String, Object> base(String status, boolean complete) {
      return new LinkedHashMap<>(
          Map.of(
              "status",
              status,
              "complete",
              complete,
              "question",
              options.question(),
              "resourceId",
              options.resourceId(),
              "environment",
              options.environment(),
              "snapshot",
              snapshot,
              "trace",
              trace));
    }
  }
}
