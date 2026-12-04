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
import com.integrallis.memory.api.model.MemoryMessage;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * The extractor that keeps turns as they were said: every unconsumed user or assistant message
 * becomes one episodic memory, role-prefixed, dated by the message.
 *
 * <p>It exists so a session can be promoted and compacted without a model: compaction folds only
 * turns extraction has consumed (a turn that was never offered to long-term memory must not be
 * summarised away), and the deployable retrieval configuration measured in E112 indexes turns, not
 * facts. The hosted fact extractor is a different extractor behind the same interface, and which
 * one a deployment runs is a setting, not a constant.
 */
public final class TurnExtractor implements MemoryExtractor {

  /** The built-in type conversation turns are stored under. */
  public static final String TYPE_ID = "episodic";

  private final Set<MemoryMessage.Role> roles;

  /** Keeps user and assistant turns; system and tool messages belong to the history layer. */
  public TurnExtractor() {
    this(Set.of(MemoryMessage.Role.USER, MemoryMessage.Role.ASSISTANT));
  }

  public TurnExtractor(Set<MemoryMessage.Role> roles) {
    this.roles = Set.copyOf(Objects.requireNonNull(roles, "roles"));
  }

  @Override
  public List<ExtractedMemory> extract(List<MemoryMessage> messages, Instant now) {
    var out = new ArrayList<ExtractedMemory>();
    for (var message : messages) {
      if (!roles.contains(message.role()) || message.content().isBlank()) {
        continue;
      }
      out.add(
          new ExtractedMemory(
              TYPE_ID,
              message.role().name().toLowerCase() + ": " + message.content().strip(),
              List.of(),
              List.of(),
              Optional.ofNullable(message.createdAt()),
              // One memory per turn: its source is that turn alone (#278).
              List.of(message.turnId())));
    }
    return List.copyOf(out);
  }
}
