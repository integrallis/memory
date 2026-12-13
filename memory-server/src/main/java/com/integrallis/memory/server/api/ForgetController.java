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

import com.integrallis.memory.api.erasure.ForgetCertificate;
import com.integrallis.memory.api.erasure.ForgetPreview;
import com.integrallis.memory.api.erasure.ForgetRefusedException;
import com.integrallis.memory.api.erasure.ForgetSelector;
import com.integrallis.memory.api.erasure.StaleForgetException;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.security.SecuredMemoryStore;
import com.integrallis.memory.server.api.dto.ApiResponse;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Scoped, previewable forget over REST (#85), always two steps. {@code POST
 * /api/v1/memories/forget/preview} with {@code userId}, {@code namespace} and any of {@code type},
 * {@code predicate}, {@code from}, {@code to}, {@code author} (#460: the author the engine stamped
 * on the record), {@code query} (with an optional {@code limit}, 1 to 100, default 10: what recall
 * answers for the query) lists what would be forgotten (at most 100 ids) with the segment state
 * hash the preview is bound to, and retires nothing. {@code POST /api/v1/memories/forget/apply}
 * with {@code previewId}, {@code authority}, an optional {@code reason} and optional {@code ids}
 * (absent: every listed id) retires exactly those memories and answers with a certificate. A forget
 * retires by claim and never deletes; erasure removes bytes.
 *
 * <p>Status codes: 409 for an apply without a dry run, or whose segment moved since it (with the
 * current state hash as the ETag; nothing is retired and the caller previews again); 400 for ids
 * outside the dry run, a missing or unknown authority, or a malformed window; 403 for a read-only
 * attachment, a write policy that does not let the authority supersede, or an agent naming another
 * agent's memory.
 */
@RestController
@RequestMapping("/api/v1/memories/forget")
public class ForgetController {

  /**
   * The fields each route reads. Anything else is refused (#231): a dropped narrowing field widens
   * what is previewed, and a misnamed {@code ids} on apply retires the whole preview.
   */
  private static final java.util.Set<String> PREVIEW_FIELDS =
      java.util.Set.of(
          "userId",
          "namespace",
          "type",
          "predicate",
          "from",
          "to",
          "query",
          "limit",
          "author",
          "scopes");

  private static final java.util.Set<String> APPLY_FIELDS =
      java.util.Set.of("userId", "namespace", "previewId", "authority", "ids", "reason", "scopes");

  /** The only {@code scopes} a forget takes: every partition the credential reaches (#460). */
  static final String EVERY_PARTITION = "*";

  /** The prefix of a composite preview's id, so an apply knows which kind it names. */
  static final String COMPOSITE_PREFIX = "forget-author-";

  /**
   * Composite dry runs awaiting an apply, by preview id (#460). Held in memory; a restart voids
   * them, as it voids every dry run. At most eight per principal/tenant and 128 overall, expiring
   * after ten minutes; each composite retains at most 64 matching partitions (#744).
   */
  private final com.integrallis.memory.core.PreviewRegistry<Composite> composites =
      new com.integrallis.memory.core.PreviewRegistry<>(
          java.time.Clock.systemUTC(), java.time.Duration.ofMinutes(10), 128, 8);

  /**
   * A composite dry run: who took it (the credential's principal, or {@code *} under asserted
   * identity), in which tenant, and the per-partition dry runs it is made of.
   */
  private record Composite(String caller, String tenant, List<PendingPartition> partitions) {}

  /**
   * Retain references only; the response's matched and derived-id lists need not stay in memory.
   */
  private record PendingPartition(MemoryScope scope, String previewId) {}

  /**
   * A forget by author across every partition the caller reaches (#460): one preview id over the
   * per-partition dry runs, each listing what it would retire there.
   *
   * @param previewId what the apply cites
   * @param selector the selector every partition was previewed under
   * @param partitions the partitions with a match, each its own dry run
   * @param total matches over all of them
   */
  public record CompositePreview(
      String previewId, String selector, List<ForgetPreview> partitions, int total) {}

  /**
   * What an apply of a composite dry run did in one partition: {@code applied} with its
   * certificate, or {@code refused} with why (the partition moved since the dry run, or its policy
   * or attachment refused), nothing retired there.
   */
  public record PartitionOutcome(
      String scope, String outcome, ForgetCertificate certificate, String error) {}

  /** What an apply of a composite dry run did, partition by partition. */
  public record CompositeOutcome(
      String previewId, int applied, int refused, List<PartitionOutcome> partitions) {}

  private final Memory memory;

