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

import java.util.Objects;

/**
 * One input a proposed change rests on (#27): a record of the input generation, or a span of an
 * input transcript.
 *
 * <p>A change with nothing cited is refused ({@link Deliberation}). A reviewer asked to accept
 * "merge these two" or "this is stale" has to be able to read what the job read, and a citation is
 * checked against the inputs when the proposal is assembled ({@link StagedDream}), so it cannot
 * name a record the generation did not hold or a span the transcript did not have.
 */
public sealed interface Citation {

  /**
   * A record of the input generation, at the version the job saw.
   *
   * @param recordId the record
   * @param contentHash its {@link com.integrallis.memory.api.model.MemoryRecord#contentHash()} in
   *     the input generation, so a later edit of the record is detectable
   */
  record RecordInput(String recordId, String contentHash) implements Citation {

    public RecordInput {
      Objects.requireNonNull(recordId, "recordId");
      Objects.requireNonNull(contentHash, "contentHash");
    }
  }

  /**
   * A run of messages in an input transcript.
   *
   * @param sessionId the transcript's session
   * @param from the first message cited, zero-based, inclusive
   * @param to the message after the last one cited, exclusive; greater than {@code from}
   */
  record TranscriptSpan(String sessionId, int from, int to) implements Citation {

    public TranscriptSpan {
      Objects.requireNonNull(sessionId, "sessionId");
      if (from < 0 || to <= from) {
        throw new IllegalArgumentException(
            "a transcript span needs 0 <= from < to, got [" + from + ", " + to + ")");
      }
    }
  }
}
