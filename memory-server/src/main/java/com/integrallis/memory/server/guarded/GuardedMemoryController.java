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
package com.integrallis.memory.server.guarded;

import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.ResourceDescriptor;
import com.integrallis.memory.api.temporal.ScopedTemporalQuery;
import com.integrallis.memory.facade.GuardedMemorySession;
import com.integrallis.memory.mcp.GuardedMemoryTools;
import com.integrallis.memory.mcp.StructuredMemoryTools;
import com.integrallis.memory.server.api.dto.ApiResponse;
import com.integrallis.memory.server.structured.StructuredAccess;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Qualifier;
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

/** Opt-in authenticated REST and host-bound tool bridge, without a new MCP wire transport. */
@RestController
@RequestMapping("/api/v1/guarded-structured/{tenant}/{subject}")
@ConditionalOnProperty(name = "memory.server.guarded.enabled", havingValue = "true")
public class GuardedMemoryController {
  private final StructuredAccess access;
  private final GuardedSessions sessions;
  private final GuardedServerSettings settings;
  private final tools.jackson.databind.ObjectMapper json;

  public GuardedMemoryController(
      @Qualifier("guardedAccess") StructuredAccess access,
      GuardedSessions sessions,
      GuardedServerSettings settings,
      tools.jackson.databind.ObjectMapper json) {
    this.access = access;
    this.sessions = sessions;
    this.settings = settings;
    this.json = json;
  }

  @PostMapping("/events")
  public ApiResponse<Object> ingest(
      @RequestHeader(value = "Authorization", required = false) String authorization,
      @PathVariable String tenant,
      @PathVariable String subject,
      @com.integrallis.memory.server.api.RequestKeys(checkedBy = "GuardedMemoryController.exact")
          @RequestBody
          Map<String, Object> body) {
    var bound = bound(authorization, tenant, subject);
    exact(body, Set.of("events"));
    return ApiResponse.success(
        Map.of(
            "receipts",
            bound
                .session()
                .ingestEvents(bound.principal(), StructuredMemoryTools.events(body, "events"))));
  }

  @PostMapping("/resolutions")
  public ApiResponse<Object> resolve(
      @RequestHeader(value = "Authorization", required = false) String authorization,
      @PathVariable String tenant,
      @PathVariable String subject,
      @com.integrallis.memory.server.api.RequestKeys(checkedBy = "GuardedMemoryController.exact")
          @RequestBody
          Map<String, Object> body) {
    var bound = bound(authorization, tenant, subject);
    exact(body, Set.of("resolutions"));
    return ApiResponse.success(
        Map.of(
            "receipts",
            bound
                .session()
                .resolvePending(
                    bound.principal(), StructuredMemoryTools.events(body, "resolutions"))));
  }

  @PostMapping("/retrieve")
  public ApiResponse<Object> retrieve(
      @RequestHeader(value = "Authorization", required = false) String authorization,
      @PathVariable String tenant,
      @PathVariable String subject,
      @com.integrallis.memory.server.api.RequestKeys(checkedBy = "GuardedMemoryController.exact")
          @RequestBody
          Map<String, Object> body) {
    var bound = bound(authorization, tenant, subject);
    exact(body, Set.of("query", "catalogVersion", "resource"));
    var resource = StructuredMemoryTools.object(body.get("resource"));
    exact(resource, Set.of("entityId", "resourceId", "environment", "relationId"));
    var descriptor =
        new ResourceDescriptor(
            text(resource, "entityId"),
            text(resource, "resourceId"),
            text(resource, "environment"),
            text(resource, "relationId"));
    return ApiResponse.success(
        bound
            .session()
            .retrieveScoped(
                bound.principal(),
                new ScopedTemporalQuery(
                    StructuredMemoryTools.query(StructuredMemoryTools.object(body.get("query"))),
                    text(body, "catalogVersion"),
                    descriptor)));
  }

  @GetMapping("/snapshot")
  public ApiResponse<Object> snapshot(
      @RequestHeader(value = "Authorization", required = false) String authorization,
      @PathVariable String tenant,
      @PathVariable String subject) {
    var bound = bound(authorization, tenant, subject);
    return ApiResponse.success(bound.session().snapshot(bound.principal()));
  }

