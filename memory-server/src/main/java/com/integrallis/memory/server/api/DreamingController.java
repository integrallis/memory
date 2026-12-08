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

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.dreaming.Citation;
import com.integrallis.memory.core.dreaming.ProposalDiff;
import com.integrallis.memory.core.dreaming.ProposedGeneration;
import com.integrallis.memory.core.dreaming.StaleProposalException;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.facade.ProposalReview;
import com.integrallis.memory.security.SecuredMemoryStore;
import com.integrallis.memory.server.api.dto.ApiResponse;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Dreaming over REST (#30, #29): the manual trigger, the proposals runs kept, and their review.
 *
 * <ul>
 *   <li>{@code POST /run} dreams over the caller's segment now, whatever the triggers say.
 *   <li>{@code GET /proposals} lists the segment's kept proposals, oldest first.
 *   <li>{@code GET /proposals/{id}} returns one in its serialised form ({@code docs/dreaming.md}).
 *   <li>{@code GET /proposals/{id}/diff} renders it as a diff against the segment now: for each
 *       change, its target as the segment holds it, the record it would write, and its
 *       deliberation; {@code current} says whether the segment is still at the proposal's basis.
 *   <li>{@code POST /proposals/{id}/accept} commits it as a compare-and-set against that basis. A
 *       segment that moved since, or a proposal another caller already decided, is 409 with the
 *       segment's current state hash as the ETag and a message naming what changed; nothing is
 *       applied. A refusal before any write (write policy, an id already in use) is 409 too.
 *   <li>{@code POST /proposals/{id}/reject} discards it and writes nothing.
 * </ul>
 *
 * <p>Every call takes {@code userId} and an optional {@code agentId} (an agent acting for that
 * user). Proposals are for their own segment only: an id from another segment is 404. A caller that
 * does not act for the segment, an agent while agent memories are private, and, for accept and
 * reject, a read-only attachment, are 403.
 */
@RestController
@RequestMapping("/api/v1/dreaming")
public class DreamingController {

  private final Memory memory;

  public DreamingController(Memory memory) {
    this.memory = memory;
  }

  /** Runs the dreaming job over the segment now and answers with what it proposed. */
  @PostMapping("/run")
  public ResponseEntity<ApiResponse<Map<String, Object>>> run(
      @RequestParam String userId,
      @RequestParam(required = false) String namespace,
      @RequestParam(required = false) String agentId) {
    var tenant = namespaceOf(namespace);
    var proposal = memory.dream(principalFor(userId, tenant, agentId), segmentOf(userId, tenant));
    return ResponseEntity.ok(ApiResponse.success(summaryOf(proposal)));
  }

  /** The segment's kept proposals, oldest first, each as a summary. */
  @GetMapping("/proposals")
  public ResponseEntity<ApiResponse<List<Map<String, Object>>>> proposals(
      @RequestParam String userId,
      @RequestParam(required = false) String namespace,
      @RequestParam(required = false) String agentId) {
    var tenant = namespaceOf(namespace);
    var listed =
        memory.proposals(principalFor(userId, tenant, agentId), segmentOf(userId, tenant)).stream()
            .map(DreamingController::summaryOf)
            .toList();
    return ResponseEntity.ok(ApiResponse.success(listed, listed.size() + " kept"));
  }

  /** A kept proposal by id, as its one-line JSON; 404 when this segment has none under the id. */
  @GetMapping("/proposals/{id}")
  public ResponseEntity<ApiResponse<Map<String, Object>>> proposal(
      @PathVariable String id,
      @RequestParam String userId,
      @RequestParam(required = false) String namespace,
      @RequestParam(required = false) String agentId) {
    var tenant = namespaceOf(namespace);
    return memory
        .proposal(principalFor(userId, tenant, agentId), segmentOf(userId, tenant), id)
        .map(
            proposal -> {
              var body = summaryOf(proposal);
              body.put("json", callerJson(proposal));
              return ResponseEntity.ok(ApiResponse.success(body));
            })
        .orElseGet(() -> notFound(id, userId));
  }

  /** A kept proposal as a diff against the segment now; 404 when there is none under the id. */
  @GetMapping("/proposals/{id}/diff")
  public ResponseEntity<ApiResponse<Map<String, Object>>> diff(
      @PathVariable String id,
      @RequestParam String userId,
      @RequestParam(required = false) String namespace,
      @RequestParam(required = false) String agentId) {
    var tenant = namespaceOf(namespace);
    return memory
        .proposalDiff(principalFor(userId, tenant, agentId), segmentOf(userId, tenant), id)
        .map(diff -> ResponseEntity.ok(ApiResponse.success(diffOf(diff))))
        .orElseGet(() -> notFound(id, userId));
  }

  /** Accepts a kept proposal as the segment's next generation, if the segment has not moved. */
  @PostMapping("/proposals/{id}/accept")
  public ResponseEntity<ApiResponse<Map<String, Object>>> accept(
      @PathVariable String id,
      @RequestParam String userId,
      @RequestParam(required = false) String namespace,
      @RequestParam(required = false) String agentId) {
    var tenant = namespaceOf(namespace);
    var accepted =
        memory.acceptProposal(principalFor(userId, tenant, agentId), segmentOf(userId, tenant), id);
    var body = new LinkedHashMap<String, Object>();
    body.put("id", accepted.proposalId());
    body.put("acceptedBy", accepted.acceptedBy());
    body.put("basis", accepted.basis().state().orElse(""));
    body.put("state", accepted.state());
    var applied = new ArrayList<Map<String, Object>>();
    for (var each : accepted.applied()) {
      var line = new LinkedHashMap<String, Object>();
      line.put("index", each.index());
      line.put("op", each.operation().name());
      each.target().ifPresent(t -> line.put("target", t));
      each.recordId().ifPresent(r -> line.put("record", r));
      line.put("outcome", each.outcome());
      applied.add(line);
    }
    body.put("applied", applied);
    return ResponseEntity.ok(ApiResponse.success(body, "accepted"));
  }

  /** Discards a kept proposal; writes nothing. 404 when this segment has none under the id. */
  @PostMapping("/proposals/{id}/reject")
  public ResponseEntity<ApiResponse<Map<String, Object>>> reject(
      @PathVariable String id,
      @RequestParam String userId,
      @RequestParam(required = false) String namespace,
      @RequestParam(required = false) String agentId) {
    var tenant = namespaceOf(namespace);
    if (!memory.rejectProposal(
        principalFor(userId, tenant, agentId), segmentOf(userId, tenant), id)) {
      return notFound(id, userId);
    }
    var body = new LinkedHashMap<String, Object>();
    body.put("id", id);
    body.put("rejected", true);
    return ResponseEntity.ok(ApiResponse.success(body, "rejected"));
  }

  private static final tools.jackson.databind.ObjectMapper JSON =
      new tools.jackson.databind.ObjectMapper();

  /**
   * The proposal's JSON line as a caller is shown it (review of #643): its basis without {@code
   * hash}, {@code records} and {@code journalEntries}. Those count, and hash, every record and
   * every journal line of the segment, refusals of reads the caller made of ids hidden from it
   * included, so they told a hidden id from an absent one. The store keeps the full line, and the
   * proposal's id is computed from it; acceptance compares the basis's {@code state}, which this
   * keeps.
   */
  static String callerJson(ProposedGeneration proposal) {
    var line = (tools.jackson.databind.node.ObjectNode) JSON.readTree(proposal.toJson());
    if (line.get("basis") instanceof tools.jackson.databind.node.ObjectNode basis) {
      basis.remove(java.util.List.of("hash", "records", "journalEntries"));
    }
    return JSON.writeValueAsString(line);
  }

  private static Map<String, Object> summaryOf(ProposedGeneration proposal) {
    var body = new LinkedHashMap<String, Object>();
    body.put("id", proposal.id());
    body.put("proposedAt", proposal.proposedAt().toString());
    // Not the basis's content hash or its record count (review of #643): both are over the whole
    // segment, so they move with records and refusal lines the caller is not shown. The state hash
    // stays: acceptance compares it, and a refusal line does not move it.
    body.put("state", proposal.basis().state().orElse(""));
    body.put("transcripts", proposal.transcripts().size());
    body.put("stages", proposal.stages());
    body.put("changes", proposal.changes().size());
    body.put("identity", proposal.isIdentity());
    return body;
  }

  private static Map<String, Object> diffOf(ProposalDiff diff) {
    var body = summaryOf(diff.proposal());
    body.put("currentState", diff.currentState());
    body.put("current", diff.current());
    var entries = new ArrayList<Map<String, Object>>();
    for (var entry : diff.entries()) {
      var line = new LinkedHashMap<String, Object>();
      line.put("index", entry.index());
      line.put("op", entry.operation().name());
      entry.target().ifPresent(t -> line.put("target", t));
      entry.before().ifPresent(r -> line.put("before", recordOf(r)));
      entry.after().ifPresent(r -> line.put("after", recordOf(r)));
      var deliberation = entry.deliberation();
      line.put("stage", deliberation.stage());
      line.put("rationale", deliberation.rationale());
      line.put("authority", deliberation.authority().name());
      var inputs = new ArrayList<String>();
      for (var input : deliberation.inputs()) {
        inputs.add(
            switch (input) {
              case Citation.RecordInput r -> "record " + r.recordId() + " @" + r.contentHash();
              case Citation.TranscriptSpan s ->
                  "session " + s.sessionId() + " [" + s.from() + ", " + s.to() + ")";
            });
      }
      line.put("inputs", inputs);
      entries.add(line);
    }
    body.put("entries", entries);
    return body;
  }

  private static Map<String, Object> recordOf(MemoryRecord record) {
    var body = new LinkedHashMap<String, Object>();
    body.put("id", record.id());
    body.put("type", record.typeId());
    body.put("content", record.content());
    body.put("open", record.validity().isOpenValidity());
    body.put("contentHash", record.contentHash());
    body.put("metadata", record.metadata());
    return body;
  }

  private static <T> ResponseEntity<ApiResponse<T>> notFound(String id, String userId) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND)
        .body(ApiResponse.error("No proposal " + id + " for " + userId));
  }

  /** The user, or an agent acting for them: the same rule the memory endpoints apply. */
  private static Principal principalFor(String userId, String tenant, String agentId) {
    // Under a credential, the credential's principal, the fields narrowed against it (#458 S1).
    return com.integrallis.memory.server.access.RequestIdentity.current()
        .principal(tenant, userId, agentId);
  }

  private static MemoryScope segmentOf(String userId, String tenant) {
    if (userId == null || userId.isBlank()) {
      throw new IllegalArgumentException("userId is required");
    }
    return MemoryScope.of(tenant, userId);
  }

  private static String namespaceOf(String namespace) {
    return com.integrallis.memory.server.access.RequestIdentity.current().tenant(namespace);
  }

  /** The segment moved since the proposal's basis, or it was already decided: 409, current ETag. */
  @ExceptionHandler(StaleProposalException.class)
  public ResponseEntity<ApiResponse<Void>> stale(StaleProposalException e) {
    return ResponseEntity.status(HttpStatus.CONFLICT)
        .eTag("\"" + e.currentState() + "\"")
        .body(ApiResponse.error(e.getMessage()));
  }

  /** Refused before any write, or a write path refused a change after earlier ones landed. */
  @ExceptionHandler({
    ProposalReview.ProposalRefusedException.class,
    ProposalReview.AcceptanceIncompleteException.class
  })
  public ResponseEntity<ApiResponse<Void>> refused(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiResponse.error(e.getMessage()));
  }

  @ExceptionHandler(NoSuchElementException.class)
  public ResponseEntity<ApiResponse<Void>> missing(NoSuchElementException e) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.error(e.getMessage()));
  }

  @ExceptionHandler({
    SecuredMemoryStore.AccessDeniedException.class,
    SecuredMemoryStore.ReadOnlyAttachmentException.class
  })
  public ResponseEntity<ApiResponse<Void>> denied(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
  }

  @ExceptionHandler(IllegalArgumentException.class)
  public ResponseEntity<ApiResponse<Void>> badRequest(IllegalArgumentException e) {
    return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
  }
}
