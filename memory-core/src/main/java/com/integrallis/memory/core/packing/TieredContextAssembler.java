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
package com.integrallis.memory.core.packing;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.packing.ContextTiers;
import com.integrallis.memory.api.packing.StoredContextSummary;
import com.integrallis.memory.api.packing.TieredContext;
import com.integrallis.memory.api.provenance.Attestation;
import com.integrallis.memory.api.text.TokenEstimator;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Fits full text, a current stored derivative, then a pointer under one exact rendered budget. */
public final class TieredContextAssembler {
  private final ContextTiers policy;
  private final int budget;
  private final TokenEstimator tokens;

  public TieredContextAssembler(ContextTiers policy, int budget, TokenEstimator tokens) {
    this.policy = Objects.requireNonNull(policy, "policy");
    if (!policy.enabled() || budget <= 0)
      throw new IllegalArgumentException(
          "tiered context needs an enabled policy and positive budget");
    this.budget = budget;
    this.tokens = Objects.requireNonNull(tokens, "tokens");
  }

  private record Rendered(MemoryRecord record, String tier, String line, boolean required) {}

  public TieredContext assemble(List<MemoryRecord> ranked, Set<String> required, String windowId) {
    Objects.requireNonNull(windowId, "windowId");
    if (!windowId.isEmpty() && (!policy.expand() || !windowId.matches("[0-9a-f-]{36}")))
      throw new IllegalArgumentException("invalid expansion window");
    Objects.requireNonNull(ranked, "ranked");
    Objects.requireNonNull(required, "required");
    var known = new LinkedHashMap<String, MemoryRecord>();
    String segment = null;
    for (var record : ranked) {
      if (segment == null) segment = record.scope().segmentKey();
      if (!segment.equals(record.scope().segmentKey())
          || known.putIfAbsent(record.id(), record) != null)
        throw new IllegalArgumentException("tiered window requires distinct IDs in one segment");
    }
    if (!known.keySet().containsAll(required))
      throw new IllegalArgumentException("required record missing");
    var chosen = new ArrayList<Rendered>();
    for (var record : ranked)
      if (required.contains(record.id())) {
        chosen.add(full(record, true));
        if (cost(render(chosen, windowId)) > budget)
          throw new IllegalArgumentException("required full records exceed budget");
      }
    for (var record : ranked) {
      if (required.contains(record.id())) continue;
      var alternatives = new ArrayList<Rendered>();
      alternatives.add(full(record, false));
      if (policy.summaries())
        StoredContextSummary.of(record)
            .ifPresent(
                s ->
                    alternatives.add(
                        new Rendered(
                            record,
                            "summary",
                            "["
                                + record.id()
                                + "] [derived summary; model="
                                + s.model()
                                + "; prompt="
                                + s.promptVersion()
                                + "; source="
                                + s.sourceHash()
                                + "] "
                                + s.text(),
                            false)));
      if (policy.pointers())
        alternatives.add(
            new Rendered(
                record,
                "pointer",
                "[" + record.id() + "] [pointer] " + title(record.content()),
                false));
      for (var entry : alternatives) {
        chosen.add(entry);
        if (cost(render(chosen, windowId)) <= budget) break;
        chosen.removeLast();
      }
    }
    var text = render(chosen, windowId);
    var ids = new HashSet<String>();
    var entries =
        chosen.stream()
            .map(
                r -> {
                  ids.add(r.record().id());
                  return new TieredContext.Entry(r.record().id(), r.tier(), r.required());
                })
            .toList();
    return new TieredContext(
        text,
        budget,
        cost(text),
        entries,
        ranked.stream().map(MemoryRecord::id).filter(id -> !ids.contains(id)).toList());
  }

  private static Rendered full(MemoryRecord record, boolean required) {
    return new Rendered(
        record, "full", "[" + record.id() + "] [full] " + record.content(), required);
  }

  private static String title(String text) {
    var line = text.lines().filter(s -> !s.isBlank()).findFirst().orElse("").strip();
    return line.codePointCount(0, line.length()) <= 80
        ? line
        : line.substring(0, line.offsetByCodePoints(0, 80)) + "…";
  }

  private static String render(List<Rendered> chosen, String windowId) {
    if (chosen.isEmpty()) return "";
    var text = new StringBuilder(ContextAssembler.DEFAULT_HEADER);
    if (!windowId.isEmpty())
      text.append("\nExpansion window: ")
          .append(windowId)
          .append(" (memory_expand accepts issued IDs only).");
    var delivered = new HashSet<ContextAssembler.RecordKey>();
    chosen.stream()
        .filter(entry -> entry.tier().equals("full"))
        .forEach(entry -> delivered.add(ContextAssembler.key(entry.record())));
    for (var entry : chosen) {
      text.append("\n- ").append(entry.line());
      // A derivative is not itself the computation's attested output.
      if (entry.tier().equals("full"))
        Attestation.of(entry.record().metadata())
            .ifPresent(
                a ->
                    text.append(" [attested")
                        .append(a.computation().isEmpty() ? "" : ": " + a.computation())
                        .append(']'));
      text.append(ContextAssembler.currentVersionNote(entry.record()));
      text.append(ContextAssembler.missingCurrentVersionNote(entry.record(), delivered));
    }
    return text.toString();
  }

  private int cost(String text) {
    int cost = tokens.estimateTokens(text);
    if (cost < 0) throw new IllegalArgumentException("negative token estimate");
    return cost;
  }
}
