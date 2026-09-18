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
package com.integrallis.memory.core.temporal;

import static com.integrallis.memory.core.temporal.TemporalFields.fields;
import static com.integrallis.memory.core.temporal.TemporalFields.object;
import static com.integrallis.memory.core.temporal.TemporalFields.objects;
import static com.integrallis.memory.core.temporal.TemporalFields.strings;
import static com.integrallis.memory.core.temporal.TemporalFields.time;

import com.integrallis.memory.api.temporal.StructuredData;
import com.integrallis.memory.api.temporal.TemporalQuery;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** One isolated query view; all memoized projections and diagnostics belong to this invocation. */
final class TemporalRetrieval {
  private final Map<String, Object> policies;
  private final TemporalQuery query;
  private final Set<String> explicitKeys;
  private final List<Map<String, Object>> admitted;
  private final List<EvidenceAdmission> pending;
  private final List<EvidenceAdmission> resolutions;
  private final Map<String, List<Map<String, Object>>> histories = new LinkedHashMap<>();
  private final Map<String, List<EvidenceAdmission>> pendingByKey = new LinkedHashMap<>();
  private final Map<String, Map<String, Object>> views = new LinkedHashMap<>();
  private final Map<String, Map<String, Object>> resolutionAudit = new LinkedHashMap<>();
  private final Map<String, Object> diagnostics;

  TemporalRetrieval(
      Map<String, Object> policies,
      Map<String, EvidenceAdmission> evidence,
      Map<String, EvidenceAdmission> decisions,
      TemporalQuery query) {
    this(policies, evidence, decisions, query, Set.of());
  }

  TemporalRetrieval(
      Map<String, Object> policies,
      Map<String, EvidenceAdmission> evidence,
      Map<String, EvidenceAdmission> decisions,
      TemporalQuery query,
      Set<String> explicitKeys) {
    this.policies = policies;
    this.query = query;
    this.explicitKeys = Set.copyOf(explicitKeys);
    var visible =
        evidence.values().stream()
            .filter(a -> time(a.event(), "recorded_at") <= query.knownAt())
            .toList();
    admitted =
        visible.stream()
            .filter(a -> a.status().equals("accepted"))
            .map(EvidenceAdmission::event)
            .toList();
    pending = visible.stream().filter(a -> a.status().equals("pending")).toList();
    resolutions =
        decisions.values().stream()
            .filter(a -> time(a.event(), "recorded_at") <= query.knownAt())
            .toList();
    for (var event : admitted) {
      histories.computeIfAbsent((String) event.get("key"), ignored -> new ArrayList<>()).add(event);
    }
    int unresolved = 0;
    for (var admission : pending) {
      if (admission.reviewKey() != null) {
        pendingByKey
            .computeIfAbsent(admission.reviewKey(), ignored -> new ArrayList<>())
            .add(admission);
      } else if (!(admission.event().get("key") instanceof String key)
          || !policies.containsKey(key)) {
        unresolved++;
      }
    }
    for (var decision : resolutions) {
      var audit = decision.audit(false);
      audit.put(
          "applicability", decision.status().equals("accepted") ? "not_evaluated" : "rejected");
      audit.put("applied_pending_ids", List.of());
      resolutionAudit.put((String) decision.event().get("id"), audit);
    }
    diagnostics =
        fields(
            "visible_events",
            visible.size(),
            "admitted_visible_events",
            admitted.size(),
            "pending_visible_events",
            pending.size(),
            "unresolved_pending_count",
            unresolved,
            "derived_review_routes",
            pending.stream().filter(a -> !a.routingBasis().isEmpty()).count(),
            "resolution_visibility_checks",
            decisions.size(),
            "resolution_checks",
            0,
            "replacement_survival_checks",
            0,
            "visibility_checks",
            evidence.size(),
            "metadata_records_indexed",
            visible.size(),
            "versions_inspected",
            0,
            "pending_checks",
            0,
            "policy_checks",
            0,
            "interval_checks",
            0,
            "supersession_checks",
            0,
            "documents_scored",
            0,
            "candidate_limit",
            query.candidateLimit(),
            "document_limit",
            query.k(),
            "rrf_k",
            60,
            "bm25_k1",
            1.2,
            "bm25_b",
            0.75,
            "tie_policy",
            "document_id_lexicographic");
  }

