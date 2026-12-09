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
package com.integrallis.memory.core;

import com.integrallis.memory.api.extraction.ExtractedMemory;
import com.integrallis.memory.api.extraction.MemoryExtractor;
import com.integrallis.memory.api.extraction.PartialExtractionException;
import com.integrallis.memory.api.inference.FactExtractor;
import com.integrallis.memory.api.model.MemoryMessage;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Session promotion's extractor (#72): the document path's {@link FactExtractor}, run once per
 * turn.
 *
 * <p>There is one claim path. Each kept turn's text goes to the same extractor a stored document's
 * text goes to, with the relations the scope already uses, and each claim it returns becomes a
 * memory carrying the claim key (subject, predicate) the document path stores, under the turn's own
 * type ({@link TurnExtractor#TYPE_ID}, as a document's facts are stored under the document's type),
 * naming that turn as its only source. Promotion then admits it through the same admission, so a
 * later turn that contradicts an earlier one supersedes it, or is routed to review against it,
 * exactly as a later document would.
 *
 * <p>A turn the extractor finds no claim in is kept as it was said, as {@link TurnExtractor} keeps
 * it, as the document path stores a text with no claims whole. With fact extraction off the
 * extractor is {@link FactExtractor#none()} and every turn is kept that way, so promotion is
 * exactly what it was before this path existed.
 *
 * <p>Cost: one synchronous extractor call per kept turn, with no cap on how many a pass makes. A
 * call that throws (the extractor's {@code fail-on-error}) ends the pass with a {@link
 * PartialExtractionException}: the turns before it are committed with what they yielded, and the
 * next pass starts at the turn that failed. An extractor that swallows its failure returns no
 * claim, and the turn is kept as it was said.
 *
 * <p>Per turn, not per session: grouped per-session extraction is a separate arm of #72 with its
 * own protocol, not built here.
 */
public final class TurnClaimExtractor implements MemoryExtractor {

  private final FactExtractor facts;
  private final List<String> knownPredicates;
  private final TurnExtractor turns = new TurnExtractor();

  /**
   * @param facts the document path's extractor; {@link FactExtractor#none()} when extraction is off
   * @param knownPredicates relations the scope already uses, most useful first, as the document
   *     path passes them
   */
  public TurnClaimExtractor(FactExtractor facts, List<String> knownPredicates) {
    this.facts = Objects.requireNonNull(facts, "facts");
    this.knownPredicates = List.copyOf(knownPredicates);
  }

  @Override
  public List<ExtractedMemory> extract(List<MemoryMessage> messages, Instant now) {
    var out = new ArrayList<ExtractedMemory>();
    var completed = new ArrayList<String>();
    for (var message : messages) {
      // The turns TurnExtractor keeps (user and assistant, not blank), one at a time.
      var kept = turns.extract(List.of(message), now);
      if (kept.isEmpty()) {
        completed.add(message.turnId());
        continue;
      }
      List<com.integrallis.memory.api.inference.FactExtractor.Fact> claims;
      try {
        claims = facts.extract(message.content().strip(), knownPredicates);
      } catch (RuntimeException failure) {
        // The turns before this one are done: they are committed, and a retry starts here.
        throw new PartialExtractionException(out, completed, failure);
      }
      if (claims.isEmpty()) {
        out.addAll(kept);
      } else {
        for (var claim : claims) {
          out.add(ExtractedMemory.claim(TurnExtractor.TYPE_ID, claim, message.turnId()));
        }
      }
      completed.add(message.turnId());
    }
    return List.copyOf(out);
  }
}
