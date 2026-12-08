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
package com.integrallis.memory.server.api.dto;

import java.time.Instant;
import java.util.List;

/**
 * A working-memory session as the server holds it: the summary compaction has written, the raw
 * turns still kept, and the budget the transcript is held to.
 *
 * @param sessionId the session's id within the subject's scope
 * @param userId the subject
 * @param summary the folded transcript so far, or null when nothing has been folded
 * @param messages the raw turns, oldest first
 * @param staged how many extracted memories await promotion
 * @param maxTokens the transcript budget (estimated at four characters per token)
 * @param estimatedTokens the transcript's estimated size
 * @param overBudget whether the transcript has outgrown its budget
 * @param lastAccessedAt when the session was last touched
 * @param compacted how many turns the last call folded (append and compact), else 0
 * @param promoted how many memories the last call promoted (append and promote), else 0
 */
public record SessionResponse(
    String sessionId,
    String userId,
    String summary,
    List<Turn> messages,
    int staged,
    int maxTokens,
    int estimatedTokens,
    boolean overBudget,
    Instant lastAccessedAt,
    int compacted,
    int promoted) {

  /**
   * The partition, under the name requests now give it (#457): the same value as {@code userId},
   * which responses keep for the clients that read it.
   */
  @com.fasterxml.jackson.annotation.JsonProperty("scope")
  public String scope() {
    return userId;
  }

  /**
   * One raw turn: its id (what {@code DELETE /api/v1/sessions/{id}/messages/{turnId}} forgets,
   * #278), who said it, what, when, whether extraction has consumed it, whether its model call
   * failed (#296), leaving it unanswered and out of extraction and context, and whether a framework
   * hid it (#349: a guardrail removed it, or a chat memory was cleared), which keeps it out of
   * extraction and context too.
   */
  public record Turn(
      String id,
      String role,
      String content,
      Instant createdAt,
      boolean persisted,
      boolean failed,
      boolean hidden) {}
}
