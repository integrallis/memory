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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * The {@code task.begin}, {@code task.note}, {@code task.end} and {@code task.status} steps: task
 * scopes for coding agents over {@code /api/v1/tasks} (#292), read in TaskController.java and
 * TaskRequests.java.
 *
 * <ul>
 *   <li>{@code task.begin: {userId, namespace, agentId, parentTaskId, contextQuery, contextLimit,
 *       onUnsettled}} posts the body to {@code /api/v1/tasks} (begin, 201).
 *   <li>{@code task.note: {taskId, userId, namespace, agentId, text, memoryType}} posts the rest to
 *       {@code /api/v1/tasks/{taskId}/notes} (note, 201).
 *   <li>{@code task.end: {taskId, userId, namespace, agentId, outcome, reason, authority, command,
 *       exitCode, reportHash}} posts the rest to {@code /api/v1/tasks/{taskId}/end} (end, 200).
 *   <li>{@code task.status: {taskId, userId, namespace, agentId}} gets {@code
 *       /api/v1/tasks/{taskId}} with the caller as query parameters (status, 200).
 * </ul>
 *
 * The task routes are strict about their fields (a field they do not take is a 400), so the body is
 * sent as written apart from {@code taskId}, which goes into the path.
 */
final class TaskSteps {

  /** A request the step sends. */
  record Request(String method, String path, JsonNode body) {}

  private TaskSteps() {}

  static Request request(String kind, JsonNode args) {
    return switch (kind) {
      case "task.begin" -> new Request("POST", "/api/v1/tasks", args);
      case "task.note" ->
          new Request("POST", "/api/v1/tasks/" + taskId(args) + "/notes", withoutTaskId(args));
      case "task.end" ->
          new Request("POST", "/api/v1/tasks/" + taskId(args) + "/end", withoutTaskId(args));
      case "task.status" ->
          new Request(
              "GET",
              "/api/v1/tasks/" + taskId(args) + query(args, "userId", "namespace", "agentId"),
              null);
      default -> throw new IllegalArgumentException("not a task step: " + kind);
    };
  }

  /** What a scenario expects when it names no status: 201 for a create, 200 otherwise. */
  static int defaultStatus(String kind) {
    return kind.equals("task.begin") || kind.equals("task.note") ? 201 : 200;
  }

  private static String taskId(JsonNode args) {
    var id = args.path("taskId").asText("");
    if (id.isBlank()) {
      throw new IllegalArgumentException("a task step needs taskId; read " + args);
    }
    return URLEncoder.encode(id, StandardCharsets.UTF_8);
  }

  private static JsonNode withoutTaskId(JsonNode args) {
    var copy = ((ObjectNode) args).deepCopy();
    copy.remove("taskId");
    return copy;
  }

  private static String query(JsonNode args, String... names) {
    List<String> parts = new ArrayList<>();
    for (var name : names) {
      var value = args.get(name);
      if (value != null && !value.isNull()) {
        parts.add(
            URLEncoder.encode(name, StandardCharsets.UTF_8)
                + "="
                + URLEncoder.encode(value.asText(), StandardCharsets.UTF_8));
      }
    }
    return parts.isEmpty() ? "" : "?" + String.join("&", parts);
  }
}