  public ForgetController(Memory memory) {
    this.memory = memory;
  }

  @PostMapping("/preview")
  public ResponseEntity<? extends ApiResponse<?>> preview(
      @com.integrallis.memory.server.api.RequestKeys(
              checkedBy = "ForgetController.requireKnown: PREVIEW_FIELDS",
              partition = true)
          @RequestBody
          Map<String, Object> request) {
    requireKnown(request, PREVIEW_FIELDS, "preview");
    if (request.containsKey("scopes")) {
      return compositePreview(request);
    }
    var userId =
        text(request, "userId")
            .orElseThrow(() -> new IllegalArgumentException("userId is required"));
    var identity = com.integrallis.memory.server.access.RequestIdentity.current();
    var tenant = identity.tenant(text(request, "namespace").orElse(null));
    var query = text(request, "query");
    var limit = text(request, "limit");
    if (limit.isPresent() && query.isEmpty()) {
      throw new IllegalArgumentException("limit is given with query");
    }
    var selector =
        new ForgetSelector(
            text(request, "type"),
            text(request, "predicate"),
            text(request, "from").map(Instant::parse),
            text(request, "to").map(Instant::parse),
            query,
            limit.map(ForgetController::limitOf).orElse(ForgetSelector.DEFAULT_QUERY_LIMIT),
            text(request, "author"));
    var preview =
        memory.forgetPreview(
            identity.principal(tenant, userId, null), MemoryScope.of(tenant, userId), selector);
    return ResponseEntity.ok(
        ApiResponse.success(preview, preview.total() + " matched; nothing retired"));
  }

  @PostMapping("/apply")
  public ResponseEntity<? extends ApiResponse<?>> apply(
      @com.integrallis.memory.server.api.RequestKeys(
              checkedBy = "ForgetController.requireKnown: APPLY_FIELDS",
              partition = true)
          @RequestBody
          Map<String, Object> request) {
    requireKnown(request, APPLY_FIELDS, "apply");
    if (request.containsKey("scopes")) {
      return compositeApply(request);
    }
    var userId =
        text(request, "userId")
            .orElseThrow(() -> new IllegalArgumentException("userId is required"));
    var identity = com.integrallis.memory.server.access.RequestIdentity.current();
    var tenant = identity.tenant(text(request, "namespace").orElse(null));
    var previewId =
        text(request, "previewId")
            .orElseThrow(
                () -> new IllegalStateException("previewId is required: preview the forget first"));
    var authority =
        identity.authority(
            WriteAuthority.parse(
                text(request, "authority")
                    .orElseThrow(
                        () -> new SecuredMemoryStore.MissingWriteAuthorityException("(forget)"))));
    var ids =
        request.get("ids") instanceof List<?> list
            ? list.stream().map(String::valueOf).toList()
            : null;
    var certificate =
        memory.forgetApply(
            identity.principal(tenant, userId, null),
            MemoryScope.of(tenant, userId),
            previewId,
            ids,
            authority,
            text(request, "reason").orElse(null));
    return ResponseEntity.ok(
        ApiResponse.success(
            certificate, "retired " + certificate.forgotten().size() + " memories"));
  }