  @GetMapping("/bindings/{key}/tools")
  public ApiResponse<List<Map<String, Object>>> tools(
      @RequestHeader(value = "Authorization", required = false) String authorization,
      @PathVariable String tenant,
      @PathVariable String subject,
      @PathVariable String key) {
    return ApiResponse.success(
        toolsFor(authorization, tenant, subject, key).specs().stream()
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

  @PostMapping("/bindings/{key}/tools/{name}")
  public ApiResponse<Object> invoke(
      @RequestHeader(value = "Authorization", required = false) String authorization,
      @PathVariable String tenant,
      @PathVariable String subject,
      @PathVariable String key,
      @PathVariable String name,
      @com.integrallis.memory.server.api.RequestKeys(
              checkedBy = "GuardedMemoryTools: exactly the tool's argument")
          @RequestBody
          Map<String, Object> arguments) {
    var spec =
        toolsFor(authorization, tenant, subject, key).specs().stream()
            .filter(tool -> tool.name().equals(name))
            .findFirst()
            .orElseThrow(
                () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown guarded tool"));
    return ApiResponse.success(json.readValue(spec.call(arguments), Object.class));
  }

  private GuardedMemoryTools toolsFor(
      String authorization, String tenant, String subject, String key) {
    var bound = bound(authorization, tenant, subject);
    var descriptor = settings.contract().descriptors().get(key);
    if (descriptor == null)
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown guarded resource binding");
    return new GuardedMemoryTools(
        bound.session(),
        bound.principal(),
        settings.contract().catalogVersion(),
        descriptor,
        json::writeValueAsString);
  }

  private Bound bound(String authorization, String tenant, String subject) {
    var principal = access.authenticate(authorization);
    return new Bound(principal, sessions.session(principal, tenant, subject));
  }

  private static void exact(Map<String, Object> body, Set<String> fields) {
    if (!body.keySet().equals(fields)) throw notExactly(body.keySet(), fields, "this route");
  }

  private static String text(Map<String, Object> body, String key) {
    if (!(body.get(key) instanceof String value))
      throw new IllegalArgumentException("Expected string field");
    return value;
  }

  @ExceptionHandler(SecurityException.class)
  ResponseEntity<ApiResponse<Object>> denied() {
    return ResponseEntity.status(HttpStatus.FORBIDDEN)
        .body(ApiResponse.error("Guarded scope or source is not authorized"));
  }

  @ExceptionHandler({
    IllegalArgumentException.class,
    ArithmeticException.class,
    NullPointerException.class
  })
  ResponseEntity<ApiResponse<Object>> invalid() {
    return ResponseEntity.badRequest().body(ApiResponse.error("Invalid guarded request"));
  }

  @ExceptionHandler(IllegalStateException.class)
  ResponseEntity<ApiResponse<Object>> conflict() {
    return ResponseEntity.status(HttpStatus.CONFLICT)
        .body(ApiResponse.error("Guarded history conflict; inspect before retrying"));
  }

  @ExceptionHandler(UncheckedIOException.class)
  ResponseEntity<ApiResponse<Object>> storage() {
    sessions.storageFailure();
    return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
        .body(
            ApiResponse.error("Storage outcome is uncertain; inspect and restart before retrying"));
  }

  private record Bound(Principal principal, GuardedMemorySession session) {}

  /** The 400 for a body that is not exactly {@code fields}, naming what is extra and missing. */
  private static IllegalArgumentException notExactly(
      java.util.Set<String> named, java.util.Set<String> fields, String what) {
    var unknown = new java.util.TreeSet<>(named);
    unknown.removeAll(fields);
    var missing = new java.util.TreeSet<>(fields);
    missing.removeAll(named);
    return new IllegalArgumentException(
        (unknown.isEmpty() ? "" : "unknown fields " + unknown + "; ")
            + (missing.isEmpty() ? "" : "missing fields " + missing + "; ")
            + what
            + " takes "
            + new java.util.TreeSet<>(fields));
  }
}
