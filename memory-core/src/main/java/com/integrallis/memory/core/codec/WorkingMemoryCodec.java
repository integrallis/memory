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
package com.integrallis.memory.core.codec;

import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.WorkingMemory;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.Optional;

/**
 * Serializes {@link WorkingMemory} for a {@code DocumentStore}, in the same length-prefixed format
 * as {@link MemoryRecordCodec}. Staged records are nested as fields containing their own encoding,
 * so the two formats stay independent while sharing one wire discipline.
 */
public final class WorkingMemoryCodec {

  private static final String VERSION = "v1";

  /**
   * v1 with one more field per message: whether its model call failed (#296). Written only when a
   * session holds a failed turn, so every session without one stays readable by a build that
   * predates the mark.
   */
  private static final String VERSION_WITH_FAILED_TURNS = "v2";

  /**
   * v2 with one more field per message: its turn id (#349). Written only when a turn's id is not
   * the one reading would derive from the turns' times ({@code WorkingMemory.turnIdsAreDerived}),
   * as after compaction folds the first of two turns sharing a time; every other session keeps its
   * earlier format.
   */
  private static final String VERSION_WITH_TURN_IDS = "v3";

  private WorkingMemoryCodec() {}

  public static String encode(WorkingMemory memory) {
    Objects.requireNonNull(memory, "memory");
    var out = new StringBuilder();
    // Once the session has retired a turn, new ids may not be derivable from times alone.
    var turnIds =
        memory.data().containsKey(WorkingMemory.RETIRED_KEY)
            || !WorkingMemory.turnIdsAreDerived(memory.messages());
    var failedTurns = turnIds || memory.messages().stream().anyMatch(MemoryMessage::isFailed);
    LengthPrefixed.append(
        out, turnIds ? VERSION_WITH_TURN_IDS : failedTurns ? VERSION_WITH_FAILED_TURNS : VERSION);
    LengthPrefixed.append(out, memory.scope().tenantId());
    LengthPrefixed.append(out, memory.scope().scopeId());
    LengthPrefixed.append(out, memory.scope().agentId().orElse(""));
    LengthPrefixed.append(out, memory.scope().sessionId().orElseThrow());
    LengthPrefixed.append(out, memory.summary().orElse(""));
    LengthPrefixed.append(out, memory.summary().isPresent() ? "1" : "0");
    LengthPrefixed.append(out, Integer.toString(memory.maxTokens()));
    // ISO-8601, at full precision (#224); whole seconds turned PT0.5S into PT0S.
    LengthPrefixed.append(out, memory.ttl().toString());
    LengthPrefixed.append(out, memory.createdAt().toString());
    LengthPrefixed.append(out, memory.lastAccessedAt().toString());

    LengthPrefixed.append(out, Integer.toString(memory.messages().size()));
    for (var message : memory.messages()) {
      LengthPrefixed.append(out, message.role().name());
      LengthPrefixed.append(out, message.content());
      LengthPrefixed.append(out, message.createdAt().toString());
      LengthPrefixed.append(out, message.persistedAt().map(Instant::toString).orElse(""));
      if (failedTurns) {
        LengthPrefixed.append(out, message.isFailed() ? "1" : "0");
      }
      if (turnIds) {
        LengthPrefixed.append(out, message.turnId());
      }
    }

    LengthPrefixed.append(out, Integer.toString(memory.data().size()));
    memory
        .data()
        .forEach(
            (key, value) -> {
              LengthPrefixed.append(out, key);
              LengthPrefixed.append(out, value);
            });

    LengthPrefixed.append(out, Integer.toString(memory.staged().size()));
    for (var record : memory.staged()) {
      LengthPrefixed.append(out, MemoryRecordCodec.encode(record));
    }
    return out.toString();
  }

  public static WorkingMemory decode(String encoded) {
    Objects.requireNonNull(encoded, "encoded");
    var cursor = new LengthPrefixed.Cursor(encoded);
    var version = cursor.next();
    var turnIds = VERSION_WITH_TURN_IDS.equals(version);
    var failedTurns = turnIds || VERSION_WITH_FAILED_TURNS.equals(version);
    if (!VERSION.equals(version) && !failedTurns) {
      throw new IllegalArgumentException("unknown working-memory format version: " + version);
    }
    var scope = MemoryScope.of(cursor.next(), cursor.next());
    var agentId = cursor.next();
    if (!agentId.isEmpty()) {
      scope = scope.withAgent(agentId);
    }
    scope = scope.withSession(cursor.next());
    var summaryText = cursor.next();
    var hasSummary = "1".equals(cursor.next());
    var maxTokens = Integer.parseInt(cursor.next());
    var ttlText = cursor.next();
    // Logs written before #224 carry whole seconds; later ones an ISO-8601 duration.
    var ttl =
        ttlText.startsWith("P") || ttlText.startsWith("-P")
            ? Duration.parse(ttlText)
            : Duration.ofSeconds(Long.parseLong(ttlText));
    var createdAt = Instant.parse(cursor.next());
    var lastAccessedAt = Instant.parse(cursor.next());

    var messageCount = Integer.parseInt(cursor.next());
    var messages = new ArrayList<MemoryMessage>(messageCount);
    for (var i = 0; i < messageCount; i++) {
      var role = MemoryMessage.Role.valueOf(cursor.next());
      var content = cursor.next();
      var at = Instant.parse(cursor.next());
      var persisted = cursor.next();
      var message = MemoryMessage.of(role, content, at);
      if (!persisted.isEmpty()) {
        message = message.markPersisted(Instant.parse(persisted));
      }
      if (failedTurns && "1".equals(cursor.next())) {
        message = message.markFailed();
      }
      if (turnIds) {
        message = message.withId(cursor.next());
      }
      messages.add(message);
    }

    var dataCount = Integer.parseInt(cursor.next());
    var data = new LinkedHashMap<String, String>(dataCount);
    for (var i = 0; i < dataCount; i++) {
      data.put(cursor.next(), cursor.next());
    }

    var stagedCount = Integer.parseInt(cursor.next());
    var staged = new ArrayList<com.integrallis.memory.api.model.MemoryRecord>(stagedCount);
    for (var i = 0; i < stagedCount; i++) {
      staged.add(MemoryRecordCodec.decode(cursor.next()));
    }

    return new WorkingMemory(
        scope,
        messages,
        hasSummary ? Optional.of(summaryText) : Optional.empty(),
        staged,
        data,
        maxTokens,
        ttl,
        createdAt,
        lastAccessedAt);
  }
}
