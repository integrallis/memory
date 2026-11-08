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

import java.util.List;
import java.util.Objects;

/**
 * The edge from a derived memory back to what it was made from.
 *
 * <p>Summaries, arcs, globals, compactions and trunks all record their sources under one key. This
 * class exists because that key was declared twice — {@code Compaction} and {@code Consolidation}
 * each held their own {@code "derivedFrom"} literal, with {@code TrunkService} importing one of
 * them — and two constants for one contract is how a contract drifts.
 *
 * <p><b>The edge carries obligations, not just provenance.</b> Consolidation already propagates a
 * trust ceiling along it: a summary is only as trustworthy as its weakest source, so a summariser
 * cannot launder untrusted content by standing in the middle. Erasure is the same argument with a
 * different property — a summary must be no harder to erase than its most-erasable source — which
 * is what {@code MemoryStore} enforces when a derived record is admitted.
 */
public final class Derivation {

  /** Metadata key naming the ids a derived memory was built from, comma-separated. */
  public static final String DERIVED_FROM_KEY = "derivedFrom";

  /**
   * Metadata key on a derived memory that is still current although some of its sources have been
   * retired (#267): the retired source ids, comma-separated, in the order they went.
   */
  public static final String STALE_SOURCE_KEY = "staleSource";

  private Derivation() {}

  /** The ids this memory was derived from, or empty when it was not derived from anything. */
  public static List<String> sourceIdsOf(MemoryRecord record) {
    Objects.requireNonNull(record, "record");
    return sourceIdsOf(record.metadata().get(DERIVED_FROM_KEY));
  }

  /** The ids in a raw {@code derivedFrom} value; blank entries are dropped rather than kept. */
  public static List<String> sourceIdsOf(String value) {
    if (value == null || value.isBlank()) {
      return List.of();
    }
    return java.util.Arrays.stream(value.split(","))
        .map(String::trim)
        .filter(id -> !id.isEmpty())
        .toList();
  }
}