  /**
   * The dry run of a forget by author across partitions (#460, proposal section 7.4): {@code
   * scopes: "*"} with an {@code author}, and the capability {@value
   * com.integrallis.memory.server.access.RequestIdentity#FORGET_AUTHOR}. Every partition of the
   * tenant the credential reaches (its allowlist, then membership, exactly as a single-partition
   * request is gated) is previewed as a single-partition forget would be; a partition it does not
   * reach is left out, never named.
   */
  private ResponseEntity<ApiResponse<CompositePreview>> compositePreview(
      Map<String, Object> request) {
    requireEveryPartition(request);
    var author =
        text(request, "author")
            .orElseThrow(
                () ->
                    new IllegalArgumentException(
                        "scopes is taken with author only: a forget across partitions is by"
                            + " author"));
    var identity = com.integrallis.memory.server.access.RequestIdentity.current();
    identity.requireCapability(com.integrallis.memory.server.access.RequestIdentity.FORGET_AUTHOR);
    var tenant = identity.tenant(text(request, "namespace").orElse(null));
    var query = text(request, "query");
    var limit = text(request, "limit");
    if (limit.isPresent() && query.isEmpty()) {
      throw new IllegalArgumentException("limit is given with query");
    }
    var selector =
        new ForgetSelector(
            text(request, "type"),
            text(request, "predicate"),
            text(request, "from").map(Instant::parse),
            text(request, "to").map(Instant::parse),
            query,
            limit.map(ForgetController::limitOf).orElse(ForgetSelector.DEFAULT_QUERY_LIMIT),
            Optional.of(author));
    var owner = new com.integrallis.memory.core.PreviewRegistry.Owner(tenant, callerOf(identity));
    composites.checkCapacity(owner);
    var partitions = new java.util.ArrayList<ForgetPreview>();
    var callers = new java.util.HashMap<String, com.integrallis.memory.api.security.Principal>();
    var total = 0;
    try {
      for (var segment : partitionsOf(tenant)) {
        com.integrallis.memory.api.security.Principal who;
        try {
          who = identity.principal(tenant, segment, null);
        } catch (com.integrallis.memory.server.access.IdentityRefused unreachable) {
          continue;
        }
        var preview = memory.forgetPreview(who, MemoryScope.of(tenant, segment), selector);
        if (preview.total() > 0) {
          callers.put(segment, who);
          partitions.add(preview);
          total += preview.total();
          if (partitions.size() > 64) {
            throw new IllegalArgumentException(
                "author preview exceeds 64 matching partitions; narrow the selector");
          }
        } else {
          memory.discardForgetPreview(who, preview.scope(), preview.previewId());
        }
      }
      var previewId = COMPOSITE_PREFIX + java.util.UUID.randomUUID();
      composites.put(
          previewId,
          owner,
          new Composite(
              callerOf(identity),
              tenant,
              partitions.stream()
                  .map(p -> new PendingPartition(p.scope(), p.previewId()))
                  .toList()));
      var answer =
          new CompositePreview(previewId, selector.describe(), List.copyOf(partitions), total);
      return ResponseEntity.ok(
          ApiResponse.success(
              answer, total + " matched in " + partitions.size() + " partitions; nothing retired"));
    } catch (RuntimeException failed) {
      for (var partition : partitions) {
        memory.discardForgetPreview(
            callers.get(partition.scope().scopeId()), partition.scope(), partition.previewId());
      }
      throw failed;
    }
  }

  /**
   * Applies a composite dry run, partition by partition (#460). Each partition's apply is the
   * single-partition apply, bound to that partition's state at the dry run and checked under that
   * segment's write lock; the store holds no lock over several segments, so the composite is not
   * atomic, and the answer says what happened in each: {@code applied}, or {@code refused} with
   * nothing retired there. 200 when every partition applied; 409 when any did not, with the same
   * per-partition answer.
   */
  private ResponseEntity<ApiResponse<CompositeOutcome>> compositeApply(
      Map<String, Object> request) {
    requireEveryPartition(request);
    if (request.containsKey("userId") || request.containsKey("ids")) {
      throw new IllegalArgumentException(
          "a forget across partitions applies its whole dry run: it takes neither userId nor ids");
    }
    var identity = com.integrallis.memory.server.access.RequestIdentity.current();
    identity.requireCapability(com.integrallis.memory.server.access.RequestIdentity.FORGET_AUTHOR);
    var tenant = identity.tenant(text(request, "namespace").orElse(null));
    var previewId =
        text(request, "previewId")
            .orElseThrow(
                () -> new IllegalStateException("previewId is required: preview the forget first"));
    var authority =
        identity.authority(
            WriteAuthority.parse(
                text(request, "authority")
                    .orElseThrow(
                        () -> new SecuredMemoryStore.MissingWriteAuthorityException("(forget)"))));
    var owner = new com.integrallis.memory.core.PreviewRegistry.Owner(tenant, callerOf(identity));
    var composite = composites.get(previewId, owner);
    if (composite == null
        || !composite.caller().equals(callerOf(identity))
        || !composite.tenant().equals(tenant)
        || !composites.remove(previewId, owner, composite)) {
      throw new IllegalStateException(
          "no dry run " + previewId + " by this caller in this tenant: preview the forget first");
    }
    var reason = text(request, "reason").orElse(null);
    var outcomes = new java.util.ArrayList<PartitionOutcome>();
    var applied = 0;
    for (var partition : composite.partitions()) {
      var segment = partition.scope().scopeId();
      try {
        var who = identity.principal(tenant, segment, null);
        var certificate =
            memory.forgetApply(
                who,
                MemoryScope.of(tenant, segment),
                partition.previewId(),
                null,
                authority,
                reason);
        outcomes.add(new PartitionOutcome(segment, "applied", certificate, null));
        applied++;
      } catch (IllegalStateException
          | IllegalArgumentException
          | ForgetRefusedException
          | SecuredMemoryStore.AccessDeniedException
          | SecuredMemoryStore.ReadOnlyAttachmentException
          | com.integrallis.memory.server.access.IdentityRefused refused) {
        outcomes.add(new PartitionOutcome(segment, "refused", null, refused.getMessage()));
      }
    }
    var refused = outcomes.size() - applied;
    var answer = new CompositeOutcome(previewId, applied, refused, List.copyOf(outcomes));
    var message = "applied in " + applied + " partitions, refused in " + refused;
    return refused == 0
        ? ResponseEntity.ok(ApiResponse.success(answer, message))
        : ResponseEntity.status(HttpStatus.CONFLICT).body(ApiResponse.success(answer, message));
  }

