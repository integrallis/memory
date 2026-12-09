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
package com.integrallis.memory.api.extraction;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * One memory an extractor found in a conversation, before it becomes a record.
 *
 * <p>Deliberately not a {@code MemoryRecord}: the extractor knows what was said, not where it will
 * be stored, what id it gets, or what policy applies. The pipeline owns those decisions.
 *
 * @param typeId which memory type the extractor believes this is
 * @param text the memory itself, contextually grounded (no pronouns, absolute dates)
 * @param topics subject labels, possibly empty
 * @param entities named entities mentioned, possibly empty
 * @param eventDate when the remembered event happened, if the memory is about an event
 * @param sourceTurnIds the turns of the offered conversation this memory came from, by {@link
 *     com.integrallis.memory.api.model.MemoryMessage#turnId()} (#278); empty when the extractor
 *     cannot say, and the pipeline then names every turn it offered. A turn not offered to this
 *     pass is ignored.
 * @param claim the claim this memory asserts, as the document path's {@link
 *     com.integrallis.memory.api.inference.FactExtractor} keys it (#72); empty for a memory that is
 *     not a claim, such as a turn kept as it was said. A claim is staged and promoted under the
 *     same claim key (subject, predicate) a fact extracted from a stored document carries, so
 *     admission supersedes or reviews it against the same incumbents.
 */
public record ExtractedMemory(
    String typeId,
    String text,
    List<String> topics,
    List<String> entities,
    Optional<Instant> eventDate,
    List<String> sourceTurnIds,
    Optional<com.integrallis.memory.api.inference.FactExtractor.Fact> claim) {

  public ExtractedMemory {
    Objects.requireNonNull(typeId, "typeId");
    Objects.requireNonNull(text, "text");
    if (text.isBlank()) {
      throw new IllegalArgumentException("an extracted memory must say something");
    }
    topics = List.copyOf(topics);
    entities = List.copyOf(entities);
    Objects.requireNonNull(eventDate, "eventDate");
    sourceTurnIds = List.copyOf(sourceTurnIds);
    Objects.requireNonNull(claim, "claim");
  }

  /** A memory that asserts no claim, naming the turns it came from. */
  public ExtractedMemory(
      String typeId,
      String text,
      List<String> topics,
      List<String> entities,
      Optional<Instant> eventDate,
      List<String> sourceTurnIds) {
    this(typeId, text, topics, entities, eventDate, sourceTurnIds, Optional.empty());
  }

  /**
   * The memory a claim is, from the turn it was extracted from: its text is the claim's sentence,
   * it names that turn as its only source, and it is stored under {@code typeId}, the type of the
   * text it was extracted from, as the document path stores a document's facts under the document's
   * type.
   */
  public static ExtractedMemory claim(
      String typeId,
      com.integrallis.memory.api.inference.FactExtractor.Fact fact,
      String sourceTurnId) {
    Objects.requireNonNull(fact, "fact");
    return new ExtractedMemory(
        typeId,
        fact.text(),
        List.of(),
        List.of(),
        Optional.empty(),
        List.of(Objects.requireNonNull(sourceTurnId, "sourceTurnId")),
        Optional.of(fact));
  }

  /** A memory whose extractor does not name its source turns: every offered turn is its source. */
  public ExtractedMemory(
      String typeId,
      String text,
      List<String> topics,
      List<String> entities,
      Optional<Instant> eventDate) {
    this(typeId, text, topics, entities, eventDate, List.of());
  }

  public static ExtractedMemory semantic(String text) {
    return new ExtractedMemory("semantic", text, List.of(), List.of(), Optional.empty());
  }

  public static ExtractedMemory episodic(String text, Instant eventDate) {
    return new ExtractedMemory("episodic", text, List.of(), List.of(), Optional.of(eventDate));
  }
}