  Map<String, Object> retrieve(Map<String, double[]> vectors) {
    List<Map<String, Object>> corpus = admitted;
    if (query.mode().equals("projected")) {
      corpus =
          histories.keySet().stream()
              .sorted(TemporalFields::compareUnicode)
              .flatMap(key -> objects(project(key).get("survivors")).stream())
              .toList();
    }
    boolean bm25Only = query.mode().equals("alias_bm25");
    boolean aliases = query.mode().equals("alias") || bm25Only;
    var ranking =
        bm25Only
            ? HistoricalAliasRanking.rankBm25(corpus, query.question(), query.candidateLimit())
            : HistoricalAliasRanking.rank(
                corpus, query.question(), vectors, query.candidateLimit());
    if (bm25Only) {
      diagnostics.put("rrf_k", 0);
      diagnostics.put("ranking_mode", "bm25");
      diagnostics.put("channels_used", List.of("bm25"));
    }
    var anchors = HistoricalAliasRanking.ordered(ranking.scores(), query.candidateLimit());
    var index = new LinkedHashMap<String, Map<String, Object>>();
    admitted.forEach(event -> index.put((String) event.get("id"), event));
    var keys = new LinkedHashSet<String>();
    anchors.forEach(id -> keys.add((String) index.get(id).get("key")));
    keys.addAll(explicitKeys);
    diagnostics.putAll(
        fields(
            "documents_scored",
            corpus.size(),
            "bm25_documents_scored",
            corpus.size(),
            "dense_documents_scored",
            bm25Only ? 0 : corpus.size(),
            "anchor_ids",
            anchors,
            "selected_keys",
            List.copyOf(keys),
            "channel_candidates",
            ranking.channels()));
    var review = new ArrayList<Map<String, Object>>();
    var candidates = new LinkedHashMap<String, Double>();
    if (query.mode().equals("admitted_hybrid")) {
      anchors.forEach(id -> candidates.put(id, ranking.scores().get(id)));
    } else {
      for (String key : keys) {
        var view = project(key);
        if (view.get("status").equals("needs_review")) {
          review.add(
              fields("key", key, "status", view.get("status"), "reasons", view.get("reasons")));
          continue;
        }
        if (objects(view.get("survivors")).isEmpty()) {
          continue;
        }
        Double inherited =
            anchors.stream()
                .filter(id -> index.get(id).get("key").equals(key))
                .mapToDouble(id -> ranking.scores().get(id))
                .max()
                .orElse(0.0);
        for (var event : objects(view.get("survivors"))) {
          String id = (String) event.get("id");
          if (aliases || anchors.contains(id)) {
            candidates.put(id, aliases ? inherited : ranking.scores().get(id));
          }
        }
      }
    }
    var hits = HistoricalAliasRanking.ordered(candidates, query.k());
    var incomplete = new ArrayList<String>();
    if (!query.mode().equals("admitted_hybrid")) {
      var represented = new TreeSet<String>(TemporalFields::compareUnicode);
      hits.forEach(id -> represented.add((String) index.get(id).get("key")));
      // BM25 may select a key without a lexical match through an explicit resource binding.
      // Count entirely omitted selected keys as incomplete, not only partially returned keys.
      var completenessKeys = new TreeSet<String>(TemporalFields::compareUnicode);
      completenessKeys.addAll(bm25Only ? keys : represented);
      for (String key : completenessKeys) {
        var retained = new LinkedHashSet<Object>();
        hits.stream()
            .map(index::get)
            .filter(e -> e.get("key").equals(key))
            .forEach(e -> retained.add(e.get("value")));
        if (objects(project(key).get("survivors")).stream()
            .anyMatch(e -> !retained.contains(e.get("value")))) {
          incomplete.add(key);
          review.add(
              fields(
                  "key", key, "status", "needs_review", "reasons", List.of("incomplete_support")));
        }
      }
    }
    var scores = new LinkedHashMap<String, Double>();
    hits.forEach(id -> scores.put(id, candidates.get(id)));
    var pendingAudit =
        pending.stream()
            .map(
                a ->
                    fields(
                        "event",
                        a.event(),
                        "reasons",
                        a.reasons(),
                        "review_key",
                        a.reviewKey(),
                        "routing_basis",
                        a.routingBasis()))
            .toList();
    return StructuredData.copyMap(
        fields(
            "mode",
            query.mode(),
            "status",
            !review.isEmpty()
                ? "needs_review"
                : !hits.isEmpty() ? "support_available" : "empty_support",
            "hits",
            hits,
            "current_support",
            hits.stream().map(index::get).toList(),
            "review",
            review,
            "support_semantics",
            query.mode().equals("admitted_hybrid")
                ? "raw_admitted_history_control"
                : "projected_current",
            "support_complete_for_selected_keys",
            incomplete.isEmpty(),
            "incomplete_keys",
            incomplete,
            "audit_evidence",
            admitted,
            "pending_evidence",
            pendingAudit,
            "resolution_audit",
            List.copyOf(resolutionAudit.values()),
            "key_views",
            keys.stream().filter(views::containsKey).map(views::get).toList(),
            "scores",
            scores,
            "diagnostics",
            diagnostics));
  }

