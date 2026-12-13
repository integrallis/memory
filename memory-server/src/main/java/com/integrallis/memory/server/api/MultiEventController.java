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

import com.integrallis.memory.api.inference.ClaimSubject;
import com.integrallis.memory.api.inference.PredicateResolver;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.InvalidationEvent;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.api.temporal.StaleEventException;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.security.SecuredMemoryStore;
import com.integrallis.memory.server.access.IdentityRefused;
import com.integrallis.memory.server.access.RequestIdentity;
import com.integrallis.memory.server.api.dto.ApiResponse;
import com.integrallis.memory.server.profile.MemoryProfile;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Credential-only, previewed event retirement across partitions (#461). */
@RestController
@RequestMapping("/api/v1/events")
public class MultiEventController {
  private static final int MAX_PARTITIONS = 64;
  private static final int MAX_MATCHES = 1000;
  private final Memory memory;
  private final boolean enabled;
  private final PredicateResolver predicates;
  private final EventPreviews previews = new EventPreviews(Clock.systemUTC());

  public MultiEventController(Memory memory, MemoryProfile profile, PredicateResolver predicates) {
    this.memory = memory;
    this.enabled = profile.eventsEnabled();
    this.predicates = predicates;
  }

  /** Counts and source ids in one authorized partition. */
  public record Partition(String scope, List<String> ids, int total) {}

  /** An opaque one-shot plan id, expiring ten minutes after preview. */
  public record Preview(String previewId, List<Partition> partitions, int total) {}

  /** Sources closed by the apply; historical records remain available. */
  public record Applied(List<Partition> partitions, int total) {}

  @PostMapping("/preview")
  public ApiResponse<Preview> preview(
      @RequestKeys({
            "namespace",
            "scopes",
            "agentId",
            "source",
            "subject",
            "predicate",
            "reason",
            "authority",
            "occurredAt",
            "reference"
          })
          @RequestBody
          Map<String, Object> request) {
    var identity = identity();
    var tenant = identity.tenant(optional(request, "namespace"));
    var agent = optional(request, "agentId");
    var selected = callers(identity, tenant, agent, request.get("scopes"));
    var source = required(request, "source");
    selected.keySet().forEach(s -> identity.source(Optional.of(source), s.scopeId()));
    var now = Instant.now();
    var subject = ClaimSubject.key(required(request, "subject"));
    if (subject.isBlank()) throw new IllegalArgumentException("subject is required");
    var predicate = required(request, "predicate");
    if (!predicate.contains("*")) predicate = predicates.resolve(predicate);
    if (predicate.isBlank()) throw new IllegalArgumentException("predicate is required");
    var occurred = optional(request, "occurredAt");
    var event =
        new InvalidationEvent(
            source,
            subject,
            predicate,
            InvalidationReason.valueOf(required(request, "reason").toUpperCase(Locale.ROOT)),
            occurred == null ? now : Instant.parse(occurred),
            now,
            identity.authority(WriteAuthority.parse(required(request, "authority"))),
            optional(request, "reference"));
    var plan = memory.previewEvent(selected, event);
    var partitions =
        described(
            plan.partitions().entrySet().stream()
                .collect(
                    java.util.stream.Collectors.toMap(Map.Entry::getKey, e -> e.getValue().ids())));
    var total = total(partitions);
    if (total > MAX_MATCHES)
      throw new IllegalArgumentException("event preview exceeds 1000 matches; narrow the event");
    var id = previews.retain(owner(identity, tenant), agent, plan);
    return ApiResponse.success(new Preview(id, partitions, total), "nothing retired");
  }

  @PostMapping("/apply")
  public ApiResponse<Applied> apply(
      @RequestKeys({"namespace", "previewId"}) @RequestBody Map<String, Object> request) {
    var identity = identity();
    var tenant = identity.tenant(optional(request, "namespace"));
    var pending = previews.take(required(request, "previewId"), owner(identity, tenant));
    var selected = new LinkedHashMap<MemoryScope, Principal>();
    pending
        .plan()
        .partitions()
        .keySet()
        .forEach(
            scope -> {
              selected.put(scope, identity.principal(tenant, scope.scopeId(), pending.agent()));
              identity.source(Optional.of(pending.plan().event().source()), scope.scopeId());
            });
    identity.authority(pending.plan().event().authority());
    var partitions = described(memory.applyEvent(selected, pending.plan()));
    return ApiResponse.success(new Applied(partitions, total(partitions)), "event applied");
  }

  private RequestIdentity identity() {
    if (!enabled)
      throw new ResponseStatusException(HttpStatus.CONFLICT, "invalidation events are disabled");
    var identity = RequestIdentity.current();
    if (identity.asserted())
      throw new IdentityRefused("multi-partition events require credential identity");
    identity.requireCapability("events:multi");
    return identity;
  }

  private static EventPreviews.Owner owner(RequestIdentity identity, String tenant) {
    return new EventPreviews.Owner(tenant, identity.binding().principal().orElseThrow());
  }

  private Map<MemoryScope, Principal> callers(
      RequestIdentity identity, String tenant, String agent, Object scopes) {
    var wildcard = "*".equals(scopes);
    var names = new TreeSet<String>();
    if (wildcard) {
      memory.engine().segments().stream()
          .filter(s -> tenant.equals(s.tenantId()))
          .forEach(s -> names.add(s.scopeId()));
    } else if (scopes instanceof List<?> list && !list.isEmpty()) {
      for (var item : list) {
        if (!(item instanceof String text) || text.isBlank() || text.equals("*"))
          throw new IllegalArgumentException("scopes must be a nonempty list of partitions or '*'");
        if (!names.add(text))
          throw new IllegalArgumentException("scopes must not repeat a partition");
      }
    } else
      throw new IllegalArgumentException("scopes must be a nonempty list of partitions or '*'");
    var selected = new LinkedHashMap<MemoryScope, Principal>();
    for (var name : names) {
      try {
        var who = identity.principal(tenant, name, agent);
        selected.put(MemoryScope.of(tenant, name), who);
      } catch (IdentityRefused denied) {
        if (!wildcard) throw denied;
      }
      if (selected.size() > MAX_PARTITIONS)
        throw new IllegalArgumentException("event preview exceeds 64 partitions; narrow scopes");
    }
    if (selected.isEmpty()) throw new IdentityRefused("no writable partition selected");
    return selected;
  }

  private static List<Partition> described(Map<MemoryScope, List<String>> closed) {
    var result = new ArrayList<Partition>();
    closed.entrySet().stream()
        .sorted(Map.Entry.comparingByKey(java.util.Comparator.comparing(MemoryScope::scopeId)))
        .forEach(
            e ->
                result.add(new Partition(e.getKey().scopeId(), e.getValue(), e.getValue().size())));
    return List.copyOf(result);
  }

  private static int total(List<Partition> partitions) {
    return partitions.stream().mapToInt(Partition::total).sum();
  }

  private static String optional(Map<String, Object> request, String name) {
    var value = request.get(name);
    if (value == null) return null;
    if (!(value instanceof String text)) throw new IllegalArgumentException(name + " must be text");
    return text.isBlank() ? null : text;
  }

  private static String required(Map<String, Object> request, String name) {
    var value = optional(request, name);
    if (value == null) throw new IllegalArgumentException(name + " is required");
    return value;
  }

  @ExceptionHandler({EventPreviews.Unavailable.class, StaleEventException.class})
  ResponseEntity<ApiResponse<Void>> stale(RuntimeException failure) {
    return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiResponse.error(failure.getMessage()));
  }

  @ExceptionHandler(EventPreviews.CapacityExceeded.class)
  ResponseEntity<ApiResponse<Void>> full(EventPreviews.CapacityExceeded failure) {
    return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
        .body(ApiResponse.error(failure.getMessage()));
  }

  @ExceptionHandler({
    SecuredMemoryStore.AccessDeniedException.class,
    SecuredMemoryStore.ReadOnlyAttachmentException.class
  })
  ResponseEntity<ApiResponse<Void>> forbidden() {
    return ResponseEntity.status(HttpStatus.FORBIDDEN)
        .body(ApiResponse.error("event access refused; nothing was closed"));
  }

  @ExceptionHandler({IllegalArgumentException.class, java.time.format.DateTimeParseException.class})
  ResponseEntity<ApiResponse<Void>> badRequest(RuntimeException failure) {
    return ResponseEntity.badRequest().body(ApiResponse.error(failure.getMessage()));
  }
}
