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

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Provenance only the engine stamps: the authorities that mean "this system did it", and the
 * metadata keys the engine reads as its own record of what happened. A caller's write (every
 * user-facing surface: REST, MCP, CLI, the Spring AI and LangChain4j adapters, and {@code
 * Memory.remember} for a principal, all of which admit through {@code SecuredMemoryStore}'s caller
 * paths) may state neither; the engine's own paths (dreaming acceptance, consolidation, derived
 * trunks, session promotion) stamp them.
 *
 * <p>Why each is the engine's:
 *
 * <ul>
 *   <li>{@link WriteAuthority#CONSOLIDATION} is "this system's own consolidation, compaction or
 *       summarisation"; dreaming recognises its own notes by it. {@link WriteAuthority#PIPELINE}
 *       and {@link WriteAuthority#IMPORT} are external processes a caller legitimately names.
 *   <li>{@code supersededBy} and {@code supersedes} are the store's version links; history,
 *       compare-and-set conflicts and trunks follow them.
 *   <li>{@code proposal} names the dreaming proposal whose acceptance wrote a record.
 *   <li>{@code wm.sourceTurns} names the session turns a promoted memory was extracted from;
  *       dreaming dates a fact at them, and forgetting one of them reaches the memory (#278).
  *   <li>{@code wm.sourceSession} names the incarnation of the session those turns belong to, so a
  *       session id used again cannot reach what an earlier incarnation promoted (#278).
  *   <li>{@code compactionSummary} marks a compaction summary and names the type it folded.
 *   <li>Every key under {@code dreaming.} (a pattern note's source, {@code dreaming.patternOf}).
 * </ul>
 *
 * {@code derivedFrom} is not here: a caller legitimately states it (a decision cites its evidence,
 * {@code DecisionLog}), so the engine never reads it as proof of when or by whom something was
 * said. Trust and verifications are governed where they are written (the server re-derives trust
 * from the source; verifications are written through {@code verify}).
 */
public final class EngineProvenance {

  /**
   * On an engine derivation that names no agent (a segment's summary, arc, global or trunk): the
   * agents whose records it restates, comma-separated, empty for none (#480, re-review of #487).
   * Stamped when the derivation is written, so agent isolation reads it instead of walking the
   * derivation trail; only the engine may state it, or a caller could unhide a summary.
   */
  public static final String RESTATES_AGENTS = "restatesAgents";

  /**
   * On a compaction summary, and on nothing else: the type of the memories it folded (#508, review
   * of #525). A summary's id says nothing about it ({@code mem-<UUID>}) and {@code
   * authority=CONSOLIDATION} is shared with claim trunks, so this marks a summary; only the engine
   * may state it, or a caller's text would pass for one.
   */
  public static final String COMPACTION_SUMMARY = "compactionSummary";

  /** The metadata keys only the engine writes. */
  public static final Set<String> RESERVED_KEYS =
      Set.of(
          "supersededBy",
          "supersedes",
          "proposal",
          "wm.sourceTurns",
          "wm.sourceSession",
          RESTATES_AGENTS,
          COMPACTION_SUMMARY);

  /** The metadata key prefixes only the engine writes. */
  public static final Set<String> RESERVED_PREFIXES = Set.of("dreaming.");

  private EngineProvenance() {}

  /** Whether {@code authority} means this system did the write, so only the engine may state it. */
  public static boolean isSystemAuthority(WriteAuthority authority) {
    return Objects.requireNonNull(authority, "authority") == WriteAuthority.CONSOLIDATION;
  }

  /**
   * {@code metadata} without the keys only the engine writes: what a caller's new version of a
   * record may inherit from the old one. The engine stamps its own links again on the new version.
   */
  public static java.util.HashMap<String, String> withoutReserved(Map<String, String> metadata) {
    var out = new java.util.HashMap<String, String>(metadata);
    out.keySet().removeIf(key -> reservedKeyIn(Map.of(key, "")).isPresent());
    return out;
  }

  /**
   * What a new version of a record carries from the old one's {@code metadata}: {@link
   * #withoutReserved}, and, when the text changes, without its trust, what raised it and its
   * verifications (#515 review). They describe the old text; carried onto new text, a writer could
   * put its own words at a source's trust or under a verification of other words. The same text
   * re-stored keeps them.
   */
  public static java.util.HashMap<String, String> forNewVersion(
      Map<String, String> metadata, String oldText, String newText) {
    var out = withoutReserved(metadata);
    if (!java.util.Objects.equals(oldText, newText)) {
      out.remove(Trust.TRUST_KEY);
      out.remove(Trust.RAISED_BY_KEY);
      out.remove(Verification.VERIFIED_KEY);
    }
    return out;
  }

  /** The first key of {@code metadata} only the engine writes, if any. */
  public static Optional<String> reservedKeyIn(Map<String, String> metadata) {
    for (var key : metadata.keySet()) {
      if (RESERVED_KEYS.contains(key) || RESERVED_PREFIXES.stream().anyMatch(key::startsWith)) {
        return Optional.of(key);
      }
    }
    return Optional.empty();
  }
}
