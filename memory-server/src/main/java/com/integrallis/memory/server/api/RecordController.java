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
package com.integrallis.memory.server.api;

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.security.SecuredMemoryStore;
import com.integrallis.memory.server.api.dto.ApiResponse;
import com.integrallis.memory.server.api.dto.MemoryResponse;
import java.time.Instant;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Memories by id, every version of one, the segment's memories and its journal, each read as the
 * principal the request names (#128): the reads the {@code memory} command line needs that the
 * reference-shaped {@code /api/v1/memories} does not offer.
 *
 * <p>Every read goes through the facade as that principal ({@code userId}, in {@code namespace}, as
 * {@code agentId} when given), in that principal's own segment, so access control, attachments and
 * agent isolation (#83) apply exactly as they do on the facade: another agent's private memory is a
 * 403, and a version or a journal line the caller may not read is left out.
 */
@RestController
@RequestMapping("/api/v1")
public class RecordController {

  private final Memory memory;

  public RecordController(Memory memory) {
    this.memory = memory;
  }

  /**
   * Records as responses, marked stale under {@code memory.server.retrieval.exclude-stale} (#58).
   */
  private java.util.function.Function<com.integrallis.memory.api.model.MemoryRecord, MemoryResponse>
      render() {
    return MemoryResponse.rendering(memory.engine().excludeStale());
  }

  /** One memory by id, any version, with no type needed; its content hash is the ETag. */
  @GetMapping("/records/{id}")
  public ResponseEntity<ApiResponse<MemoryResponse>> record(
      @PathVariable String id,
      @RequestParam(value = "userId", required = false) String userId,
      @RequestParam(value = "namespace", required = false) String namespace,
      @RequestParam(value = "agentId", required = false) String agentId) {
    var request = Request.of(userId, namespace, agentId);
    return memory
        .get(request.who(), request.scope(), id)
        .map(
            record ->
                ResponseEntity.ok()
                    .eTag("\"" + record.contentHash() + "\"")
                    .body(ApiResponse.success(render().apply(record))))
        .orElseGet(
            () ->
                ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(ApiResponse.error("Memory not found")));
  }

  /** Every version of the memory {@code id} belongs to, oldest first; 404 when there is none. */
  @GetMapping("/records/{id}/versions")
  public ResponseEntity<ApiResponse<List<MemoryResponse>>> versions(
      @PathVariable String id,
      @RequestParam(value = "userId", required = false) String userId,
      @RequestParam(value = "namespace", required = false) String namespace,
      @RequestParam(value = "agentId", required = false) String agentId) {
    var request = Request.of(userId, namespace, agentId);
    var versions = memory.versions(request.who(), request.scope(), id);
    if (versions.isEmpty()) {
      return ResponseEntity.status(HttpStatus.NOT_FOUND)
          .body(ApiResponse.error("Memory not found"));
    }
    return ResponseEntity.ok(ApiResponse.success(versions.stream().map(render()).toList()));
  }

  /**
   * The segment's memories the caller may read, every version, oldest first: all of them, or with
   * {@code since} those whose transaction time moved at or after it (recorded, superseded or
   * invalidated then).
   *
   * <p>With {@code validAt} and/or {@code knownAt} (#193) it is the segment as of an instant, with
   * no query: only the versions true in the world at {@code validAt} and/or held as the current
   * record at {@code knownAt}, by {@link MemoryFilter#matches}. An axis not named constrains
   * nothing. A candidate held for review (#84) is a stored version and is listed, marked by its
   * {@code review} metadata, where recall withholds it.
   *
   * <p>With {@code limit} (1 to {@value #MAX_PAGE}) the answer is one page, in the same order
   * (transaction time, then id), and the {@value #NEXT_CURSOR_HEADER} header carries the {@code
   * cursor} of the next page, absent on the last (#840). Without {@code limit} every matching
   * version is returned at once, as before. A {@code limit} that is empty, not a number or out of
   * range, a {@code cursor} without {@code limit}, or a malformed {@code cursor} is a 400. A cursor
   * is a position, not a credential: the segment read is always the caller's, so a well-formed
   * cursor the server did not issue only chooses where in that segment the page starts.
   */
  @GetMapping("/records")
  public ResponseEntity<ApiResponse<List<MemoryResponse>>> records(
      @RequestParam(value = "userId", required = false) String userId,
      @RequestParam(value = "namespace", required = false) String namespace,
      @RequestParam(value = "agentId", required = false) String agentId,
      @RequestParam(value = "since", required = false) String since,
      @RequestParam(value = "validAt", required = false) String validAt,
      @RequestParam(value = "knownAt", required = false) String knownAt,
      @RequestParam(value = "limit", required = false) String limitParameter,
      @RequestParam(value = "cursor", required = false) String cursor) {
    var request = Request.of(userId, namespace, agentId);
    var from = instantOf("since", since).orElse(Instant.MIN);
    var limit = pageSize(limitParameter);
    if (limit != null && (limit < 1 || limit > MAX_PAGE)) {
      throw new IllegalArgumentException(
          "limit must be between 1 and " + MAX_PAGE + ", got " + limit);
    }
    if (cursor != null && limit == null) {
      throw new IllegalArgumentException("cursor needs limit");
    }
    var after = cursor == null ? null : Cursor.parse(cursor);
    // The point-in-time set (#193): the versions that held at validAt and/or were the current
    // record at knownAt, decided by MemoryFilter.matches, the reference semantics every store's
    // filter must agree with. Unlike recall, an axis left out is not constrained, so validAt alone
    // reads what was true then whenever it was recorded, and neither reads every version.
    var filter = MemoryFilter.any();
    var valid = instantOf("validAt", validAt);
    if (valid.isPresent()) {
      filter = filter.validAt(valid.get());
    }
    var known = instantOf("knownAt", knownAt);
    if (known.isPresent()) {
      filter = filter.knownAt(known.get());
    }
    var matching = filter;
    var selected =
        memory.since(request.who(), request.scope(), from).stream().filter(matching::matches);
    if (limit == null) {
      return ResponseEntity.ok(ApiResponse.success(selected.map(render()).toList()));
    }
    // A page (#840): only the page is rendered and serialised, in the unpaged list's order
    // (transaction time, then id), and the next page starts strictly after the last record served,
    // so pages concatenate to the unpaged list. The segment is still read whole to select the
    // page, as every segment scan is; what is bounded is the response the server builds.
    var ordered =
        selected
            .filter(record -> after == null || Cursor.of(record).compareTo(after) > 0)
            .sorted(java.util.Comparator.comparing(Cursor::of))
            .limit(limit + 1L)
            .toList();
    var page = ordered.subList(0, Math.min(limit, ordered.size()));
    var response = ResponseEntity.ok();
    if (ordered.size() > limit) {
      response.header(NEXT_CURSOR_HEADER, Cursor.of(page.get(page.size() - 1)).encode());
    }
    return response.body(ApiResponse.success(page.stream().map(render()).toList()));
  }

  /**
   * {@code limit} as given: absent is unpaged; present it must be an integer, so an empty {@code
   * limit=} is a 400 rather than silently unpaged.
   */
  private static Integer pageSize(String value) {
    if (value == null) {
      return null;
    }
    try {
      return Integer.valueOf(value.trim());
    } catch (NumberFormatException malformed) {
      throw new IllegalArgumentException(
          "limit must be an integer, got '" + value + "'", malformed);
    }
  }

  /** The largest page {@code GET /records} serves. */
  static final int MAX_PAGE = 1000;

  /** The response header that carries the cursor of the next page; absent on the last page. */
  public static final String NEXT_CURSOR_HEADER = "Memory-Next-Cursor";

  /** A position in the records' order: transaction time, then id. Opaque to clients. */
  record Cursor(Instant recordedAt, String id) implements Comparable<Cursor> {

    static Cursor of(com.integrallis.memory.api.model.MemoryRecord record) {
      return new Cursor(record.validity().recordedAt(), record.id());
    }

    String encode() {
      return java.util.Base64.getUrlEncoder()
          .withoutPadding()
          .encodeToString(
              (recordedAt + "\n" + id).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    static Cursor parse(String value) {
      try {
        var text =
            new String(
                java.util.Base64.getUrlDecoder().decode(value),
                java.nio.charset.StandardCharsets.UTF_8);
        var split = text.indexOf('\n');
        if (split < 1 || split == text.length() - 1) {
          throw new IllegalArgumentException("malformed cursor");
        }
        return new Cursor(Instant.parse(text.substring(0, split)), text.substring(split + 1));
      } catch (IllegalArgumentException | java.time.DateTimeException malformed) {
        throw new IllegalArgumentException("malformed cursor", malformed);
      }
    }

    @Override
    public int compareTo(Cursor other) {
      var byTime = recordedAt.compareTo(other.recordedAt);
      return byTime != 0 ? byTime : id.compareTo(other.id);
    }
  }

  /** An optional ISO-8601 instant from a request parameter; a 400 naming it when malformed. */
  private static java.util.Optional<Instant> instantOf(String name, String value) {
    if (value == null || value.isBlank()) {
      return java.util.Optional.empty();
    }
    try {
      return java.util.Optional.of(Instant.parse(value.trim()));
    } catch (java.time.format.DateTimeParseException malformed) {
      throw new IllegalArgumentException(
          name + " must be an ISO-8601 instant, got '" + value + "'", malformed);
    }
  }

  /**
   * The segment's journal as the caller may read it, one v1 line per decision in sequence order;
   * 409 when this server keeps no readable journal ({@code memory.server.audit.journal}), which is
   * not the same answer as "no decisions".
   */
  @GetMapping("/journal")
  public ResponseEntity<ApiResponse<List<String>>> journal(
      @RequestParam(value = "userId", required = false) String userId,
      @RequestParam(value = "namespace", required = false) String namespace,
      @RequestParam(value = "agentId", required = false) String agentId) {
    var request = Request.of(userId, namespace, agentId);
    var entries = memory.journal(request.who(), request.scope());
    if (entries.isEmpty()) {
      return ResponseEntity.status(HttpStatus.CONFLICT)
          .body(
              ApiResponse.error(
                  "no readable journal on this server (memory.server.audit.journal)"));
    }
    return ResponseEntity.ok(
        ApiResponse.success(
            entries.get().stream().map(AdmissionJournal.Entry::toJsonLine).toList()));
  }

  @ExceptionHandler(IllegalArgumentException.class)
  public ResponseEntity<ApiResponse<Void>> badRequest(IllegalArgumentException e) {
    return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
  }

  @ExceptionHandler(SecuredMemoryStore.AccessDeniedException.class)
  public ResponseEntity<ApiResponse<Void>> denied(SecuredMemoryStore.AccessDeniedException e) {
    return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
  }

  /** The principal and segment a request names; a missing user is a 400. */
  private record Request(Principal who, MemoryScope scope) {
    static Request of(String userId, String namespace, String agentId) {
      if (userId == null || userId.isBlank()) {
        throw new IllegalArgumentException("userId is required");
      }
      // Narrowed against the credential (#458 S1).
      var identity = com.integrallis.memory.server.access.RequestIdentity.current();
      var tenant = identity.tenant(namespace);
      var who = identity.principal(tenant, userId, agentId);
      return new Request(who, MemoryScope.of(tenant, userId));
    }
  }
}
