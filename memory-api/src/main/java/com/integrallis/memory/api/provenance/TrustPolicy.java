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
package com.integrallis.memory.api.provenance;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * How much a memory is believed, decided by where it arrived from.
 *
 * <p><b>The one rule that makes trust worth having: it is assigned by the receiver and never
 * claimed by the sender.</b> A {@link Trust} carried in a request payload is a number an attacker
 * chooses, and a system that honours it has built an elaborate way of asking a hostile party how
 * much to believe them. So this maps an <em>arrival</em> — which tenant, which ingestion source —
 * to a level, from configuration the caller cannot reach, and any level a payload happens to carry
 * is discarded before admission.
 *
 * <p><b>Keyed on the source of the content, not the writer of the record.</b> The attack this
 * defends against needs no write access: it induces the agent to store the poison itself, so the
 * writer's identity is the victim's identity and tells us nothing. What separates a page the agent
 * scraped from a payroll export is the pipeline that fetched it. Keying on the writer was the first
 * design here and a test caught it — two writers turned out to be two segments, which never meet,
 * so the gate could not have fired at all.
 *
 * <p>Nothing is trusted above {@link Trust#REPORTED} unless a deployment says so. That default
 * makes the supersession gate inert, which is correct: a gate that fires without anyone having
 * declared a system of record would be refusing corrections on the strength of a guess.
 *
 * <p>Scope is deliberately coarse — tenant and source, not per-document heuristics. Trust that
 * depends on the content of the thing being trusted is circular, and a "does this look
 * authoritative" classifier is precisely what an attacker writes against.
 */
@FunctionalInterface
public interface TrustPolicy {

  /**
   * The trust a memory earns by arriving here.
   *
   * @param tenant the namespace it arrived in
   * @param sourceId which ingestion path produced the text — a connector, a tool, the user typing
   * @return the level to record; never null
   */
  Trust trustFor(String tenant, String sourceId);

  /**
   * What this policy does, for {@code /config}.
   *
   * <p>Trust decides which claims may supersede which, so a benchmark arm that cannot see the trust
   * rules cannot say what it measured. Answered by the policy rather than derived from the
   * properties that built it: those two desynchronised once already, on the retrieval index, the
   * day a default changed.
   *
   * <p>Reports the <em>shape</em> of the rules — how many sources at each level — not the source
   * names. A deployment's connector inventory is its business, and this is an operator endpoint.
   */
  default String describe() {
    return "uniform(REPORTED)";
  }

  /** Everything is {@link Trust#REPORTED} — the default, and what runs unless configured. */
  static TrustPolicy uniform() {
    return new TrustPolicy() {
      @Override
      public Trust trustFor(String tenant, String sourceId) {
        return Trust.REPORTED;
      }

      @Override
      public String describe() {
        return "uniform(REPORTED)";
      }
    };
  }

  /**
   * A policy from configuration: sources named for a level get it, everyone else is {@link
   * Trust#REPORTED}.
   *
   * <p>Keys are {@code tenant/source} or bare {@code source} for any tenant. Matching is exact
   * rather than pattern-based, because a wildcard in a trust rule is a way to accidentally promote
   * something.
   *
   * @param rules source (or {@code tenant/source}) to level
   */
  static TrustPolicy of(Map<String, Trust> rules) {
    var index = new LinkedHashMap<String, Trust>();
    rules.forEach(
        (key, level) -> index.put(normalise(key), Objects.requireNonNull(level, "level")));
    if (index.isEmpty()) {
      return uniform();
    }
    var counts = new java.util.EnumMap<Trust, Integer>(Trust.class);
    index.values().forEach(level -> counts.merge(level, 1, Integer::sum));
    var summary =
        counts.entrySet().stream()
            .map(e -> e.getKey().declared() + "=" + e.getValue())
            .reduce((a, b) -> a + "," + b)
            .orElse("none");
    return new TrustPolicy() {
      @Override
      public Trust trustFor(String tenant, String sourceId) {
        var scoped = index.get(normalise(tenant + "/" + sourceId));
        if (scoped != null) {
          return scoped;
        }
        var bare = index.get(normalise(sourceId));
        return bare == null ? Trust.REPORTED : bare;
      }

      @Override
      public String describe() {
        return "rules[" + summary + "] default=REPORTED";
      }
    };
  }

  /**
   * Strips any trust a caller supplied, so the receiver's decision is the only one recorded.
   *
   * <p>Called on the way in, before the policy is consulted. Without it a payload could declare
   * itself {@link Trust#AUTHORITATIVE} and walk straight past the supersession gate the level
   * exists to enforce.
   *
   * @param metadata metadata as supplied by the caller
   * @return the same metadata with any declared trust removed
   */
  static Map<String, String> stripDeclaredTrust(Map<String, String> metadata) {
    if (metadata == null || !metadata.containsKey(Trust.TRUST_KEY)) {
      return metadata;
    }
    var cleaned = new LinkedHashMap<>(metadata);
    cleaned.remove(Trust.TRUST_KEY);
    return cleaned;
  }

  private static String normalise(String value) {
    return value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
  }
}