  private static void requireEveryPartition(Map<String, Object> request) {
    if (!EVERY_PARTITION.equals(request.get("scopes"))) {
      throw new IllegalArgumentException(
          "a forget takes scopes \"*\" only (every partition the credential reaches); name one"
              + " partition with userId or scope instead");
    }
    if (request.containsKey("userId")) {
      throw new IllegalArgumentException("scopes and userId (or scope) are mutually exclusive");
    }
  }

  /** The partitions of {@code tenant} the store holds, in a stable order. */
  private List<String> partitionsOf(String tenant) {
    return memory.engine().segments().stream()
        .filter(segment -> segment.tenantId().equals(tenant))
        .map(MemoryScope::scopeId)
        .distinct()
        .sorted()
        .toList();
  }

  /** Who a composite dry run belongs to: the credential's principal, {@code *} when asserted. */
  private static String callerOf(com.integrallis.memory.server.access.RequestIdentity identity) {
    return identity.binding().principal().orElse(EVERY_PARTITION);
  }

  private static void requireKnown(
      Map<String, Object> request, java.util.Set<String> fields, String route) {
    var unknown = new java.util.TreeSet<>(request.keySet());
    unknown.removeAll(fields);
    if (!unknown.isEmpty()) {
      throw new IllegalArgumentException(
          "forget "
              + route
              + " does not take "
              + unknown
              + "; it takes "
              + new java.util.TreeSet<>(fields)
              + (unknown.contains("memoryType") ? " (the type is named type here)" : ""));
    }
  }

  private static int limitOf(String value) {
    try {
      return Integer.parseInt(value.strip());
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("limit must be a whole number: " + value, e);
    }
  }

  /**
   * The selectors a dry run takes, as {@code /api/v1/config} reports them ({@code
   * forgetSelectors}): one string a harness can assert whole.
   */
  public static String describeSelectors() {
    return "type predicate from to author scopes=*(author,forget:author) query=recall(limit default "
        + ForgetSelector.DEFAULT_QUERY_LIMIT
        + " max "
        + ForgetSelector.CAP
        + ",touch=false) dryRun=mandatory apply=ids-from-dry-run";
  }

  private static Optional<String> text(Map<String, Object> request, String key) {
    var value = request.get(key);
    return value == null || String.valueOf(value).isBlank()
        ? Optional.empty()
        : Optional.of(String.valueOf(value));
  }

  /** The segment moved since the dry run: 409 with the current state hash as the ETag. */
  @ExceptionHandler(StaleForgetException.class)
  public ResponseEntity<ApiResponse<Void>> stale(StaleForgetException e) {
    return ResponseEntity.status(HttpStatus.CONFLICT)
        .eTag("\"" + e.currentState() + "\"")
        .body(ApiResponse.error(e.getMessage()));
  }

  @ExceptionHandler(com.integrallis.memory.core.PreviewRegistry.CapacityExceededException.class)
  public ResponseEntity<ApiResponse<Void>> full(
      com.integrallis.memory.core.PreviewRegistry.CapacityExceededException e) {
    return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
        .body(ApiResponse.error(e.getMessage()));
  }

  @ExceptionHandler(IllegalStateException.class)
  public ResponseEntity<ApiResponse<Void>> noDryRun(IllegalStateException e) {
    return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiResponse.error(e.getMessage()));
  }

  @ExceptionHandler({IllegalArgumentException.class, java.time.format.DateTimeParseException.class})
  public ResponseEntity<ApiResponse<Void>> badRequest(RuntimeException e) {
    return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
  }

  @ExceptionHandler({
    SecuredMemoryStore.AccessDeniedException.class,
    SecuredMemoryStore.ReadOnlyAttachmentException.class,
    ForgetRefusedException.class
  })
  public ResponseEntity<ApiResponse<Void>> denied(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
  }
}
