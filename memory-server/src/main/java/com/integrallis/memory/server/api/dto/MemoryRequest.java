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

import jakarta.validation.constraints.NotBlank;
import java.util.List;

/**
 * Request body for storing a memory, ported from the reference's {@code
 * controller/dto/MemoryRequest.java:15-33}. {@code namespace} maps to our tenant and defaults to
 * {@code "default"} as the reference did. A field it has no component for is refused with a 400
 * naming it (#471).
 */
public record MemoryRequest(
    @NotBlank(message = "Text is required") String text,
    @NotBlank(message = "Memory type is required") String memoryType,
    @NotBlank(message = "User ID is required") String userId,
    String namespace,
    String sessionId,
    // Which ingestion path produced this text -- a connector, a tool, the user typing. NOT who
    // wrote the record: an agent induced to store a poisoned page writes it under its own
    // identity, so keying trust on the writer cannot see the attack at all. The source is set by
    // the pipeline that fetched the content, and is the thing a deployment can actually rank.
    String source,
    // When the content was true, as opposed to when it reached us. Supersession asks which claim
    // holds *now*, and answering that with arrival time is only right when arrival preserves
    // source order — which concurrent ingestion does not. A document that states a fact and then
    // corrects it encodes the correction in its ordering, and a caller that knows that ordering
    // says so here. Absent, arrival time is used, which is the old behaviour.
    String occurredAt,
    List<String> topics,
    List<String> entities,
    Boolean pinned,
    // Whose authority the write carries (#22): HUMAN, HOOK, VERIFIER, AGENT, AGENT_TOOL, FILE_EDIT,
    // PIPELINE, IMPORT or CONSOLIDATION. Required: a write without one is refused with 400, never
    // given a default. Declared by the caller, so it is exactly as trustworthy as the caller's
    // authentication; the scope's write policy decides what each authority may do.
    String authority,
    // The agent writing, when an agent is the principal (#83): the memory is scoped to it, and
    // under
    // agent isolation other agents read it only through a grant. Absent means the user writes.
    String agentId,
    // The authored lifecycle (#58), under OKF's names: draft, stable or deprecated. Surfaced on
    // every hit, never filtered on. A value that is not one of the three is a 400.
    String status,
    // The author's review instant (#58, #367): an ISO 8601 datetime with an offset, as the OKF
    // v0.2 text writes it, or a YYYY-MM-DD date, read as the start of that date, UTC. Maintenance
    // retires the memory as STALE from that instant. Stored and returned as written. Anything
    // else, including a datetime without an offset, is a 400. On an update, absent keeps the old
    // value.
    String staleAfter,
    // An attested computation (#59): the value came from this computation, not an opinion. The
    // text is stored whole (never split into facts), because the attestation is about this text.
    // One naming nothing is a 400. On an update, absent drops the old attestation when the text
    // changes: a new value does not inherit the attestation of the one it replaces.
    AttestationBody attestation,
    // When the content became true (#128), ISO-8601: a backdated fact. Unlike occurredAt, which
    // stamps both timelines, this moves valid time only; the record is still recorded as known
    // from its arrival, so a question asked as of before the arrival does not see it. Exclusive
    // with occurredAt.
    String validFrom,
    // A claim's subject and relation (#128), given together: stored as the claim keys
    // contradiction detection and history read, so a later claim about the same pair supersedes
    // this one. A request declaring either is stored whole, never split into extracted facts.
    // Keyed as fact extraction keys them (#193): the subject by ClaimSubject.key, the predicate by
    // the server's PredicateResolver, so a stated and an extracted claim on one fact share a key.
    String subject,
    String predicate,
    // The asserted value (#193), optional and only with a subject and predicate, kept beside the
    // key as an extracted fact keeps it: the claim graph and the key-value validator read it.
    String object,
    // Refused when present (#193): cardinality is the relation's, declared once in the vocabulary,
    // and admission reads nothing else (MemoryStore#isMultiValued). Bound only so that a client
    // sending it is told so, rather than having it accepted and ignored.
    Boolean singleValued,
    // Metadata accepts typed agent fields (#40) plus an optional stored summary on any type.
    // task (taskId, progress, blockedBy, blocks), skill (skill, trigger), decision (rationale,
    // derivedFrom) and identity (aspect) accept only their own type's keys. All types may carry
    // contextSummary.text/sourceHash/model/promptVersion; sourceHash must match the full text.
    // These are asserted derivative provenance, never authority or trust. An explicit summary
    // keeps its source whole instead of extracting facts. Updates retain absent fields; an empty
    // value removes a field, and removing a summary requires clearing all four summary keys.
    java.util.Map<String, String> metadata) {

  /** Jackson 3 refuses to map a missing field into a primitive; absent means unpinned. */
  public boolean isPinned() {
    return Boolean.TRUE.equals(pinned);
  }
}
