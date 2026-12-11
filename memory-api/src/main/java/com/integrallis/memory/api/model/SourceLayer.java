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

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The source layer's names (#266): the memory type that holds the text facts were extracted from,
 * and the metadata keys by which a fact cites it.
 *
 * <p>A source record is immutable text of type {@link #TYPE_ID}. It is not recalled unless a query
 * names the type, and it is erased with its segment. A fact extracted from it carries {@link
 * #SOURCE_ID_KEY}; when the fact's text occurs verbatim in the source it also carries {@link
 * #SOURCE_SPAN_KEY} as {@code from:to} character offsets, into the first source it cites: a fact
 * another document restates under the same citing writer cites that one too, after it (#687).
 * Different writers retain separate facts so each citation keeps its writer's access permissions.
 * Extractors rewrite claims, so a span is recorded only when it is really there, never guessed.
 *
 * <p>{@link #SOURCE_ID_KEY} is a citation ({@link Derivation#CITATION_KEYS}): when the source is
 * retired, the derived-source policy ({@link DerivedSourcePolicy}) applies to every fact citing it.
 * An edited fact stays derived from its source (owner decision 2026-12-08, as an edited summary
 * does, #554): a new version keeps {@link #SOURCE_ID_KEY}, so forgetting the source applies the
 * policy to the edit. New text drops {@link #SOURCE_SPAN_KEY}, whose offsets were found for the old
 * text ({@code EngineProvenance.forNewVersion}).
 */
public final class SourceLayer {

  /** The type id of a source record. */
  public static final String TYPE_ID = "source";

  /** Metadata key on a fact: the id of the source record it was extracted from. */
  public static final String SOURCE_ID_KEY = "sourceId";

  /** Metadata key on a fact: {@code from:to} offsets of its text inside the source, when found. */
  public static final String SOURCE_SPAN_KEY = "sourceSpan";

  private SourceLayer() {}

  /** The span of {@code text} inside {@code source}, when it occurs there verbatim. */
  public static Optional<SourceSpan> locate(String sourceId, String source, String text) {
    Objects.requireNonNull(source, "source");
    if (text == null || text.isBlank()) {
      return Optional.empty();
    }
    var from = source.indexOf(text);
    if (from < 0) {
      return Optional.empty();
    }
    return Optional.of(new SourceSpan(sourceId, from, from + text.length()));
  }

  /** {@code from:to}, the metadata form of a span. */
  public static String encode(SourceSpan span) {
    return span.from() + ":" + span.to();
  }

  /** The span a metadata value names, or empty when the value is not {@code from:to}. */
  public static Optional<SourceSpan> decode(String sourceId, String value) {
    if (value == null) {
      return Optional.empty();
    }
    var colon = value.indexOf(':');
    if (colon <= 0 || colon == value.length() - 1) {
      return Optional.empty();
    }
    try {
      var from = Integer.parseInt(value.substring(0, colon));
      var to = Integer.parseInt(value.substring(colon + 1));
      if (from < 0 || to < from) {
        return Optional.empty();
      }
      return Optional.of(new SourceSpan(sourceId, from, to));
    } catch (NumberFormatException notOffsets) {
      return Optional.empty();
    }
  }

  /**
   * {@code metadata} plus the citation: the source id always, the span only when {@code text} is
   * found verbatim in {@code source}. The fact also derives from the source ({@link
   * Derivation#DERIVED_FROM_KEY}, #687), so retiring the source reaches it under the store's
   * derived-source policy, and a fact several sources state depends on each.
   */
  public static Map<String, String> cite(
      Map<String, String> metadata, String sourceId, String source, String text) {
    if (sourceId == null || sourceId.isBlank()) {
      throw new IllegalArgumentException("a citation needs a source id");
    }
    var cited = new LinkedHashMap<>(metadata);
    cited.put(SOURCE_ID_KEY, sourceId);
    // Merged into what the fact already derives from, never in place of it.
    var derived =
        new java.util.LinkedHashSet<>(
            Derivation.sourceIdsOf(cited.get(Derivation.DERIVED_FROM_KEY)));
    derived.add(sourceId);
    cited.put(Derivation.DERIVED_FROM_KEY, String.join(",", derived));
    locate(sourceId, source, text).ifPresent(span -> cited.put(SOURCE_SPAN_KEY, encode(span)));
    return cited;
  }
}
