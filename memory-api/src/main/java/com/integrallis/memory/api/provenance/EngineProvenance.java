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
 *   <li>{@code mergedInto} marks a copy a duplicate merge retired in favour of the survivor it
 *       names; the derived-source cascade lets the copy stand in for that survivor (#532).
 *   <li>{@code unfoldedFrom} marks an episode reinstated when the summary it was folded into was
 *       retired because one of that summary's turns was forgotten (#530), naming the folded version
 *       it reinstates (#554).
 *   <li>{@code taskRevert} and {@code reinstates} mark what a task revert retired or wrote, and the
 *       belief a revert version restores (#293, review of #558).
 *   <li>{@code currentVersion}, {@code currentVersionOf}, {@code staleSourceRetired}, {@code
 *       staleSourceCurrent}, {@code currentVersionOfSource} and {@code currentVersionOfSourceFor}
 *       are recall's marks under {@code appendCurrentVersion} (#520): set on the copies a recall
 *       serves, never stored. A caller stating them could make its own text read as the current
 *       version of another record.
 *   <li>{@code assertedBy} names who asserted an extracted claim (#269): a session turn's role, or
 *       {@code document}; under {@code speaker-precedence} it decides whether an assistant's claim
 *       may override a user's, so a caller stating it could take a user's precedence.
 *   <li>{@code author}, {@code authorType}, {@code authorRoles}, {@code writer} and {@code
 *       authorAsserted} ({@link Authorship}, #460) say who a record is attributed to and who wrote
 *       it; they are stamped from the writing principal.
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

  /**
   * On a copy a duplicate merge retired (compaction's deduplicate, or a dreamed merge), and on
   * nothing else: the survivor that holds its content (#532). The derived-source cascade does not
   * react to that retirement, and lets the copy stand in for the survivor instead, so retiring the
   * survivor later reaches what was derived from the copy. Only the engine may state it, or a
   * caller could keep a retirement from reaching what was derived from a record.
   */
  public static final String MERGED_INTO = "mergedInto";

  /**
   * On an episode reinstated by un-folding a compaction summary (#530): the id of the folded
   * version it reinstates, whose fold claim names the summary (#554). Only the engine may state it;
   * a task revert judges such a version by the write at the start of that chain.
   */
  public static final String UNFOLDED_FROM = "unfoldedFrom";

  /**
   * On every record a task revert retired or wrote (#293): the revert's id. A record carrying it is
   * never a task write a later revert selects, so only the engine may state it (review of #558), or
   * a caller could make a write immune to revert.
   */
  public static final String TASK_REVERT = "taskRevert";

  /**
   * On a version a task revert wrote: the id of the earlier belief it restores (#293). The
   * derived-source cascade believes that belief again while this version is (#554), so only the
   * engine may state it (review of #558), or a caller could keep what was derived from a retired
   * record current.
   */
  public static final String REINSTATES = "reinstates";

  /**
   * On a historical record a recall served under {@code appendCurrentVersion} (#520): the ids of
   * the current records the recall appended for it, comma-separated. Set on the served copy only,
   * never stored, so only the engine may state it.
   */
  public static final String CURRENT_VERSION = "currentVersion";

  /**
   * On a current record a recall appended under {@code appendCurrentVersion} (#520): the ids of the
   * historical records it is the current version of, comma-separated. Set on the served copy only,
   * never stored, so only the engine may state it.
   */
  public static final String CURRENT_VERSION_OF = "currentVersionOf";

  /**
   * On a current derived record a recall served under {@code appendCurrentVersion} (#520): the ids
   * of its retired sources whose current versions the recall appended, comma-separated. Paired by
   * position with {@link #STALE_SOURCE_CURRENT}. Set on the served copy only, never stored.
   */
  public static final String STALE_SOURCE_RETIRED = "staleSourceRetired";

  /**
   * On the same derived record: the ids of those sources' current versions, comma-separated, the
   * n-th the current version of {@link #STALE_SOURCE_RETIRED}'s n-th. Never stored.
   */
  public static final String STALE_SOURCE_CURRENT = "staleSourceCurrent";

  /**
   * On a current record a recall appended under {@code appendCurrentVersion} (#520) for a derived
   * record's retired source: the ids of the retired sources it is the current version of,
   * comma-separated. Paired by position with {@link #CURRENT_VERSION_OF_SOURCE_FOR}; the record is
   * a version of the source, not of the derived record. Never stored.
   */
  public static final String CURRENT_VERSION_OF_SOURCE = "currentVersionOfSource";

  /**
   * On the same appended record: the ids of the derived records the recall served, the n-th citing
   * {@link #CURRENT_VERSION_OF_SOURCE}'s n-th as a retired source. Never stored.
   */
  public static final String CURRENT_VERSION_OF_SOURCE_FOR = "currentVersionOfSourceFor";

  /**
   * Recall's paired marks (#520), each key with the key its entries correspond to by position. An
   * id may contain any character but ',' (the separator every link key uses), so a pair is two
   * keys, never one value with a second separator.
   */
  public static final Map<String, String> PAIRED_RECALL_MARKS =
      Map.of(
          STALE_SOURCE_RETIRED, STALE_SOURCE_CURRENT,
          CURRENT_VERSION_OF_SOURCE, CURRENT_VERSION_OF_SOURCE_FOR);

  /**
   * Recall's current-version marks (#520): never stored, never read back from storage, and outside
   * a record's content hash.
   */
  public static final Set<String> RECALL_MARKS =
      Set.of(
          CURRENT_VERSION,
          CURRENT_VERSION_OF,
          STALE_SOURCE_RETIRED,
          STALE_SOURCE_CURRENT,
          CURRENT_VERSION_OF_SOURCE,
          CURRENT_VERSION_OF_SOURCE_FOR);

  /**
   * On a caller's write citing a record the writer may not read (#685): the writer, encoded by the
   * secured store. The derived-source cascade follows such a record's citations only of records
   * that writer may read now, so a citation of a hidden record is inert, as one of an id nothing
   * holds is, and becomes live once the writer may read it. Only the engine may state it, or a
   * caller could name a writer with more reach. Never shown to a reader.
   */
  public static final String CITED_AS = "citedAs";

  /** The metadata keys only the engine writes. */
  public static final Set<String> RESERVED_KEYS =
      Set.of(
          "supersededBy",
          "supersedes",
          "proposal",
          "wm.sourceTurns",
          "wm.sourceSession",
          // Turns of other sessions that restated a session-path memory (#72).
          "wm.sourceTurnRefs",
          // A session memory its writer wrote (a task's note), derived from no turn (#460).
          "wm.authoredNote",
          RESTATES_AGENTS,
          COMPACTION_SUMMARY,
          MERGED_INTO,
          UNFOLDED_FROM,
          TASK_REVERT,
          REINSTATES,
          CURRENT_VERSION,
          CURRENT_VERSION_OF,
          STALE_SOURCE_RETIRED,
          STALE_SOURCE_CURRENT,
          CURRENT_VERSION_OF_SOURCE,
          CURRENT_VERSION_OF_SOURCE_FOR,
          CITED_AS,
          // Who asserted an extracted claim (#269, owner decision 2026-12-08): stamped from a
          // session turn's role on promotion and as "document" on the document path. A caller
          // stating it could give its own write a user's precedence under speaker-precedence.
          com.integrallis.memory.api.extraction.ExtractionAttribution.ASSERTED_BY_KEY,
          // The repetition counter (#85): counted by admission, never stated by a caller, or a
          // writer could make its own memory outlast decay.
          com.integrallis.memory.api.model.Repetitions.KEY,
          com.integrallis.memory.api.model.Repetitions.REPEATED_AT_KEY,
          // Who a record is attributed to and who wrote it (#460): stamped from the writing
          // principal, or a caller could put its words in another's name.
          Authorship.AUTHOR,
          Authorship.AUTHOR_TYPE,
          Authorship.AUTHOR_ROLES,
          Authorship.WRITER,
          Authorship.AUTHOR_ASSERTED);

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
   *
   * <p>New text also drops {@link com.integrallis.memory.api.model.SourceLayer#SOURCE_SPAN_KEY}
   * (#266): its offsets were found for the old text, so a span check would read the wrong bytes of
   * the source. It keeps {@link com.integrallis.memory.api.model.SourceLayer#SOURCE_ID_KEY}: an
   * edited fact stays derived from its source (owner decision 2026-12-08, as an edited summary
   * does, #554), so forgetting the source applies the derived-source policy to the edit.
   */
  public static java.util.HashMap<String, String> forNewVersion(
      Map<String, String> metadata, String oldText, String newText) {
    var out = withoutReserved(metadata);
    if (!java.util.Objects.equals(oldText, newText)) {
      out.remove(Trust.TRUST_KEY);
      out.remove(Trust.RAISED_BY_KEY);
      out.remove(Verification.VERIFIED_KEY);
      out.remove(com.integrallis.memory.api.model.SourceLayer.SOURCE_SPAN_KEY);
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