  private Map<String, Object> project(String key) {
    var cached = views.get(key);
    if (cached != null) {
      return cached;
    }
    var history = histories.getOrDefault(key, List.of());
    count("versions_inspected", history.size());
    var active = new ArrayList<Map<String, Object>>();
    var policy = object(policies.get(key));
    for (var event : history) {
      count("policy_checks", 1);
      count("interval_checks", 1);
      if (strings(policy.get("writers")).contains(event.get("source"))
          && TemporalFields.effective(event, query.validAt(), false)) {
        active.add(event);
      }
    }
    var defeated = new TreeSet<String>(TemporalFields::compareUnicode);
    for (var event : active) {
      var links = strings(event.get("supersedes"));
      count("supersession_checks", links.size());
      defeated.addAll(links);
    }
    var survivors = active.stream().filter(e -> !defeated.contains(e.get("id"))).toList();
    var survivorIds = new LinkedHashSet<String>();
    survivors.forEach(e -> survivorIds.add((String) e.get("id")));
    var resolved = resolve(key, survivorIds);
    var reasons = new TreeSet<String>();
    if (policy.get("cardinality").equals("one")
        && survivors.stream().map(e -> e.get("value")).distinct().count() > 1) {
      reasons.add("conflicting_current_values");
    }
    for (var admission : pendingByKey.getOrDefault(key, List.of())) {
      count("pending_checks", 1);
      if (!resolved.contains(admission.event().get("id"))
          && (admission.reasons().contains("uncertain_metadata")
              || TemporalFields.effective(admission.event(), query.validAt(), true))) {
        reasons.add("pending_authorized_metadata");
      }
    }
    var view =
        fields(
            "key",
            key,
            "status",
            !reasons.isEmpty() ? "needs_review" : !survivors.isEmpty() ? "current" : "empty",
            "reasons",
            List.copyOf(reasons),
            "survivors",
            survivors,
            "defeated_ids",
            List.copyOf(defeated),
            "resolved_pending_ids",
            List.copyOf(resolved));
    views.put(key, view);
    return view;
  }

  private Set<String> resolve(String key, Set<String> survivors) {
    var resolved = new TreeSet<String>(TemporalFields::compareUnicode);
    for (var resolution : resolutions) {
      var event = resolution.event();
      if (!resolution.status().equals("accepted") || !key.equals(event.get("key"))) {
        continue;
      }
      count("resolution_checks", 1);
      var audit = resolutionAudit.get(event.get("id"));
      if (!TemporalFields.effective(event, query.validAt(), false)) {
        audit.put("applicability", "outside_effective_interval");
        continue;
      }
      var replacements = strings(event.get("replacement_ids"));
      count("replacement_survival_checks", replacements.size());
      if (event.get("decision").equals("replace") && !survivors.containsAll(replacements)) {
        audit.put("applicability", "replacement_unavailable");
        continue;
      }
      var pendingIds = strings(event.get("pending_ids"));
      resolved.addAll(pendingIds);
      audit.put("applicability", "applied");
      audit.put("applied_pending_ids", pendingIds);
    }
    return resolved;
  }

  private void count(String name, long amount) {
    diagnostics.put(name, ((Number) diagnostics.get(name)).longValue() + amount);
  }
}
