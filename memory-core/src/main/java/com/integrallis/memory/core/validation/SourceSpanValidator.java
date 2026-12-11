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
package com.integrallis.memory.core.validation;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.SourceLayer;
import com.integrallis.memory.api.provenance.Validation;
import com.integrallis.memory.api.provenance.Validator;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiFunction;

/**
 * Re-reads a fact's citation in the source layer (#266, the primitive #28's verification backfill
 * needs). A fact that cites a span is confirmed while the span still holds its text and refuted
 * when it no longer does, which happens when the fact was rewritten under its citation, since
 * sources themselves are immutable. A fact that cites a source without a span, because the
 * extractor rewrote the claim, is confirmed only if its text is in the source verbatim and is
 * otherwise unresolvable, never refuted: a rewrite is expected, not contradicted. No citation, or a
 * source that is gone, is unresolvable.
 */
public final class SourceSpanValidator implements Validator {

  private final BiFunction<MemoryRecord, String, Optional<MemoryRecord>> sources;

  private SourceSpanValidator(BiFunction<MemoryRecord, String, Optional<MemoryRecord>> sources) {
    this.sources = sources;
  }

  /**
   * A validator that looks a fact's source up as the fact cites it (#685): {@code
   * MemoryStore::cited}, so a citation the derived-source cascade does not follow (a caller's
   * citation of a record it may not read) resolves exactly as one of an id nothing holds, and the
   * outcome never depends on a hidden record's text.
   *
   * @param sources the record a citing record cites by an id, empty when it cannot follow it
   */
  public static SourceSpanValidator citing(
      BiFunction<MemoryRecord, String, Optional<MemoryRecord>> sources) {
    return new SourceSpanValidator(Objects.requireNonNull(sources, "sources"));
  }

  @Override
  public String id() {
    return "source-span";
  }

  @Override
  public Validation validate(MemoryRecord record, Instant now) {
    // A fact other documents restate cites them after the first (#687). Its span, when it has one,
    // is into the first; when the first is gone, the next cited source still there is read, as a
    // citation without a span.
    var cited =
        com.integrallis.memory.api.model.Derivation.sourceIdsOf(
            record.metadata().get(SourceLayer.SOURCE_ID_KEY));
    if (cited.isEmpty()) {
      return unresolvable("no source citation");
    }
    String sourceId = null;
    Optional<MemoryRecord> source = Optional.empty();
    for (var id : cited) {
      source = sources.apply(record, id);
      if (source.isPresent()) {
        sourceId = id;
        break;
      }
    }
    if (source.isEmpty()) {
      return unresolvable(
          cited.size() == 1
              ? "source " + cited.getFirst() + " is gone"
              : "sources " + String.join(",", cited) + " are gone");
    }
    var text = source.get().content();
    var encoded =
        sourceId.equals(cited.getFirst())
            ? record.metadata().get(SourceLayer.SOURCE_SPAN_KEY)
            : null;
    if (encoded == null) {
      return text.contains(record.content())
          ? new Validation(
              Validation.Outcome.CONFIRMED,
              "source " + sourceId + " contains the text verbatim, without a recorded span")
          : unresolvable(
              "the extractor rewrote this claim; source " + sourceId + " has no span to check");
    }
    var span = SourceLayer.decode(sourceId, encoded);
    if (span.isEmpty()) {
      return unresolvable("span '" + encoded + "' on source " + sourceId + " is not from:to");
    }
    var where = sourceId + "@" + encoded;
    return span.get().covers(text, record.content())
        ? new Validation(Validation.Outcome.CONFIRMED, where + " holds the text")
        : new Validation(
            Validation.Outcome.REFUTED, where + " no longer holds '" + record.content() + "'");
  }

  private static Validation unresolvable(String why) {
    return new Validation(Validation.Outcome.UNRESOLVABLE, why);
  }
}
