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

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import java.time.Instant;
import java.util.List;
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
 * replacement, and nothing here deletes. A deletion or a forget re-derives the trunks citing the
 * removed claim at once, in the facade (#267); this pass is the full rebuild.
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
   * Rebuilds this segment's trunks with the configured strategy and answers with the ids written:
   * {@link Memory#rebuildTrunks}, which compacts only claims that were not removed (#267), so a
   * rebuild never narrates a deleted or forgotten claim again, keeps a current trunk the rebuild
   * would write unchanged and retires the rest (#840).
   */
  public List<String> rebuild(MemoryScope scope, Principal who, Instant now) {
    return memory.rebuildTrunks(who, scope, strategy, maxHops, maxClaims, now);
  }
}
