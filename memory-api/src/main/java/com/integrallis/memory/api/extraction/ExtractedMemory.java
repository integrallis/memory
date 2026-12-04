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
 */
public record ExtractedMemory(
    String typeId,
    String text,
    List<String> topics,
    List<String> entities,
    Optional<Instant> eventDate,
    List<String> sourceTurnIds) {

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

  /** The same memory, naming the turns it came from (#278). */
  public ExtractedMemory withSourceTurnIds(List<String> turnIds) {
    return new ExtractedMemory(typeId, text, topics, entities, eventDate, turnIds);
  }

  public static ExtractedMemory semantic(String text) {
    return new ExtractedMemory("semantic", text, List.of(), List.of(), Optional.empty());
  }

  public static ExtractedMemory episodic(String text, Instant eventDate) {
    return new ExtractedMemory("episodic", text, List.of(), List.of(), Optional.of(eventDate));
  }
}
