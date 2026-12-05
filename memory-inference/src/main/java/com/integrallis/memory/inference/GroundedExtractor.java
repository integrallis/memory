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
package com.integrallis.memory.inference;

import com.integrallis.memory.api.extraction.ExtractedMemory;
import com.integrallis.memory.api.extraction.MemoryExtractor;
import com.integrallis.memory.api.model.MemoryMessage;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/**
 * Extracts memories from conversation with a language model, under contextual grounding rules.
 *
 * <p>Grounding is the part that matters: a memory that says "he prefers it" is useless a week
 * later. The prompt therefore requires the model to resolve pronouns to names (the application user
 * is always "User"), convert relative dates to absolute ones against the extraction instant, and
 * resolve place and definite references — and to produce <em>nothing</em> for small talk, because
 * inventing memories to have output is the failure mode.
 *
 * <p>The output contract is one memory per line, {@code type | text | topics | entities | date},
 * with {@code NONE} for an empty answer. Line-oriented on purpose: it parses without a JSON
 * dependency, small local models produce it more reliably than nested structures, and a malformed
 * line loses one memory rather than the whole response. Malformed lines are counted and reported
 * through {@link #skippedLines()}, never silently dropped — a parse failure that vanishes would
 * make the model look better than it is.
 *
 * <p>Takes any {@code Function<String, String>} from prompt to completion, so a {@code
 * TextGenerationModel}, a routed remote model, or a test script plug in identically.
 *
 * <p>It does not name source turns ({@code ExtractedMemory#sourceTurnIds()} is empty, #278): the
 * line contract carries no turn reference. A memory it extracts therefore names every turn its pass
 * was offered, and forgetting one of those turns marks the promoted fact {@code staleSource} under
 * {@code retire-exclusive}, retiring it only once every one of them is forgotten.
 */
public final class GroundedExtractor implements MemoryExtractor {

  private static final String INSTRUCTIONS =
      """
      You extract long-term memories from a conversation. Output rules:

      - One memory per line: TYPE | TEXT | TOPICS | ENTITIES | DATE
      - TYPE is "semantic" for timeless facts and preferences, "episodic" for events.
      - TEXT must stand alone forever: resolve every pronoun to a name (the application user is
        always "User"), convert relative dates like "yesterday" to absolute dates using the
        current date given below, and resolve "there"/"that place" to the named place.
      - Never store the application user's given name in TEXT; refer to them only as "User",
        even when they introduce themselves by name.
      - TOPICS and ENTITIES are comma-separated, or "-" if none.
      - DATE is the event date as YYYY-MM-DD for episodic memories, "-" otherwise.
      - Extract only what is worth remembering later. Greetings, chit-chat, and filler contain
        nothing; if the conversation holds no memories, output exactly: NONE
      """;

  private final Function<String, String> model;
  private int skippedLines;

  public GroundedExtractor(Function<String, String> model) {
    this.model = Objects.requireNonNull(model, "model");
  }

  /** Malformed output lines discarded so far — reported, never hidden. */
  public int skippedLines() {
    return skippedLines;
  }

  @Override
  public List<ExtractedMemory> extract(List<MemoryMessage> messages, Instant now) {
    if (messages.isEmpty()) {
      return List.of();
    }
    var completion = model.apply(prompt(messages, now));
    return parse(completion);
  }

  private static String prompt(List<MemoryMessage> messages, Instant now) {
    var out = new StringBuilder(INSTRUCTIONS);
    out.append("\nCurrent date: ").append(LocalDate.ofInstant(now, ZoneOffset.UTC)).append("\n\n");
    out.append("Conversation:\n");
    for (var message : messages) {
      out.append(message.role().name()).append(": ").append(message.content()).append('\n');
    }
    out.append("\nMemories:\n");
    return out.toString();
  }

  private List<ExtractedMemory> parse(String completion) {
    var memories = new ArrayList<ExtractedMemory>();
    for (var raw : completion.split("\n")) {
      var line = raw.strip();
      if (line.isEmpty() || line.equalsIgnoreCase("NONE") || line.startsWith("```")) {
        continue;
      }
      var parts = line.split("\\|");
      if (parts.length < 2) {
        skippedLines++;
        continue;
      }
      var typeId = field(parts[0]).toLowerCase(java.util.Locale.ROOT);
      if (!typeId.equals("semantic") && !typeId.equals("episodic")) {
        skippedLines++;
        continue;
      }
      var text = field(parts[1]);
      if (text.isEmpty()) {
        skippedLines++;
        continue;
      }
      var topics = listAt(parts, 2);
      var entities = listAt(parts, 3);
      var eventDate = dateAt(parts, 4);
      if (typeId.equals("episodic") && eventDate.isEmpty() && parts.length > 4) {
        // An episodic memory whose date failed to parse is kept — the memory outranks the date —
        // but the loss is counted so a model that cannot produce dates is visible.
        skippedLines++;
      }
      memories.add(new ExtractedMemory(typeId, text, topics, entities, eventDate));
    }
    return List.copyOf(memories);
  }

  /**
   * One field, tolerantly: models echo the header into values ({@code TYPE: SEMANTIC}) and quote
   * free text, so a leading label and surrounding quotes are stripped rather than counted as
   * failures. Liberal in what is accepted; the skip counter still reports the truly hopeless.
   */
  private static String field(String raw) {
    var value = raw.strip();
    var colon = value.indexOf(':');
    if (colon > 0
        && colon < 12
        && value.substring(0, colon).chars().allMatch(Character::isLetter)) {
      value = value.substring(colon + 1).strip();
    }
    if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
      value = value.substring(1, value.length() - 1).strip();
    }
    return value;
  }

  private static List<String> listAt(String[] parts, int index) {
    if (parts.length <= index) {
      return List.of();
    }
    var value = field(parts[index]);
    if (value.isEmpty() || value.equals("-")) {
      return List.of();
    }
    return java.util.Arrays.stream(value.split(","))
        .map(String::strip)
        .filter(item -> !item.isEmpty())
        .toList();
  }

  private static Optional<Instant> dateAt(String[] parts, int index) {
    if (parts.length <= index) {
      return Optional.empty();
    }
    var value = field(parts[index]);
    if (value.isEmpty() || value.equals("-")) {
      return Optional.empty();
    }
    try {
      return Optional.of(LocalDate.parse(value).atStartOfDay(ZoneOffset.UTC).toInstant());
    } catch (java.time.format.DateTimeParseException e) {
      return Optional.empty();
    }
  }
}
