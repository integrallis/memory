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
package com.integrallis.memory.server.structured;

import com.integrallis.memory.mcp.StructuredMemoryTools;
import com.integrallis.memory.server.api.dto.ApiResponse;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Authenticated structured lifecycle REST and framework-neutral MCP tool bridge. */
@RestController
@RequestMapping("/api/v1/structured/{tenant}/{subject}")
@ConditionalOnProperty(name = "memory.server.structured.enabled", havingValue = "true")
public class StructuredMemoryController {
  private final StructuredAccess access;
  private final StructuredSessions sessions;
  private final tools.jackson.databind.ObjectMapper json;

  public StructuredMemoryController(
      StructuredAccess access,
      StructuredSessions sessions,
      tools.jackson.databind.ObjectMapper json) {
    this.access = access;
    this.sessions = sessions;
    this.json = json;
  }

  @PostMapping("/events")
  public ApiResponse<Object> ingest(
      @RequestHeader(value = "Authorization", required = false) String authorization,
      @PathVariable String tenant,
      @PathVariable String subject,
      @com.integrallis.memory.server.api.RequestKeys(
              checkedBy = "StructuredMemoryTools: exactly the tool's argument")
          @RequestBody
          Map<String, Object> body) {
    return invoke(authorization, tenant, subject, "cantor_ingest", body);
  }

  @PostMapping("/resolutions")
  public ApiResponse<Object> resolve(
      @RequestHeader(value = "Authorization", required = false) String authorization,
      @PathVariable String tenant,
      @PathVariable String subject,
      @com.integrallis.memory.server.api.RequestKeys(
              checkedBy = "StructuredMemoryTools: exactly the tool's argument")
          @RequestBody
          Map<String, Object> body) {
    return invoke(authorization, tenant, subject, "cantor_resolve", body);
  }

  @PostMapping("/retrieve")
  public ApiResponse<Object> retrieve(
      @RequestHeader(value = "Authorization", required = false) String authorization,
      @PathVariable String tenant,
      @PathVariable String subject,
      @com.integrallis.memory.server.api.RequestKeys(
              checkedBy = "StructuredMemoryTools.query: exactly the query fields")
          @RequestBody
          Map<String, Object> query) {
    return invoke(authorization, tenant, subject, "cantor_retrieve", Map.of("query", query));
  }

  @GetMapping("/snapshot")
  public ApiResponse<Object> snapshot(
      @RequestHeader(value = "Authorization", required = false) String authorization,
      @PathVariable String tenant,
      @PathVariable String subject) {
    return invoke(authorization, tenant, subject, "cantor_snapshot", Map.of());
  }

  @GetMapping("/tools")
  public ApiResponse<List<Map<String, Object>>> tools(
      @RequestHeader(value = "Authorization", required = false) String authorization,
      @PathVariable String tenant,
      @PathVariable String subject) {
    return ApiResponse.success(
        bound(authorization, tenant, subject).specs().stream()
            .map(
                spec ->
                    Map.<String, Object>of(
                        "name",
                        spec.name(),
                        "description",
                        spec.description(),
                        "parameters",
                        spec.parameters()))
            .toList());
  }

  @PostMapping("/tools/{name}")
  public ApiResponse<Object> invoke(
      @RequestHeader(value = "Authorization", required = false) String authorization,
      @PathVariable String tenant,
      @PathVariable String subject,
      @PathVariable String name,
      @com.integrallis.memory.server.api.RequestKeys(
              checkedBy = "StructuredMemoryTools: exactly the tool's argument")
          @RequestBody
          Map<String, Object> arguments) {
    var spec =
        bound(authorization, tenant, subject).specs().stream()
            .filter(value -> value.name().equals(name))
            .findFirst()
            .orElseThrow(
                () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown structured tool"));
    String result = spec.call(arguments);
    return ApiResponse.success(json.readValue(result, Object.class));
  }

  private StructuredMemoryTools bound(String authorization, String tenant, String subject) {
    var principal = access.authenticate(authorization);
    return new StructuredMemoryTools(
        sessions.session(principal, tenant, subject), principal, json::writeValueAsString);
  }

  @ExceptionHandler(SecurityException.class)
  ResponseEntity<ApiResponse<Object>> denied() {
    return ResponseEntity.status(HttpStatus.FORBIDDEN)
        .body(ApiResponse.error("Structured scope or source is not authorized"));
  }

  @ExceptionHandler({
    IllegalArgumentException.class,
    ArithmeticException.class,
    NullPointerException.class
  })
  ResponseEntity<ApiResponse<Object>> invalid() {
    return ResponseEntity.badRequest().body(ApiResponse.error("Invalid structured request"));
  }

  @ExceptionHandler(IllegalStateException.class)
  ResponseEntity<ApiResponse<Object>> conflict() {
    return ResponseEntity.status(HttpStatus.CONFLICT)
        .body(ApiResponse.error("Structured history conflict; inspect before retrying"));
  }

  @ExceptionHandler(UncheckedIOException.class)
  ResponseEntity<ApiResponse<Object>> storage() {
    sessions.storageFailure();
    return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
        .body(
            ApiResponse.error("Storage outcome is uncertain; inspect and restart before retrying"));
  }
}
