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
package com.integrallis.memory.core.dreaming;

import com.integrallis.memory.api.model.MemoryMessage;
import java.util.List;
import java.util.Objects;

/**
 * One session's conversation, as a dreaming job reads it (#27).
 *
 * <p>The second input of {@link Dream#propose}: the generation says what is remembered, the
 * transcripts say what was said, and a stage that invalidates or verifies a memory cites the span
 * of a transcript that justifies it ({@link Citation.TranscriptSpan}). Immutable, so a stage cannot
 * edit what it was shown.
 *
 * @param sessionId the session the messages belong to; non-blank
 * @param agentId the agent whose session it is, or empty for the user's own; a stage acts on a
 *     record from these turns only when the record is this owner's ({@link DreamStages})
 * @param messages the turns, in order; copied
 */
public record Transcript(
    String sessionId, java.util.Optional<String> agentId, List<MemoryMessage> messages) {

  public Transcript {
    Objects.requireNonNull(sessionId, "sessionId");
    Objects.requireNonNull(agentId, "agentId");
    if (sessionId.isBlank()) {
      throw new IllegalArgumentException("sessionId must not be blank");
    }
    messages = List.copyOf(messages);
  }

  /** A transcript of the user's own session: no agent owns it. */
  public Transcript(String sessionId, List<MemoryMessage> messages) {
    this(sessionId, java.util.Optional.empty(), messages);
  }

  /**
   * A SHA-256 over what was said: each message's role, time and text, in order.
   *
   * <p>{@link MemoryMessage#persistedAt()} is left out on purpose. It records whether extraction
   * has consumed a turn, which is processing state, not conversation; a transcript re-read after
   * extraction ran is the same transcript.
   */
  public String contentHash() {
    var digest = new FieldDigest().add("transcript-v1").add(sessionId);
    for (var message : messages) {
      digest.add(message.role().name()).add(message.createdAt().toString()).add(message.content());
    }
    return digest.hex();
  }

  /** What a proposal records about this transcript: enough to tell later which one it read. */
  public Ref ref() {
    return new Ref(sessionId, messages.size(), contentHash());
  }

  /**
   * A transcript as a proposal names it.
   *
   * @param sessionId the session
   * @param messages how many messages it held when read
   * @param hash its {@link Transcript#contentHash()} when read
   */
  public record Ref(String sessionId, int messages, String hash) {

    public Ref {
      Objects.requireNonNull(sessionId, "sessionId");
      Objects.requireNonNull(hash, "hash");
      if (messages < 0) {
        throw new IllegalArgumentException("messages must not be negative: " + messages);
      }
    }
  }
}
