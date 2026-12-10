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
package com.integrallis.memory.api.model;

import java.util.Locale;

/**
 * What happens to a derived memory when one of its sources is retired (#267).
 *
 * <p>A derived memory (summary, section, arc, global, compaction summary, trunk, a fact citing its
 * source record, a pattern note) names its sources under a key in {@link Derivation#CITATION_KEYS}.
 * When a source is forgotten, retracted, superseded, contradicted or corrected, the derived memory
 * restates something the store no longer believes. This decides what the store does about it.
 * Expiry and authored staleness are not retirements of this kind: a consolidation exists to outlive
 * the episodes it condensed.
 *
 * <p>Erasure is not governed by this: a memory deleted outright takes every derived memory that
 * restates it with it, whatever the policy, because erased content must not survive in a summary.
 *
 * <p>The policy decides only what the store does to the derived record whose source was retired. It
 * is not a switch for serving a removed value. A consolidation tier built over the facade
 * re-derives its sections, arcs and global under every policy, {@code OFF} included, whenever a
 * source leaves: a correction or an update (#276), a deletion ({@code Memory.invalidate}) or a
 * forget ({@code Memory.forgetApply}) (#267).
 */
public enum DerivedSourcePolicy {

  /**
   * The store does nothing: the derived memory stays current and unmarked. The behaviour before
   * #267. A consolidation tier still re-derives its own summaries when a source leaves.
   */
  OFF("off"),

  /**
   * The derived memory stays current, is marked {@link Derivation#STALE_SOURCE_KEY} with the
   * retired source, and a review item is raised to re-derive or retire it.
   */
  FLAG("flag"),

  /**
   * A derived memory whose sources are <em>all</em> retired is retired with {@code SOURCE_RETIRED};
   * one with live sources left is flagged as under {@link #FLAG}. Retiring a shared summary would
   * lose what its live sources still support, which is why it is only flagged.
   */
  RETIRE_EXCLUSIVE("retire-exclusive");

  private final String configName;

  DerivedSourcePolicy(String configName) {
    this.configName = configName;
  }

  /** The value as configuration and {@code /config} write it. */
  public String configName() {
    return configName;
  }

  /**
   * The policy a configuration value names: {@code off}, {@code flag} or {@code retire-exclusive},
   * in any case. Anything else is refused, so a misspelling cannot pass as {@code off}.
   */
  public static DerivedSourcePolicy parse(String value) {
    var wanted = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    for (var policy : values()) {
      if (policy.configName.equals(wanted)) {
        return policy;
      }
    }
    throw new IllegalArgumentException(
        "unknown derived-source policy '"
            + (value == null ? "" : value.trim())
            + "'; expected off, flag or retire-exclusive");
  }
}
