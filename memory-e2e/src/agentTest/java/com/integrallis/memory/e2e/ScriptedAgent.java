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
package com.integrallis.memory.e2e;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;

/**
 * An agent whose next call to the server is decided by code from what the server has answered so
 * far: the agent loop a YAML scenario cannot express, because YAML has no branching on a response.
 *
 * <p>A subclass implements {@link #next(Transcript)}: given every call made so far and its
 * response, return the next call, or empty to stop. {@link #call()} runs that loop against the
 * agent's own {@link ServerClient}, bounded by {@link #maxTurns}, and returns the transcript, so
 * several agents run concurrently as plain {@link Callable}s ({@link AgentRun}). A turn that needs
 * a model's words gets them from a {@link com.integrallis.memory.inference.ChatModel}; in CI that
 * is a recorded one ({@link AgentModels}), so the loop stays deterministic.
 *
 * <p>Every request carries the agent's identity: {@link #userId} and {@link #agentId} are added to
 * a body (or to the query of a GET) by the helpers below, the way a client library acting for one
 * agent would.
 */
abstract class ScriptedAgent implements Callable<ScriptedAgent.Transcript> {

  /** One request an agent sends; {@code why} is printed with it, for the log. */
  record Call(String method, String path, Map<String, Object> body, String why) {}

  /** A call and what the server answered. */
  record Turn(Call call, ServerClient.Response response) {}

  /** Everything an agent did, in order. */
  record Transcript(String agentId, List<Turn> turns) {

    /** The last response, if any call has been made. */
    Optional<ServerClient.Response> last() {
      return turns.isEmpty() ? Optional.empty() : Optional.of(turns.getLast().response());
    }

    /** The turns whose call {@code why} starts with {@code prefix}. */
    List<Turn> because(String prefix) {
      return turns.stream().filter(t -> t.call().why().startsWith(prefix)).toList();
    }
  }

  final String userId;
  final String agentId;
  final int maxTurns;
  private ServerClient http;

  ScriptedAgent(String userId, String agentId, int maxTurns) {
    this.userId = userId;
    this.agentId = agentId;
    this.maxTurns = maxTurns;
  }

  /** Binds the agent to a running server; {@link AgentRun} calls it before {@link #call()}. */
  ScriptedAgent on(ServerClient client) {
    this.http = client;
    return this;
  }

  /** The next call given everything so far, or empty to stop. */
  abstract Optional<Call> next(Transcript sofar);

  @Override
  public Transcript call() {
    if (http == null) {
      throw new IllegalStateException(agentId + " is not bound to a server");
    }
    var transcript = new Transcript(agentId, new ArrayList<>());
    for (var turn = 0; turn < maxTurns; turn++) {
      var call = next(transcript);
      if (call.isEmpty()) {
        return transcript;
      }
      var c = call.get();
      var response = http.send(c.method(), c.path(), c.body());
      System.out.printf(
          "[agent] %s turn %d %s %s (%s) -> %d%n",
          agentId, turn + 1, c.method(), c.path(), c.why(), response.status());
      transcript.turns().add(new Turn(c, response));
    }
    throw new AssertionError(
        agentId + " did not finish within " + maxTurns + " turns: " + transcript.turns());
  }

  /** {@code POST /api/v1/memories} as this agent. */
  Call remember(String text, String why) {
    return new Call(
        "POST",
        "/api/v1/memories",
        Map.of(
            "userId", userId,
            "agentId", agentId,
            "authority", "AGENT",
            "memoryType", "semantic",
            "text", text),
        why);
  }

  /** {@code POST /api/v1/memories/search} as this agent. */
  Call recall(String query, int limit, String why) {
    return new Call(
        "POST",
        "/api/v1/memories/search",
        Map.of("userId", userId, "agentId", agentId, "query", query, "limit", limit),
        why);
  }

  /** {@code GET /api/v1/memories/semantic/{id}} as this agent. */
  Call get(String id, String why) {
    return new Call(
        "GET",
        "/api/v1/memories/semantic/"
            + java.net.URLEncoder.encode(id, java.nio.charset.StandardCharsets.UTF_8)
            + "?userId="
            + userId
            + "&agentId="
            + agentId,
        null,
        why);
  }

  /** Pauses between polls, so an agent waiting for another does not spin. */
  static void pause() {
    try {
      Thread.sleep(200);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted", e);
    }
  }
}
