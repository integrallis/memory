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
package com.integrallis.memory.server.trunk;

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.consolidation.Consolidation;
import com.integrallis.memory.core.graph.ClaimTrunk;
import com.integrallis.memory.facade.Memory;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Compacts a segment's claims into trunks and stores them, so they are retrievable as an ordinary
 * memory type.
 *
 * <p>Deliberately a separate pass rather than a hook on every store. Compaction is only meaningful
 * once the claims that belong together have all arrived, and re-deriving a trunk on each incoming
 * claim would spend a rebuild per write to produce something that is thrown away by the next one.
 * This is the same shape as the consolidation tier's flush.
 *
 * <p>Every trunk carries its {@code derivedFrom} trail, so a trunk can be checked against the
 * claims it compacted and erasure's derivation-closure obligation still hangs off it. The raw
 * claims stay exactly where they were — a trunk is a view that happens to be stored, never a
 * replacement, and nothing here deletes.
 */
@Service
public class TrunkService {

  private final Memory memory;
  private final int maxHops;
  private final com.integrallis.memory.core.graph.TrunkStrategy strategy;
  private final int maxClaims;
  private final String description;

  public TrunkService(
      Memory memory,
      @Value("${memory.server.trunk.max-hops:3}") int maxHops,
      @Value("${memory.server.trunk.strategy:fixed}") String strategyName,
      @Value("${memory.server.trunk.target-claims:8}") int targetClaims,
      @Value("${memory.server.trunk.max-claims:40}") int maxClaims) {
    this.memory = memory;
    this.maxHops = maxHops;
    // Named, not injected: a deployment picks between measured strategies from configuration, and
    // a learned one — which needs a query log to have a label at all — arrives as a bean later.
    this.strategy =
        switch (strategyName) {
          case "fixed" -> com.integrallis.memory.core.graph.TrunkStrategy.fixed(maxHops);
          case "grow" -> com.integrallis.memory.core.graph.TrunkStrategy.untilClaims(targetClaims);
          default ->
              throw new IllegalArgumentException(
                  "unknown trunk strategy '" + strategyName + "' — expected fixed or grow");
        };
    System.out.println(
        "[memory-server] trunks: strategy="
            + strategyName
            + " maxHops="
            + maxHops
            + (strategyName.equals("grow") ? " targetClaims=" + targetClaims : ""));
    this.maxClaims = maxClaims;
    this.description =
        "strategy="
            + strategyName
            + " maxHops="
            + maxHops
            + (strategyName.equals("grow") ? " targetClaims=" + targetClaims : "")
            + " maxClaims="
            + maxClaims;
  }

  /**
   * What trunk construction is configured to do, for {@code /config}.
   *
   * <p>The strategy and its bounds decide how much of the graph reaches the reader, so an arm that
   * cannot report them cannot say what it measured. Captured at construction from the same values
   * the strategy was built from, rather than re-read from properties.
   */
  public String describe() {
    return description;
  }

  /**
   * Rebuilds this segment's trunks and answers with the ids written.
   *
   * <p>Existing trunks are retired first. A trunk is a compaction of claims as they stood, so
   * leaving the previous generation in place would let a stale rendering compete for retrieval with
   * the fresh one — and both would look equally current to a reader. They retire by supersession
   * rather than deletion, so an earlier compaction stays answerable as of when it was believed.
   */
  /** Admission for something we derived ourselves: still deduplicated exactly, never fuzzily. */
  private static com.integrallis.memory.api.admission.AdmissionSettings derivedRecordSettings() {
    return com.integrallis.memory.api.admission.AdmissionSettings.defaults().withoutSemanticDedup();
  }

  public List<String> rebuild(MemoryScope scope, Principal who, Instant now) {
    for (var existing : memory.engine().records(scope)) {
      if (ClaimTrunk.TRUNK_TYPE.equals(existing.typeId()) && existing.validity().isValidAt(now)) {
        memory.invalidate(
            who,
            scope,
            existing.id(),
            com.integrallis.memory.api.temporal.InvalidationReason.SUPERSEDED);
      }
    }

    // A trunk is written under the user's scope, which every agent acting for the user may read.
    // While agent memories are private, a claim an agent owns must not reach the others through
    // it (#233), so only claims no agent owns are compacted.
    var agentPrivate = memory.secured().isolation().agentPrivate();
    java.util.function.Predicate<MemoryRecord> shared =
        record -> !agentPrivate || record.scope().agentId().isEmpty();
    var written = new java.util.ArrayList<String>();
    for (var trunk :
        ClaimTrunk.compact(memory.engine(), scope, strategy, maxHops, maxClaims, now, shared)) {
      var metadata = new LinkedHashMap<String, String>();
      metadata.put(Consolidation.DERIVED_FROM_KEY, String.join(",", trunk.sourceIds()));
      metadata.put(ClaimTrunk.ANCHOR_KEY, trunk.anchor());
      // Written for the audit trail and for a pre-filter that does not exist yet: the entities
      // filter still trims after retrieval, so these are not yet what makes a trunk findable. The
      // header line in the narrative is. Recorded so the distinction is not mistaken for a
      // measurement of the metadata.
      metadata.put(ClaimTrunk.ENTITIES_KEY, String.join(",", trunk.entities()));
      metadata.put(ClaimTrunk.PREDICATES_KEY, String.join(",", trunk.predicates()));
      metadata.put(ClaimTrunk.HAS_HISTORY_KEY, String.valueOf(trunk.hasHistory()));
      metadata.put(ClaimTrunk.CHURN_KEY, String.valueOf(trunk.churn()));
      metadata.put(ClaimTrunk.TRUST_KEY, trunk.trust().declared());
      var record =
          MemoryRecord.create(
              "trunk-" + UUID.randomUUID(),
              scope,
              ClaimTrunk.TRUNK_TYPE,
              trunk.narrative(),
              metadata,
              now);
      // Derived records skip near-duplicate detection. A trunk is addressed by its anchor, not by
      // its text, and two trunks over overlapping neighbourhoods are *meant* to resemble each
      // other — reporting that is noise. It also costs one brute-force vector search per trunk
      // over the whole segment, which is what made rebuilding 277 trunks take 448 seconds and
      // projected the largest sample past six hours.
      // A trunk is this system's own derivation (#22), so it carries consolidation's authority.
      var decision =
          memory.remember(
              who,
              record.withMetadata(
                  com.integrallis.memory.api.provenance.WriteAuthority.KEY,
                  com.integrallis.memory.api.provenance.WriteAuthority.CONSOLIDATION.name()),
              derivedRecordSettings());
      written.add(
          decision instanceof AdmissionDecision.ExactDuplicate duplicate
              ? duplicate.existingId()
              : record.id());
    }
    return List.copyOf(written);
  }
}
