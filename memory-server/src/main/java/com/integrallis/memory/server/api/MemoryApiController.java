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

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.model.AuthoredStatus;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.Attestation;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.api.temporal.StaleAfter;
import com.integrallis.memory.api.types.MemoryTypePolicy;
import com.integrallis.memory.api.types.MemoryTypeSpec;
import com.integrallis.memory.core.LifecycleMaintenance;
import com.integrallis.memory.core.types.TypeRegistry;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.security.SecuredMemoryStore;
import com.integrallis.memory.server.access.RequestIdentity;
import com.integrallis.memory.server.api.dto.ApiResponse;
import com.integrallis.memory.server.api.dto.MemoryRequest;
import com.integrallis.memory.server.api.dto.MemoryResponse;
import com.integrallis.memory.server.api.dto.SearchRequest;
import jakarta.validation.Valid;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.json.JsonWriteFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * The reference system's memory REST surface over this library's facade, ported endpoint-for-
 * endpoint from {@code controller/MemoryApiController.java:61-324} so external harness adapters
 * (the benchmark's {@code methods/*_memory_server.py}) drive both systems identically.
 *
 * <p>Deliberate divergences, each carried by the engine's bi-temporal invariant and recorded in
 * PORTING.md:
 *
 * <ul>
 *   <li><b>DELETE retires, never deletes</b> — the record's validity closes under a RETRACTED
 *       claim; it stops surfacing in search but its history stays answerable, and GET still finds
 *       it. The reference deleted bytes.
 *   <li><b>PUT supersedes, never mutates</b> — the old record is invalidated under a SUPERSEDED
 *       claim and the update admitted as a new record with a new id. The reference edited in place.
 *   <li><b>GET, PUT and DELETE by id name a user</b> (#175) — they read only that user's segment,
 *       as that principal. The reference's ids were global and its get and delete took no user.
 *   <li><b>Ignored search fields are warn-logged</b>, once per field — the retrieval profile is
 *       fixed per server run and the RAPTOR/reranking subsystems don't exist here yet; a switch
 *       that silently does nothing poisons any measurement made through it.
 * </ul>
 *
 * <p>Identity comes from {@link RequestIdentity}: credential modes narrow tenant, partition and
 * agent against the authenticated binding and live membership. Asserted mode trusts request
 * identity only under the operator's configured trust boundary.
 */
@RestController
@RequestMapping("/api/v1/memories")
public class MemoryApiController {

  private static final Logger log = LoggerFactory.getLogger(MemoryApiController.class);

  /**
   * How many known relations to offer the extractor. Enough to cover a corpus's working vocabulary
   * without turning the system prompt into the corpus: FactConsolidation settles around 60-70
   * distinct predicates after canonicalisation (E18), so this holds the whole of one and truncates
   * a sprawling one by frequency rather than by chance.
   */
  /**
   * How many known relations extraction is offered, on the document path and the session path alike
   * (#72).
   */
  static final int KNOWN_PREDICATES = 80;

  /**
   * The policy for a type, or {@link MemoryTypePolicy#inherit()} for an unknown or absent one.
   *
   * <p>Unknown types never reach here — {@code requireKnownType} rejects them first — but
   * inheriting is the safe answer either way: an unrecognised type must behave like the server,
   * never like some default of its own.
   */
  private MemoryTypePolicy policyFor(String typeId) {
    return policyFor(types, typeId);
  }

  private static MemoryTypePolicy policyFor(TypeRegistry types, String typeId) {
    if (typeId == null || typeId.isBlank()) {
      return MemoryTypePolicy.inherit();
    }
    return types.spec(typeId).map(MemoryTypeSpec::policy).orElseGet(MemoryTypePolicy::inherit);
  }

  /**
   * Whether a text of type {@code typeId} is atomised into claims: its type's {@code extractClaims}
   * policy, unset inheriting the server's setting. One rule for the document path and the session
   * path (#72), so the policy means the same on both.
   */
  static boolean extractsClaims(TypeRegistry types, String typeId) {
    return policyFor(types, typeId).extractClaims().orElse(true);
  }

  private final Memory memory;

  private final TypeRegistry types;
  private final com.integrallis.memory.server.consolidation.ConsolidationService consolidation;
  private final com.integrallis.memory.mcp.MemoryTools tools;
  private final com.integrallis.memory.server.trunk.TrunkService trunks;
  private final com.integrallis.memory.api.provenance.TrustPolicy trustPolicy;
  private final com.integrallis.memory.server.access.TrustCredentials trustCredentials;
  private final com.integrallis.memory.api.inference.FactExtractor factExtractor;
  private final org.springframework.beans.factory.ObjectProvider<
          com.integrallis.memory.api.inference.Summarizer>
      summarizers;
  private final String serverRetrievalMode;
  private final com.integrallis.memory.api.inference.PredicateResolver predicates;
  private final Set<String> warnedFields = ConcurrentHashMap.newKeySet();

  public MemoryApiController(
      Memory memory,
      TypeRegistry types,
      com.integrallis.memory.server.consolidation.ConsolidationService consolidation,
      com.integrallis.memory.mcp.MemoryTools tools,
      com.integrallis.memory.server.trunk.TrunkService trunks,
      com.integrallis.memory.api.provenance.TrustPolicy trustPolicy,
      com.integrallis.memory.server.access.TrustCredentials trustCredentials,
      com.integrallis.memory.api.inference.FactExtractor factExtractor,
      org.springframework.beans.factory.ObjectProvider<
              com.integrallis.memory.api.inference.Summarizer>
          summarizers,
      com.integrallis.memory.api.query.RetrievalSettings retrieval,
      com.integrallis.memory.api.inference.PredicateResolver predicates) {
    this.memory = memory;
    this.types = types;
    this.consolidation = consolidation;
    this.tools = tools;
    this.trunks = trunks;
    this.trustPolicy = trustPolicy;
    this.trustCredentials = trustCredentials;
    this.factExtractor = factExtractor;
    this.summarizers = summarizers;
    // The mode the server applies, the profile's or the property's (review of #588), named as
    // memory.server.retrieval.mode spells it.
    this.serverRetrievalMode =
        retrieval.semanticEnabled() && retrieval.lexicalEnabled()
            ? "hybrid"
            : retrieval.semanticEnabled() ? "semantic" : "lexical";
    this.predicates = predicates;
  }

  // ------------------------------------------------------------------
  // Store — the reference's createMemory, MemoryApiController.java:61-113
  // ------------------------------------------------------------------

  @PostMapping
  public ResponseEntity<ApiResponse<MemoryResponse>> createMemory(
      @org.springframework.web.bind.annotation.RequestHeader(
              value = ERASURE_EPOCH_REQUEST,
              required = false)
          Long readEpoch,
      @org.springframework.web.bind.annotation.RequestHeader(
              value = com.integrallis.memory.server.access.TrustCredentials.HEADER,
              required = false)
          String trustCredential,
      @Valid @RequestBody MemoryRequest request) {
    requireKnownType(request.memoryType());

    // Refused before anything else runs (#22), fact extraction included: a write with no authority,
    // or one naming no authority, costs nothing and is a 400.
    var authority = authorityOf(request);
    var tenant = namespaceOf(request.namespace());
    var scope = scopeFor(tenant, request.userId(), request.agentId(), request.sessionId());
    // A client derivation (#340): refused before anything runs when the segment was erased since
    // the client read it. The single-record write below rechecks under the store's lock.
    if (readEpoch != null) {
      memory.engine().requireEpoch(scope, readEpoch);
    }

    var metadata = new HashMap<String, String>();
    metadata.put(WriteAuthority.KEY, authority.name());
    // The receiver decides how much this is believed. Anything the payload claimed is dropped
    // first: honouring a caller-declared level would be an elaborate way of asking a hostile
    // party how much to believe them, and it walks straight past the supersession gate.
    // Keyed on where the CONTENT came from, not on who wrote the record. The attack this defends
    // against induces the agent to store the poison itself, so writer identity is the attacker's
    // identity too; the ingestion path is not.
    // Raised trust is bound to the credential presented, never to the body (#504 review, owner
    // decision "restrict first"): a source the deployment trusts above REPORTED writes only with
    // its own X-Trust-Credential, and naming it without one is refused before anything runs.
    var named =
        request.source() == null || request.source().isBlank()
            ? java.util.Optional.<String>empty()
            : java.util.Optional.of(request.source());
    trustCredentials
        .trustFor(
            trustPolicy,
            tenant,
            named,
            RequestIdentity.current().source(named, request.userId()),
            trustCredential)
        .putInto(metadata);
    putCsv(metadata, "topics", request.topics());
    putCsv(metadata, "entities", request.entities());
    if (request.sessionId() != null && !request.sessionId().isBlank()) {
      metadata.put("sessionId", request.sessionId());
    }
    if (request.isPinned()) {
      metadata.put(LifecycleMaintenance.PINNED_KEY, "true");
    }
    putLifecycle(metadata, request);
    putTypeFields(metadata, request.memoryType(), request, false);
    var attested = putAttestation(metadata, request);
    var claimed = putClaim(metadata, request);
    var validFrom = validFrom(request);

    // Fact-level storage, when configured: a page stored whole cannot notice that one sentence
    // in it has since been contradicted, because retrieval returns the page and the model cannot
    // tell which half is current. Extracted facts carry the (subject, predicate) keys admission's
    // contradiction detection needs, so a later claim about the same pair supersedes the earlier.
    // The relations this scope already holds, so extraction converges on a vocabulary instead of
    // renaming the same relation on every document. See FactExtractor.extract(String, List): a
    // correction pair that extracts as `location` once and `located-in` the next time produces two
    // claim keys, and the later claim then cannot supersede the earlier one.
    // Only relations of claims the caller may read: another agent's private claims offer none.
    var known =
        memory.knownPredicates(
            principalFor(request.userId(), tenant, request.agentId()), scope, KNOWN_PREDICATES);
    // A type may decline atomisation. The support-ticket case: a ticket body is not a set of
    // claims and supersession over it would be wrong, so "do not extract" has to be expressible.
    // Unset inherits the server's setting, which is what every built-in does and what every
    // measurement in EVIDENCE.md was taken under.
    // An attested value (#59) is stored whole: its attestation is about this text, and a claim a
    // model extracted from it would be an opinion carrying a computation's provenance.
    // A request that states its own claim or its own valid time is stored as given (#128):
    // extraction would replace both with a model's reading of the text.
    var facts =
        !attested
                && !claimed
                && !metadata.containsKey("contextSummary.text")
                && validFrom.isEmpty()
                && extractsClaims(types, request.memoryType())
            ? factExtractor.extract(request.text(), known)
            : java.util.List.<com.integrallis.memory.api.inference.FactExtractor.Fact>of();
    if (!facts.isEmpty()) {
      var sourceId = keepSource(request, scope, tenant, metadata, readEpoch);
      var stored = storeFacts(request, scope, tenant, metadata, facts, sourceId, readEpoch);
      if (!stored.refused().isEmpty()) {
        var quota =
            stored.refused().stream()
                .anyMatch(com.integrallis.memory.api.admission.AdmissionQuota::isQuotaRefusal);
        return ResponseEntity.status(quota ? HttpStatus.TOO_MANY_REQUESTS : HttpStatus.FORBIDDEN)
            .body(
                ApiResponse.error(
                    "Stored "
                        + (facts.size() - stored.refused().size())
                        + " of "
                        + facts.size()
                        + " facts; refused: "
                        + stored.refused().getFirst()));
      }
      var note =
          stored.unseated().isEmpty()
              ? ""
              : "; " + stored.unseated().size() + " did not supersede " + stored.unseated();
      return ResponseEntity.status(HttpStatus.CREATED)
          .body(ApiResponse.success(stored.last(), "Stored " + facts.size() + " facts" + note));
    }

    var arrived = occurredAt(request);
    var record =
        MemoryRecord.create(
            newId(), scope, request.memoryType(), request.text(), metadata, arrived);
    if (validFrom.isPresent()) {
      record =
          record.withValidity(
              com.integrallis.memory.api.temporal.TemporalValidity.startingAt(
                  validFrom.get(), arrived));
    }
    var writer = principalFor(request.userId(), tenant, request.agentId());
    var decision =
        quotaBeforeDuplicates(
            readEpoch == null
                ? memory.remember(writer, record)
                : memory.remember(writer, record, readEpoch));

    // Nothing was written: the scope's write policy does not let this authority admit (#22). A
    // refusal, so 403 with the reason, never the 201 every written path answers with.
    if (decision instanceof AdmissionDecision.Refused refused) {
      return ResponseEntity.status(refusalStatus(refused))
          .body(ApiResponse.error("Not stored: " + refused.reason()));
    }
    var stored =
        switch (decision) {
          case AdmissionDecision.Admitted admitted -> admitted.candidate();
          case AdmissionDecision.SupersessionDenied denied -> denied.candidate();
          case AdmissionDecision.SpeakerPrecedenceHeld held -> held.candidate();
          case AdmissionDecision.RoleOutranked held -> held.candidate();
          case AdmissionDecision.Refused refused ->
              throw new IllegalStateException("handled above");
          // Written, so the caller gets its record back — but nothing was retired, and the
          // response message says so rather than implying the belief moved.
          case AdmissionDecision.ContradictsUntrusted unseated -> unseated.candidate();
          // The bytes already exist; answer with the record that holds them, as the rig does.
          case AdmissionDecision.ExactDuplicate duplicate ->
              memory
                  .get(
                      principalFor(request.userId(), tenant, request.agentId()),
                      scope,
                      duplicate.existingId())
                  .orElse(record);
          // Written under its own id (the store keeps both; AdmissionTest documents why), so the
          // caller gets the id that was written. Handing back the neighbour's id left a REST
          // caller unable to address, pin or erase the record it had just created (#64).
          case AdmissionDecision.NearDuplicate near -> near.candidate();
          case AdmissionDecision.Contradicts contradicts -> contradicts.candidate();
          case AdmissionDecision.PossibleUpdate pu -> pu.candidate();
        };

    // The decision reached the segment's consolidation tier through the engine's governor
    // (ConsolidationService, #561), as every admission does, whichever route made it.

    // The message distinguishes "we believe this now" from "we recorded this but did not believe
    // it over what we had". A caller told only "created" would reasonably assume the former.
    // ... and "created" from "nothing was written": an exact duplicate answers with the record that
    // already holds the bytes and says so, a near duplicate answers with the record that was
    // written and names its neighbour, so the response id is always one the caller can act on
    // (#64). The status stays 201 on every path: clients and the harnesses treat the store as
    // idempotent, and ConsolidationFlowTest re-stores chunks across tests on that contract.
    var message =
        switch (decision) {
          case AdmissionDecision.ContradictsUntrusted unseated ->
              "Memory created, but it did not supersede "
                  + unseated.unseatedId()
                  + ": this claim is "
                  + unseated.candidateTrust()
                  + " and that one is "
                  + unseated.incumbentTrust();
          case AdmissionDecision.ExactDuplicate duplicate ->
              "Nothing written: identical content already stored as " + duplicate.existingId();
          case AdmissionDecision.SupersessionDenied denied ->
              "Memory created, but it did not supersede "
                  + denied.unseatedId()
                  + ": this scope does not let "
                  + denied.deniedAuthority()
                  + " writes replace an existing memory";
          case AdmissionDecision.RoleOutranked held ->
              "Memory created for review; lower-role author did not supersede "
                  + held.incumbentId();
          case AdmissionDecision.SpeakerPrecedenceHeld held ->
              "Memory created, but it did not supersede "
                  + held.unseatedId()
                  + ": an assistant claim does not override a user claim (speaker-precedence)";
          case AdmissionDecision.NearDuplicate near ->
              String.format(
                  "Memory created as a near duplicate of %s (similarity %.2f); both are stored",
                  near.existingId(), near.similarity());
          default -> "Memory created successfully";
        };
    // PII handling raised the record's sensitivity (#462): said here and in its metadata, because
    // a CONFIDENTIAL record is withheld from agent principals and would otherwise just go missing.
    var raised = stored.metadata().get(SecuredMemoryStore.PII_SENSITIVITY_METADATA_KEY);
    if (raised != null) {
      message +=
          "; PII handling raised its sensitivity "
              + raised
              + ", so agent principals (clearance INTERNAL) cannot read it";
    }
    return ResponseEntity.status(HttpStatus.CREATED)
        .header(DECISION_HEADER, decisionName(decision))
        .body(ApiResponse.success(toResponse(stored), message));
  }

  /**
   * The response header naming the admission decision on a single-memory store or update (#128):
   * ADMITTED, EXACT_DUPLICATE, NEAR_DUPLICATE, CONTRADICTS, CONTRADICTS_UNTRUSTED,
   * SUPERSESSION_DENIED. The message says the same for a person; this is for a program.
   */
  public static final String DECISION_HEADER = "Memory-Decision";

  /** The decision's type as an upper-case name: {@code NearDuplicate} is NEAR_DUPLICATE. */
  static String decisionName(AdmissionDecision decision) {
    return decision
        .getClass()
        .getSimpleName()
        .replaceAll("([a-z])([A-Z])", "$1_$2")
        .toUpperCase(java.util.Locale.ROOT);
  }

  /**
   * The claim a request declares (#128), written into the metadata; whether there was one. A
   * subject without a predicate, or the reverse, is a 400: half a claim key matches nothing.
   *
   * <p>Keyed exactly as fact extraction keys its own output (#193): the subject by {@link
   * com.integrallis.memory.api.inference.ClaimSubject#key}, the rule {@code LlmFactExtractor}
   * applies, and the predicate by the server's {@link
   * com.integrallis.memory.api.inference.PredicateResolver}, the bean the extractor and admission
   * share. Stored as written, "Jordan"/"Employer" and an extracted "jordan"/"employer" were two
   * keys, and neither could supersede the other. An optional {@code object} is kept beside the key
   * as an extracted fact keeps it. {@code singleValued} is refused: cardinality is the relation's,
   * declared in the vocabulary, and admission reads nothing else.
   */
  private boolean putClaim(Map<String, String> metadata, MemoryRequest request) {
    if (request.singleValued() != null) {
      throw new IllegalArgumentException(
          "singleValued is not accepted: cardinality is the relation's, declared once in the"
              + " predicate vocabulary (memory.server.facts.vocabulary), and an undeclared relation"
              + " is single-valued");
    }
    var subject =
        request.subject() == null || request.subject().isBlank() ? null : request.subject();
    var predicate =
        request.predicate() == null || request.predicate().isBlank() ? null : request.predicate();
    if ((subject == null) != (predicate == null)) {
      throw new IllegalArgumentException("subject and predicate are given together or not at all");
    }
    var object = request.object() == null || request.object().isBlank() ? null : request.object();
    if (subject == null) {
      if (object != null) {
        throw new IllegalArgumentException("object is accepted only with a subject and predicate");
      }
      return false;
    }
    // Redacted before keying (#463, review of #591): keying lower-cases, which hides a secret's
    // shape from the store's own redaction.
    var subjectKey =
        com.integrallis.memory.api.inference.ClaimSubject.key(
            memory.secured().redactAndCount(subject));
    var predicateKey = predicates.resolve(memory.secured().redactAndCount(predicate));
    if (subjectKey.isBlank() || predicateKey.isBlank()) {
      throw new IllegalArgumentException(
          "subject and predicate must not be blank once normalised: '"
              + subject
              + "', '"
              + predicate
              + "'");
    }
    metadata.put("subject", subjectKey);
    metadata.put("predicate", predicateKey);
    if (object != null) {
      metadata.put("object", object.trim());
    }
    return true;
  }

  /** The valid time a request declares (#128); a 400 when malformed or given with occurredAt. */
  private static Optional<Instant> validFrom(MemoryRequest request) {
    var declared = request.validFrom();
    if (declared == null || declared.isBlank()) {
      return Optional.empty();
    }
    if (request.occurredAt() != null && !request.occurredAt().isBlank()) {
      throw new IllegalArgumentException("validFrom and occurredAt are exclusive; give one");
    }
    try {
      return Optional.of(Instant.parse(declared.trim()));
    } catch (java.time.format.DateTimeParseException malformed) {
      throw new IllegalArgumentException(
          "validFrom must be an ISO-8601 instant, got '" + declared + "'", malformed);
    }
  }

  /**
   * Flushes a segment's consolidation tail: the end of a document is a section boundary whatever
   * its size, and the global summary must cover it. Harnesses call this between their store and
   * query phases; it answers with the ids of any summaries derived by the flush.
   */
  @PostMapping("/consolidate")
  public ResponseEntity<ApiResponse<List<String>>> consolidate(
      @com.integrallis.memory.server.api.RequestKeys({"userId", "namespace", "agentId"})
          @RequestBody
          Map<String, String> request) {
    var userId = request.get("userId");
    if (userId == null || userId.isBlank()) {
      throw new IllegalArgumentException("userId is required");
    }
    var tenant = namespaceOf(request.get("namespace"));
    var scope = MemoryScope.of(tenant, userId);
    // As the caller (part of #473): an isolated agent or a read-only attachment is refused, as on
    // /maintenance, before consolidation's own principal writes anything.
    var derived =
        consolidation.flush(
            principalFor(userId, tenant, request.get("agentId")), scope, Instant.now());
    return ResponseEntity.ok(
        ApiResponse.success(derived, consolidation.enabled() ? "Flushed" : "Consolidation is off"));
  }

  /**
   * Retires the segment-scope summaries consolidation wrote over several agents' records while
   * agent privacy was off, and re-derives them per owner (#488): each agent's tier summarises its
   * own records, the segment's tier the records no agent owns. Retired summaries stay in history.
   * As the caller, refused as {@code /consolidate} is (403); 409 when consolidation or agent
   * privacy is off, or when the write policy does not let consolidation retire memories. A second
   * run retires and writes nothing.
   */
  @PostMapping("/consolidate/rebuild-legacy")
  public ResponseEntity<ApiResponse<Map<String, Object>>> rebuildLegacySummaries(
      @com.integrallis.memory.server.api.RequestKeys({"userId", "namespace", "agentId"})
          @RequestBody
          Map<String, String> request) {
    var userId = request.get("userId");
    if (userId == null || userId.isBlank()) {
      throw new IllegalArgumentException("userId is required");
    }
    var tenant = namespaceOf(request.get("namespace"));
    var scope = MemoryScope.of(tenant, userId);
    var who = principalFor(userId, tenant, request.get("agentId"));
    Memory.LegacySummaryRebuild outcome;
    try {
      outcome = consolidation.rebuildLegacySummaries(who, scope, Instant.now());
    } catch (IllegalStateException off) {
      return ResponseEntity.status(HttpStatus.CONFLICT)
          .body(ApiResponse.error("Not rebuilt: " + off.getMessage()));
    }
    if (outcome.refused().isPresent()) {
      return ResponseEntity.status(HttpStatus.CONFLICT)
          .body(ApiResponse.error("Not rebuilt: " + outcome.refused().get()));
    }
    var body = new java.util.LinkedHashMap<String, Object>();
    body.put("retired", outcome.retired());
    body.put("kept", outcome.kept());
    body.put("derived", outcome.derived());
    return ResponseEntity.ok(
        ApiResponse.success(
            body,
            outcome.retired().size()
                + " retired, "
                + outcome.kept().size()
                + " kept, "
                + outcome.derived().size()
                + " derived"));
  }

  /**
   * Compacts this segment's claims into trunks and stores them, retrievable as {@code trunk}.
   *
   * <p>A separate pass for the same reason consolidation flushes rather than deriving per write:
   * compaction only means anything once the claims that belong together have arrived.
   */
  @PostMapping("/trunks")
  public ResponseEntity<ApiResponse<List<String>>> rebuildTrunks(
      @com.integrallis.memory.server.api.RequestKeys({"userId", "namespace"}) @RequestBody
          Map<String, String> request) {
    var userId = request.get("userId");
    if (userId == null || userId.isBlank()) {
      throw new IllegalArgumentException("userId is required");
    }
    var tenant = namespaceOf(request.get("namespace"));
    var scope = MemoryScope.of(tenant, userId);
    var written = trunks.rebuild(scope, principalOf(userId, tenant), Instant.now());
    return ResponseEntity.ok(
        ApiResponse.success(written, "Compacted " + written.size() + " trunks"));
  }

  /**
   * Admits each extracted fact as its own memory, and answers with the last one — the response
   * shape the harness contract expects, with the count in the message.
   *
   * <p>A contradicting fact retires the claim it contradicts, by admission, which is exactly what a
   * conflict-resolution workload needs. Note the tension recorded in the decision register:
   * later-supersedes-earlier is correct when updates are trustworthy and is an attacker's winning
   * move when they are not. Trust-conditional resolution is the open design question, not a settled
   * default.
   */
  private record FactsStored(MemoryResponse last, List<String> unseated, List<String> refused) {}

  /**
   * An exact duplicate answered, and counted, as new text would be, for a request that only a
   * service's {@code ingest} capability admitted (#698). Admission lets an exact duplicate past the
   * writer's quota uncounted (#456 review), so a caller that cannot read the partition could tell a
   * guess of stored text from a wrong one twice over: by the answer when the quota is full (201
   * against 429), and by the next write when it is not (the duplicate left room the new text took;
   * review of #718). For such a request a duplicate is refused when the quota refuses the writer,
   * and otherwise counted against it, as the new text would have been. Checked after admission
   * under the same write lock as new text, so the check and increment are atomic with every other
   * writer. Every admission {@code POST /api/v1/memories} makes passes through here (the record,
   * its source and its facts). The other ingestion route, a session turn, answers with the same
   * status whatever its auto-promotion admitted. A member's duplicate is unchanged: neither refused
   * nor counted.
   */
  private AdmissionDecision quotaBeforeDuplicates(AdmissionDecision decision) {
    if (!(decision instanceof AdmissionDecision.ExactDuplicate duplicate)
        || !com.integrallis.memory.server.access.RequestIdentity.admittedOnlyByIngest()) {
      return decision;
    }
    return memory.engine().countDuplicateAgainstQuota(duplicate);
  }

  /**
   * A refused write's status: 429 when the writer's admission quota refused it (#56), since the
   * same write may be admitted under another writer or after a restart; 403 when the scope's write
   * policy did (#22).
   */
  static HttpStatus refusalStatus(AdmissionDecision.Refused refused) {
    return com.integrallis.memory.api.admission.AdmissionQuota.isQuotaRefusal(refused.reason())
        ? HttpStatus.TOO_MANY_REQUESTS
        : HttpStatus.FORBIDDEN;
  }

  /**
   * The source layer (#266): with {@code memory.server.admission.source-layer} on, the text the
   * facts were extracted from is stored first, verbatim, as a {@code source} record the facts then
   * cite. The same text sent again is the same source (exact-duplicate admission keeps the first
   * id); a text that merely resembles another is its own source, never folded into it. Off, nothing
   * is written and no fact carries a citation.
   */
  private java.util.Optional<String> keepSource(
      MemoryRequest request,
      MemoryScope scope,
      String tenant,
      Map<String, String> baseMetadata,
      Long readEpoch) {
    if (!memory.admissionSettings().sourceLayer()) {
      return java.util.Optional.empty();
    }
    var who = principalFor(request.userId(), tenant, request.agentId());
    var source =
        MemoryRecord.create(
            newId(),
            scope,
            com.integrallis.memory.api.model.SourceLayer.TYPE_ID,
            request.text(),
            new HashMap<>(baseMetadata),
            occurredAt(request));
    var settings = memory.admissionSettings().withoutSemanticDedup();
    // A client derivation (#340) is checked again under the store's lock at write time.
    var decision =
        quotaBeforeDuplicates(
            readEpoch == null
                ? memory.remember(who, source, settings)
                : memory.remember(who, source, settings, readEpoch));
    if (decision instanceof AdmissionDecision.ExactDuplicate duplicate) {
      return java.util.Optional.of(duplicate.existingId());
    }
    if (decision instanceof AdmissionDecision.Refused) {
      return java.util.Optional.empty();
    }
    return java.util.Optional.of(source.id());
  }

  private FactsStored storeFacts(
      MemoryRequest request,
      MemoryScope scope,
      String tenant,
      Map<String, String> baseMetadata,
      List<com.integrallis.memory.api.inference.FactExtractor.Fact> facts,
      java.util.Optional<String> sourceId,
      Long readEpoch) {
    var who = principalFor(request.userId(), tenant, request.agentId());
    var unseated = new ArrayList<String>();
    var refused = new ArrayList<String>();
    MemoryRecord last = null;
    for (var fact : facts) {
      var metadata = new HashMap<>(baseMetadata);
      // #266: the fact cites its source; the span only when the fact's text is really in it.
      sourceId.ifPresent(
          id ->
              metadata.putAll(
                  com.integrallis.memory.api.model.SourceLayer.cite(
                      Map.of(), id, request.text(), fact.text())));
      // The claim key, as a promoted session fact carries it (#72); see Fact#claimMetadata.
      metadata.putAll(fact.claimMetadata());
      var record =
          MemoryRecord.create(
              newId(), scope, request.memoryType(), fact.text(), metadata, occurredAt(request));
      // A client derivation (#340): each fact is checked again under the store's lock, so an
      // erasure that lands while the facts are written refuses the rest.
      var decision =
          quotaBeforeDuplicates(
              readEpoch == null
                  ? memory.rememberExtracted(who, record)
                  : memory.rememberExtracted(who, record, readEpoch));
      last =
          decision instanceof AdmissionDecision.ExactDuplicate duplicate
              ? memory.get(who, scope, duplicate.existingId()).orElse(decision.candidate())
              : decision.candidate();
      // A fact that contradicted something it was not trusted to overturn is written and does not
      // take effect. Reporting the batch as an ordinary store would let an ingestion believe it
      // had corrected the record -- and this is the path real ingestion uses, so it matters more
      // here than on the single-document one.
      if (decision instanceof AdmissionDecision.ContradictsUntrusted blocked) {
        unseated.add(blocked.unseatedId());
      }
      if (decision instanceof AdmissionDecision.RoleOutranked held) {
        unseated.add(held.incumbentId());
      }
      if (decision instanceof AdmissionDecision.SpeakerPrecedenceHeld held) {
        unseated.add(held.unseatedId());
      }
      // A fact refused (by the writer's quota, #56) was not written: never reported as stored.
      if (decision instanceof AdmissionDecision.Refused no) {
        refused.add(no.reason());
      }
    }
    return new FactsStored(
        toResponse(Objects.requireNonNull(last, "facts was non-empty")),
        List.copyOf(unseated),
        List.copyOf(refused));
  }

  // ------------------------------------------------------------------
  // Get — the reference's getMemory, MemoryApiController.java:122-144
  // ------------------------------------------------------------------

  @GetMapping("/{type}/{id}")
  public ResponseEntity<ApiResponse<MemoryResponse>> getMemory(
      @PathVariable String type,
      @PathVariable String id,
      @org.springframework.web.bind.annotation.RequestParam(value = "userId", required = false)
          String userId,
      @org.springframework.web.bind.annotation.RequestParam(value = "namespace", required = false)
          String namespace,
      @org.springframework.web.bind.annotation.RequestParam(value = "agentId", required = false)
          String agentId) {
    requireKnownType(type);
    // Read as the principal the request names, in that principal's own segment (#175): another
    // user's or another tenant's id is a 404, and another agent's memory a 403 without a grant
    // (#83), exactly as search answers them.
    var user = requireUser(userId);
    var tenant = namespaceOf(namespace);
    var who = principalFor(user, tenant, agentId);
    var scope = MemoryScope.of(tenant, user);
    var epoch = epochOf(scope);
    var found = memory.get(who, scope, id).filter(record -> record.typeId().equals(type));
    // The content hash is the ETag (#24): a writer names it in If-Match to replace or retire
    // exactly the version it read.
    return found
        .map(
            record ->
                ResponseEntity.ok()
                    .eTag(etagOf(record.contentHash()))
                    .header(ERASURE_EPOCH_RESPONSE, Long.toString(epoch))
                    .body(ApiResponse.success(toResponse(record))))
        .orElseGet(
            () ->
                ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(ApiResponse.error("Memory not found")));
  }

  // ------------------------------------------------------------------
  // Update — the reference's updateMemory, MemoryApiController.java:154-187.
  // Here an update supersedes: the old record retires under a SUPERSEDED claim
  // and the new content is admitted as a new record.
  // ------------------------------------------------------------------

  @PutMapping("/{type}/{id}")
  public ResponseEntity<ApiResponse<MemoryResponse>> updateMemory(
      @PathVariable String type,
      @PathVariable String id,
      @org.springframework.web.bind.annotation.RequestHeader(value = "If-Match", required = false)
          String ifMatch,
      @org.springframework.web.bind.annotation.RequestHeader(
              value = ERASURE_EPOCH_REQUEST,
              required = false)
          Long readEpoch,
      @org.springframework.web.bind.annotation.RequestHeader(
              value = com.integrallis.memory.server.access.TrustCredentials.HEADER,
              required = false)
          String trustCredential,
      @Valid @RequestBody MemoryRequest request) {
    requireKnownType(type);
    refuseCreateOnlyFields(request);
    // The requester's own segment, as the requester (#175): acting as the record's owner, who was
    // never the one asking, let any caller supersede any tenant's memory.
    var tenant = namespaceOf(request.namespace());
    var who = principalFor(request.userId(), tenant, request.agentId());
    var existing = findOwnForWrite(request.userId(), tenant, request.agentId(), id, type);
    if (existing.isEmpty()) {
      return ResponseEntity.status(HttpStatus.NOT_FOUND)
          .body(ApiResponse.error("Memory not found"));
    }

    var old = existing.get();
    // A client derivation (#340): an update computed before an erasure of the segment is refused
    // before anything is written.
    if (readEpoch != null) {
      memory.engine().requireEpoch(old.scope(), readEpoch);
    }
    // #266: a source record is the text facts were checked against; it is never rewritten in
    // place. Store the new text and let extraction cite it.
    if (com.integrallis.memory.api.model.SourceLayer.TYPE_ID.equals(old.typeId())) {
      return ResponseEntity.status(HttpStatus.CONFLICT)
          .body(ApiResponse.error("Not updated: a source record is immutable; store a new text"));
    }

    // The engine's own provenance (version links, dreaming's stamps) is not the caller's to carry
    // into a new version; the engine stamps it again. New text carries neither the old version's
    // trust nor its verifications (#515 review): it is believed as far as the request's own
    // credential earns, as a create is, and nobody has verified it yet. The same text keeps both.
    // An inherited field under an earlier release's key moves to its current one first (#614 item
    // 2): a task stored with its progress under status keeps it as progress, apart from a
    // lifecycle status this request may set.
    var metadata =
        com.integrallis.memory.api.provenance.EngineProvenance.forNewVersion(
            com.integrallis.memory.core.types.AgentTypes.withCurrentKeys(
                old.typeId(), old.metadata()),
            old.content(),
            request.text());
    if (!request.text().equals(old.content())) {
      // A record held below REPORTED stays held: the new text keeps the lower trust (#529).
      trustCredentials
          .trustFor(
              trustPolicy,
              tenant,
              java.util.Optional.empty(),
              RequestIdentity.current().source(java.util.Optional.empty(), request.userId()),
              trustCredential)
          .over(com.integrallis.memory.api.provenance.Trust.of(old.metadata()))
          .putInto(metadata);
    }
    // An update is a new write by whoever made it: the requester's authority replaces the old one.
    metadata.put(WriteAuthority.KEY, authorityOf(request).name());
    putCsv(metadata, "topics", request.topics());
    putCsv(metadata, "entities", request.entities());
    if (request.isPinned()) {
      metadata.put(LifecycleMaintenance.PINNED_KEY, "true");
    } else {
      metadata.remove(LifecycleMaintenance.PINNED_KEY);
    }
    putLifecycle(metadata, request);
    putTypeFields(metadata, old.typeId(), request, true);
    // A new value does not inherit the attestation of the one it replaces (#59); the same text
    // re-stored keeps it, and a request that declares one replaces it.
    if (!putAttestation(metadata, request) && !request.text().equals(old.content())) {
      Attestation.strip(metadata);
    }

    var replacement =
        MemoryRecord.create(newId(), old.scope(), type, request.text(), metadata, Instant.now());
    // One atomic step (#24): the old version closes and the replacement is admitted together, and
    // only if the old one is still at the If-Match hash when given. Before this the update was an
    // invalidate followed by a separate write, so two concurrent updates could both succeed.
    // A client derivation (#340) is checked again under the store's lock at write time.
    var decision =
        readEpoch == null
            ? memory.supersede(who, old.scope(), old.id(), hashOf(ifMatch), replacement)
            : memory.supersede(who, old.scope(), old.id(), hashOf(ifMatch), replacement, readEpoch);
    // The record the update left current, so the response always names one that exists (#64,
    // #128): an unchanged text or one already stored answers with the existing record, never with
    // a replacement id that was not written.
    var stored =
        switch (decision) {
          case AdmissionDecision.ExactDuplicate duplicate ->
              memory.get(who, old.scope(), duplicate.existingId()).orElse(old);
          case AdmissionDecision.Admitted admitted -> admitted.candidate();
          case AdmissionDecision.NearDuplicate near -> near.candidate();
          case AdmissionDecision.Contradicts contradicts -> contradicts.candidate();
          case AdmissionDecision.ContradictsUntrusted unseated -> unseated.candidate();
          case AdmissionDecision.SupersessionDenied denied -> denied.candidate();
          case AdmissionDecision.SpeakerPrecedenceHeld held -> held.candidate();
          case AdmissionDecision.RoleOutranked held -> held.candidate();
          case AdmissionDecision.Refused refused -> replacement;
          case AdmissionDecision.PossibleUpdate pu -> pu.candidate();
        };

    // Refused by the scope's write policy (#22): nothing was closed and nothing written, so the
    // update is a 403 as a refused store is, never a 200 naming a record that does not exist.
    if (decision instanceof AdmissionDecision.Refused refused) {
      return ResponseEntity.status(refusalStatus(refused))
          .body(ApiResponse.error("Not updated: " + refused.reason()));
    }
    // An update changes what is current (#276): the tier drops the version it replaced. The
    // replacement is offered like any other admission, through the engine's governor (#561), and
    // on a request thread only after this retirement, before the response is written
    // (ConsolidationRequestBoundary). Unchanged text closes nothing, and the tier ignores a memory
    // that is still current.
    consolidation.onRetired(old.scope(), old.typeId(), old.id(), Instant.now());
    return ResponseEntity.ok()
        .eTag(etagOf(stored.contentHash()))
        .header(DECISION_HEADER, decisionName(decision))
        .body(ApiResponse.success(toResponse(stored), "Memory updated (superseded " + id + ")"));
  }

  // ------------------------------------------------------------------
  // Delete — the reference's deleteMemory, MemoryApiController.java:196-213.
  // Here deletion is retirement: a RETRACTED claim; history stays answerable.
  // ------------------------------------------------------------------

  @DeleteMapping("/{type}/{id}")
  public ResponseEntity<ApiResponse<Void>> deleteMemory(
      @PathVariable String type,
      @PathVariable String id,
      @org.springframework.web.bind.annotation.RequestHeader(value = "If-Match", required = false)
          String ifMatch,
      @org.springframework.web.bind.annotation.RequestParam(value = "userId", required = false)
          String userId,
      @org.springframework.web.bind.annotation.RequestParam(value = "namespace", required = false)
          String namespace,
      @org.springframework.web.bind.annotation.RequestParam(value = "agentId", required = false)
          String agentId) {
    requireKnownType(type);
    // As the requester, in the requester's segment (#175), never as the record's owner.
    var user = requireUser(userId);
    var tenant = namespaceOf(namespace);
    var existing = findOwnForWrite(user, tenant, agentId, id, type);
    if (existing.isEmpty()) {
      return ResponseEntity.status(HttpStatus.NOT_FOUND)
          .body(ApiResponse.error("Memory not found"));
    }
    var record = existing.get();
    var who = principalFor(user, tenant, agentId);
    memory.invalidate(
        who, record.scope(), record.id(), InvalidationReason.RETRACTED, null, hashOf(ifMatch));
    return ResponseEntity.ok(ApiResponse.success(null, "Memory invalidated (history retained)"));
  }

  // ------------------------------------------------------------------
  // Search — the reference's searchMemories, MemoryApiController.java:221-302
  // ------------------------------------------------------------------

  @PostMapping("/search")
  public ResponseEntity<ApiResponse<List<MemoryResponse>>> searchMemories(
      @Valid @RequestBody SearchRequest request) {
    var searched = search(request, false);
    var response = ResponseEntity.ok();
    response.header(ERASURE_EPOCH_RESPONSE, searched.primaryEpoch());
    if (request.scopes() != null) {
      response.header(ERASURE_EPOCHS_RESPONSE, EPOCH_JSON.writeValueAsString(searched.epochs()));
    }
    return response.body(ApiResponse.success(responses(searched)));
  }

  /**
   * A search's results and its recall manifest (#519).
   *
   * @param results what the search returned, as {@code /search} returns it
   * @param manifest what the recall served and why each other candidate was left out
   */
  public record Explained(List<MemoryResponse> results, ManifestView manifest) {}

  /**
   * A recall manifest as JSON (#519): {@code unreadable} is absent, not 0, when the manifest has no
   * count for the caller (an agent, owner decision 2026-12-06).
   */
  public record ManifestView(
      String requestHash,
      String policyVersion,
      int budget,
      java.time.Instant evaluatedAt,
      java.time.Instant validAt,
      java.time.Instant knownAt,
      long erasureEpoch,
      List<com.integrallis.memory.api.query.RecallManifest.Admitted> admitted,
      List<com.integrallis.memory.api.query.RecallManifest.Excluded> excluded,
      @com.fasterxml.jackson.annotation.JsonInclude(
              com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
          Integer unreadable) {

    /** The view of {@code manifest}. */
    public static ManifestView of(com.integrallis.memory.api.query.RecallManifest manifest) {
      return new ManifestView(
          manifest.requestHash(),
          manifest.policyVersion(),
          manifest.budget(),
          manifest.evaluatedAt(),
          manifest.validAt(),
          manifest.knownAt(),
          manifest.erasureEpoch(),
          manifest.admitted(),
          manifest.excluded(),
          manifest.unreadable().isPresent() ? manifest.unreadable().getAsInt() : null);
    }
  }

  /**
   * The search {@code /search} runs, answered with its results and the recall's manifest (#519):
   * each record served with its version and estimated tokens, each readable candidate left out with
   * the rule that left it out (lifecycle, conflict, budget, filter), how many candidates the caller
   * may not read (never which), and the request hash, policy version, instants and erasure epoch it
   * ran under. The page and the topic and entity filters this route applies after recall are part
   * of the manifest and of its request hash. Nothing is stored.
   */
  @PostMapping("/search/explain")
  public ResponseEntity<ApiResponse<Explained>> explainSearch(
      @Valid @RequestBody SearchRequest request) {
    var searched = search(request, true);
    var page = responses(searched);
    return ResponseEntity.ok()
        .header(ERASURE_EPOCH_RESPONSE, searched.primaryEpoch())
        .body(ApiResponse.success(new Explained(page, ManifestView.of(searched.manifest()))));
  }

  /**
   * Packed recall context (#73): the page {@code /search} would answer with, packed by the library
   * under {@code memory.server.context.packing} and {@code memory.server.context.budget-tokens}.
   * Greedy fill injects whole memories; the index injects one line per memory, each opened by id
   * through {@code GET /{type}/{id}}. What did not fit is named in {@code dropped}.
   */
  @PostMapping("/context")
  public ResponseEntity<ApiResponse<com.integrallis.memory.server.api.dto.ContextResponse>>
      packedContext(@Valid @RequestBody SearchRequest request) {
    if (request.scopes() != null) {
      throw new IllegalArgumentException("scopes is supported by /search, not /context");
    }
    // #71's explain describes a search's results; a packed context has no place to report it, so
    // it is refused rather than accepted and dropped (review of #603).
    if (request.effectiveExplain()) {
      throw new IllegalArgumentException(
          "explain describes search results: ask /search or /search/explain for it, not /context");
    }
    var searched = search(request, false);
    var packed =
        memory.contextSlices().isPresent()
            ? memory.packContext(searched.who(), searched.page(), request.query())
            : memory.packContext(searched.who(), searched.page());
    return ResponseEntity.ok()
        .header(ERASURE_EPOCH_RESPONSE, searched.primaryEpoch())
        .body(
            ApiResponse.success(com.integrallis.memory.server.api.dto.ContextResponse.of(packed)));
  }

  /**
   * Current-state tiered recall; fields unsupported by this route are refused by body validation.
   */
  public record TieredRequest(
      @jakarta.validation.constraints.NotBlank String userId,
      String namespace,
      String agentId,
      @jakarta.validation.constraints.NotBlank String query,
      @jakarta.validation.constraints.Min(1) @jakarta.validation.constraints.Max(1000)
          Integer limit,
      @jakarta.validation.constraints.Size(max = 1000)
          Set<@jakarta.validation.constraints.NotBlank String> requiredIds,
      Boolean touch) {}

  public record ExpandRequest(
      @jakarta.validation.constraints.NotBlank String userId,
      String namespace,
      String agentId,
      @jakarta.validation.constraints.NotBlank String windowId,
      @jakarta.validation.constraints.NotBlank String memoryId) {}

  @PostMapping("/context/tiered")
  public ResponseEntity<ApiResponse<Memory.IssuedContext>> tieredContext(
      @Valid @RequestBody TieredRequest request) {
    if (!memory.contextTiers().enabled())
      return ResponseEntity.status(HttpStatus.NOT_FOUND)
          .body(ApiResponse.error("Tiered context is disabled."));
    var tenant = namespaceOf(request.namespace());
    var who = principalFor(request.userId(), tenant, request.agentId());
    var scope = MemoryScope.of(tenant, request.userId());
    if (who.type() == com.integrallis.memory.api.security.PrincipalType.AGENT)
      scope = scope.withAgent(who.id());
    var epoch = epochOf(scope);
    var ranked =
        memory.recall(
            who,
            scope,
            request.query(),
            request.limit() == null ? 10 : request.limit(),
            MemoryFilter.any(),
            request.touch() == null || request.touch());
    var result =
        memory.tieredContext(
            who, scope, ranked, request.requiredIds() == null ? Set.of() : request.requiredIds());
    return ResponseEntity.ok()
        .header(ERASURE_EPOCH_RESPONSE, Long.toString(epoch))
        .body(ApiResponse.success(result));
  }

  @PostMapping("/context/expand")
  public ResponseEntity<ApiResponse<MemoryResponse>> expandContext(
      @Valid @RequestBody ExpandRequest request) {
    try {
      var tenant = namespaceOf(request.namespace());
      var who = principalFor(request.userId(), tenant, request.agentId());
      var scope = MemoryScope.of(tenant, request.userId());
      if (who.type() == com.integrallis.memory.api.security.PrincipalType.AGENT)
        scope = scope.withAgent(who.id());
      var epoch = epochOf(scope);
      var found = memory.expandContext(who, scope, request.windowId(), request.memoryId());
      if (found.isPresent())
        return ResponseEntity.ok()
            .header(ERASURE_EPOCH_RESPONSE, Long.toString(epoch))
            .body(ApiResponse.success(toResponse(found.get())));
    } catch (com.integrallis.memory.server.access.IdentityRefused
        | SecuredMemoryStore.AccessDeniedException denied) {
      // The expansion route does not disclose whether a refused identifier exists.
    }
    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.error("No such memory."));
  }

  /**
   * A replay request (#523): the search a manifest was recorded for, and the manifest.
   *
   * @param request the search, exactly as it was sent
   * @param manifest the manifest {@code /search/explain} answered it with
   */
  public record ReplayRequest(
      @Valid @jakarta.validation.constraints.NotNull SearchRequest request,
      @jakarta.validation.constraints.NotNull
          com.integrallis.memory.api.query.RecallManifest manifest) {}

  /**
   * A replayed search (#523).
   *
   * @param results what the replay returned
   * @param manifest the replay's manifest
   * @param identical whether it served the same records, in the same order, at the same versions
   * @param differences each record that differs, with its kind and cause
   */
  public record Replayed(
      List<MemoryResponse> results,
      ManifestView manifest,
      boolean identical,
      List<com.integrallis.memory.api.query.RecallReplay.Difference> differences) {}

  /**
   * Replays a recorded search (#523): the same request, read at the manifest's valid-time and
   * known-at instants and scored at its evaluation instant, without touching, under the caller's
   * authorisation now, compared with the manifest. A request that hashes differently from the
   * manifest's is refused (400). Erased records never come back; what a replay cannot rebuild
   * (access-time write-back, metadata written in place, another index build) is named per record.
   */
  @PostMapping("/search/replay")
  public ResponseEntity<ApiResponse<Replayed>> replaySearch(
      @Valid @RequestBody ReplayRequest replay) {
    var searched = search(replay.request(), true, replay.manifest());
    // As /search answers the request (#71's explain with it when asked), so a replay of an
    // explained search explains what it serves.
    var page = responses(searched);
    var compared =
        memory.compareReplay(
            searched.who(), searched.scope(), replay.manifest(), searched.manifest());
    return ResponseEntity.ok()
        .header(ERASURE_EPOCH_RESPONSE, searched.primaryEpoch())
        .body(
            ApiResponse.success(
                new Replayed(
                    page,
                    ManifestView.of(compared.replayed()),
                    compared.identical(),
                    compared.differences())));
  }

  /**
   * A search's page, who it was read as, its scope, its manifest when one was asked for, and the
   * recall's trace when the request asked for {@code explain} (#71), else null.
   */
  private record Searched(
      Principal who,
      MemoryScope scope,
      List<MemoryRecord> page,
      com.integrallis.memory.api.query.RecallManifest manifest,
      com.integrallis.memory.core.RecallTrace trace,
      Instant believedAt,
      Map<String, Long> epochs) {
    String primaryEpoch() {
      return epochs.get(scope.scopeId()).toString();
    }
  }

  private record PageRecordId(String segment, String id) {}

  /**
   * The page as responses: each with its {@code explain} (#71) when the request asked for it, so a
   * per-signal rank and score is given only for a result the caller is served.
   */
  private List<MemoryResponse> responses(Searched searched) {
    // Marked stale as of the instant the search believed at (#612), not as of now: a search as of
    // before a memory's staleAfter serves it, and must not mark it stale.
    var at = searched.believedAt();
    return searched.page().stream()
        .map(
            record ->
                searched.trace() == null
                    ? toResponse(record, at)
                    : toResponse(record, at).withExplain(searched.trace().explanation(record.id())))
        .toList();
  }

  /** The one search pipeline both routes run; with {@code explain} the recall keeps a manifest. */
  private Searched search(SearchRequest request, boolean explain) {
    return search(request, explain, null);
  }

  /** As {@link #search(SearchRequest, boolean)}, replaying {@code recorded} when given (#523). */
  private Searched search(
      SearchRequest request,
      boolean explain,
      com.integrallis.memory.api.query.RecallManifest recorded) {
    warnAboutIgnoredFields(request);
    refuseUnappliedFilters(request);

    var tenant = namespaceOf(request.namespace());
    var scope = MemoryScope.of(tenant, request.userId());
    var who = principalFor(request.userId(), tenant, request.agentId());
    if (request.scopes() != null && (explain || request.effectiveExplain())) {
      throw new IllegalArgumentException(
          "scopes does not support explain or replay; search one partition for those results");
    }
    // Resolve every named partition before recall can touch the primary, even if it would fill k.
    var callers = request.scopes() == null ? null : recallCallers(request, tenant);
    // Capture before retrieving: an erasure during recall must make a derived write stale,
    // never relabel already-read content with the new epoch (#749).
    var epochs = new java.util.LinkedHashMap<String, Long>();
    if (callers == null) {
      epochs.put(scope.scopeId(), epochOf(scope));
    } else {
      for (var selectedScope : callers.keySet()) {
        epochs.put(selectedScope.scopeId(), epochOf(selectedScope));
      }
    }

    // A type may widen or narrow its own retrieval. Measured worth: k=40 over atomic claims is
    // +0.110 on multi-hop against the shipped k=10 (E75), and the right k differs by what a record
    // IS -- forty atomic claims are ~600 tokens where forty 1000-token chunks are 40,000. Unset
    // inherits the request, so this changes nothing until a type asks for it.
    var searchPolicy = policyFor(request.memoryType());
    var limit = searchPolicy.retrieveNum().orElse(request.effectiveLimit());
    if (callers != null && (long) request.effectiveOffset() + limit > 1000) {
      throw new IllegalArgumentException("scopes search requires offset plus limit at most 1000");
    }
    var fetch = request.effectiveOffset() + limit;
    // The type narrows retrieval rather than trimming its output. Filtering afterwards would ask
    // for a page of one type and answer with whatever of that type happened to out-rank everything
    // else — which measured as zero for three of ten novels, and read as "nothing was stored".
    var filter = MemoryFilter.any();
    if (request.memoryType() != null && !request.memoryType().isBlank()) {
      requireKnownType(request.memoryType());
      filter = filter.withTypeIds(request.memoryType());
    }
    if (request.asOf() != null) {
      throw new IllegalArgumentException(
          "asOf was renamed (#193): send validAt for valid time (what was true then) and knownAt"
              + " for transaction time (what the store held then)");
    }
    var validAt = instantParam("validAt", request.validAt());
    if (validAt.isPresent()) {
      filter = filter.validAt(validAt.get());
    }
    var knownAt = instantParam("knownAt", request.knownAt());
    if (knownAt.isPresent()) {
      filter = filter.knownAt(knownAt.get());
    }
    // The route's own stages are part of the request a manifest hashes (#519).
    var context =
        "topics="
            + (request.topics() == null ? "[]" : new java.util.TreeSet<>(request.topics()))
            + ";entities="
            + (request.entities() == null ? "[]" : new java.util.TreeSet<>(request.entities()))
            + ";offset="
            + request.effectiveOffset()
            + ";limit="
            + limit;
    com.integrallis.memory.api.query.RecallManifest manifest = null;
    // #71: with the request's explain on, the recall records what each signal contributed; off,
    // the call is the one every search made before the field existed.
    var trace = request.effectiveExplain() ? new com.integrallis.memory.core.RecallTrace() : null;
    ArrayList<MemoryRecord> results;
    if (callers != null) {
      results =
          new ArrayList<>(
              memory.recall(callers, request.query(), fetch, filter, request.effectiveTouch()));
    } else if (explain) {
      var recalled =
          recorded != null
              ? (trace == null
                  ? memory.replayRecall(
                      who, scope, request.query(), fetch, filter, context, recorded)
                  : memory.replayRecall(
                      who, scope, request.query(), fetch, filter, context, recorded, trace))
              : trace == null
                  ? memory.recallWithManifest(
                      who, scope, request.query(), fetch, filter, request.effectiveTouch(), context)
                  : memory.recallWithManifest(
                      who,
                      scope,
                      request.query(),
                      fetch,
                      filter,
                      request.effectiveTouch(),
                      context,
                      trace);
      results = new ArrayList<>(recalled.records());
      manifest = recalled.manifest();
    } else if (trace != null) {
      results =
          new ArrayList<>(
              memory.recall(
                  who, scope, request.query(), fetch, filter, request.effectiveTouch(), trace));
    } else {
      results =
          new ArrayList<>(
              memory.recall(who, scope, request.query(), fetch, filter, request.effectiveTouch()));
    }
    // #520: the current records recall appended for historical ones (currentVersionOf) are not
    // ranked results. They take no place in the page and pass no topic or entity filter of their
    // own; each follows the page when a historical record it stands for is on it.
    // Only while the switch is on: off, every result is a ranked one and paged as before.
    var appended =
        memory.engine().appendCurrentVersion()
            ? results.stream()
                .filter(
                    com.integrallis.memory.core.packing.ContextAssembler::appendedCurrentVersion)
                .toList()
            : List.<MemoryRecord>of();
    results.removeAll(appended);
    // KNOWN LIMITATION: topics and entities are still trimmed after retrieval, and so under-return
    // in exactly the way the type filter did — a selective topic will come back short or empty. The
    // filter matches metadata by equality and these are CSV set-intersections, so narrowing
    // retrieval by them needs a predicate the filter cannot yet express. Recorded rather than left
    // to be rediscovered as a mystery zero.
    if (request.topics() != null && !request.topics().isEmpty()) {
      results.removeIf(record -> !csvIntersects(record.metadata().get("topics"), request.topics()));
    }
    if (request.entities() != null && !request.entities().isEmpty()) {
      results.removeIf(
          record -> !csvIntersects(record.metadata().get("entities"), request.entities()));
    }

    var from = Math.min(request.effectiveOffset(), results.size());
    var to = Math.min(from + limit, results.size());
    var selected = new ArrayList<>(results.subList(from, to));
    // Core expansion appends one ephemeral narration after the ranked base hits. A full REST
    // page would otherwise discard all of that evidence. Keep the ordinary offset and ranking,
    // but reserve the page's last slot for this narration, displacing its lowest-ranked base hit.
    // Filtering above still applies; empty/out-of-range pages and non-narrated expansion retain
    // their existing pagination. The same query-scoped narration may appear on successive pages.
    if (!selected.isEmpty() && !results.isEmpty()) {
      var last = results.getLast();
      if (last.id().startsWith("walk:")
          && last.metadata().containsKey(com.integrallis.memory.core.graph.ClaimTrunk.ANCHOR_KEY)
          && last.metadata().containsKey("derivedFrom")
          && !selected.contains(last)) {
        selected.set(selected.size() - 1, last);
      }
    }
    var onPage = new java.util.HashSet<PageRecordId>();
    selected.forEach(
        record -> onPage.add(new PageRecordId(record.scope().segmentKey(), record.id())));
    for (var current : appended) {
      if (com.integrallis.memory.core.packing.ContextAssembler.appendedFor(current).stream()
          .anyMatch(id -> onPage.contains(new PageRecordId(current.scope().segmentKey(), id)))) {
        selected.add(current);
      }
    }
    if (manifest != null) {
      var afterFilters = new java.util.HashSet<String>();
      results.forEach(record -> afterFilters.add(record.id()));
      appended.forEach(record -> afterFilters.add(record.id()));
      var served = selected.stream().map(MemoryRecord::id).toList();
      manifest =
          manifest.servedOnly(
              served,
              id ->
                  afterFilters.contains(id)
                      ? new com.integrallis.memory.api.query.RecallManifest.Excluded(
                          id,
                          com.integrallis.memory.api.query.RecallManifest.Rule.BUDGET,
                          "outside the requested page (offset "
                              + request.effectiveOffset()
                              + ", limit "
                              + limit
                              + ")")
                      : new com.integrallis.memory.api.query.RecallManifest.Excluded(
                          id,
                          com.integrallis.memory.api.query.RecallManifest.Rule.FILTER,
                          "matched none of the requested topics or entities"),
              // The route's page and filters are already in the hash: recallWithManifest's context.
              manifest.requestHash());
    }
    // The valid-time instant the recall read at: a replay's is the recorded manifest's.
    var believedAt = manifest != null ? manifest.validAt() : filter.validAt().orElse(Instant.now());
    return new Searched(who, scope, selected, manifest, trace, believedAt, Map.copyOf(epochs));
  }

  private static java.util.SequencedMap<MemoryScope, Principal> recallCallers(
      SearchRequest request, String tenant) {
    var names = request.scopes();
    if (names.isEmpty()
        || names.size() > 64
        || !request.userId().equals(names.getFirst())
        || names.stream().anyMatch(name -> name == null || name.isBlank() || name.equals("*"))
        || new java.util.HashSet<>(names).size() != names.size()) {
      throw new IllegalArgumentException(
          "scopes must name 1 to 64 distinct partitions, starting with scope/userId; wildcards are not supported");
    }
    var callers = new java.util.LinkedHashMap<MemoryScope, Principal>();
    for (var name : names) {
      callers.put(MemoryScope.of(tenant, name), principalFor(name, tenant, request.agentId()));
    }
    return callers;
  }

  // ------------------------------------------------------------------
  // Types — the reference's listMemoryTypes, MemoryApiController.java:309-324.
  // Also the harness adapter's health check, *_memory_server.py:1121-1136 (PORTING.md).
  // ------------------------------------------------------------------

  @GetMapping("/types")
  public ResponseEntity<ApiResponse<List<Map<String, String>>>> listMemoryTypes() {
    var listed =
        types.all().stream()
            .map(
                spec ->
                    Map.of(
                        "id", spec.typeId(),
                        "name", spec.displayName(),
                        "description", spec.displayName()))
            .toList();
    return ResponseEntity.ok(ApiResponse.success(listed));
  }

  // ------------------------------------------------------------------

  /**
   * Runs the segment's maintenance: type lifecycles (TTL expiry, forgetting), expired
   * working-memory sessions, then curation (deduplication, and consolidation of old memories when a
   * summarizer is configured). Every outcome is a claim — memories stop surfacing, none are
   * destroyed.
   *
   * <p>Explicitly triggered rather than scheduled: a background pass that silently rewrote a store
   * mid-benchmark would perturb what is being measured, and an operator deserves to choose when
   * curation runs.
   */
  @PostMapping("/maintenance")
  public ResponseEntity<ApiResponse<Map<String, Object>>> maintenance(
      @com.integrallis.memory.server.api.RequestKeys({
            "userId",
            "namespace",
            "deduplicate",
            "similarity",
            "consolidateType",
            "olderThanDays",
            "minimumToFold"
          })
          @RequestBody
          Map<String, Object> request) {
    var userId = String.valueOf(request.getOrDefault("userId", ""));
    if (userId.isBlank()) {
      throw new IllegalArgumentException("userId is required");
    }
    var requestedType = request.get("consolidateType");
    if (requestedType != null && !(requestedType instanceof String)) {
      throw new IllegalArgumentException(
          "consolidateType must be a string naming a memory type, not " + requestedType);
    }
    var consolidateType = (String) requestedType;
    if (consolidateType != null && !consolidateType.isBlank()) {
      // Episodic only (#277): refused before any stage runs, summariser or not.
      com.integrallis.memory.core.Compaction.requireEpisodic(consolidateType);
    }
    var tenant = namespaceOf((String) request.get("namespace"));
    var scope = MemoryScope.of(tenant, userId);
    var report = new java.util.LinkedHashMap<String, Object>();
    // As the named user, so a read-only attachment refuses the pass: every stage below retires.
    var who = principalOf(userId, tenant);

    var lifecycle = memory.maintain(who, scope);
    var byType = new java.util.LinkedHashMap<String, Object>();
    lifecycle
        .byType()
        .forEach(
            (typeId, stats) ->
                byType.put(
                    typeId,
                    Map.of(
                        "processed", stats.processed(),
                        "expiredByTtl", stats.expiredByTtl(),
                        "evicted", stats.evicted(),
                        "belowThreshold", stats.belowThreshold())));
    report.put("lifecycle", byType);
    // Authored staleness (#58) is the author's, not a type's, so it is one count for the pass.
    report.put("stale", lifecycle.stale());
    // Expired working-memory sessions (#294): removed here, each staged memory they held
    // journalled RETIRED, so an abandoned session's candidates are counted rather than vanishing.
    var swept = memory.expireSessions(who, scope);
    report.put("sessions", Map.of("expired", swept.sessions(), "stagedDiscarded", swept.staged()));

    if (Boolean.parseBoolean(String.valueOf(request.getOrDefault("deduplicate", "true")))) {
      var similarity =
          Double.parseDouble(String.valueOf(request.getOrDefault("similarity", "0.95")));
      var deduped = memory.deduplicate(who, scope, similarity);
      report.put(
          "deduplication",
          Map.of(
              "examined", deduped.examined(),
              "retired", deduped.deduplicated(),
              "refusedByPolicy", deduped.refusedByPolicy(),
              "keptPinned", deduped.keptPinned(),
              "keptByTrust", deduped.keptByTrust()));
    }

    if (consolidateType != null && !consolidateType.isBlank()) {
      var summarizer = summarizers.getIfAvailable();
      if (summarizer == null) {
        // Saying so beats reporting zero: a caller must be able to tell "nothing to fold" from
        // "this server has no summarizer configured".
        report.put("consolidation", Map.of("skipped", "no summarizer configured"));
      } else {
        var days = Integer.parseInt(String.valueOf(request.getOrDefault("olderThanDays", "30")));
        var minimum = Integer.parseInt(String.valueOf(request.getOrDefault("minimumToFold", "3")));
        var folded =
            memory.consolidate(
                who, scope, consolidateType, java.time.Duration.ofDays(days), minimum, summarizer);
        report.put(
            "consolidation",
            Map.of(
                "examined", folded.examined(),
                "folded", folded.consolidated(),
                "summaries", folded.summariesWritten(),
                "refusedByPolicy", folded.refusedByPolicy(),
                "keptPinned", folded.keptPinned(),
                "keptByTrust", folded.keptByTrust(),
                // Distinguishes "the summary was refused by an erasure" from a blank summary.
                "droppedByErasure", folded.droppedByErasure()));
      }
    }
    return ResponseEntity.ok(ApiResponse.success(report));
  }

  /**
   * Walks the claim graph assembled for this segment and answers with the paths it found, each
   * carrying the memories that justify it.
   *
   * <p>The graph is assembled per request from currently-valid claims, so a superseded link cannot
   * appear in a path — not filtered afterwards, never assembled. Seeds come from the graph's own
   * entity vocabulary matched against the query, so no entity recogniser and no model are involved:
   * this measures what structure alone contributes.
   */
  @PostMapping("/walk")
  public ResponseEntity<ApiResponse<Map<String, Object>>> walk(
      @com.integrallis.memory.server.api.RequestKeys({
            "userId",
            "namespace",
            "query",
            "maxHops",
            "maxSeeds",
            "maxPaths",
            "agentId"
          })
          @RequestBody
          Map<String, Object> request) {
    var userId = String.valueOf(request.getOrDefault("userId", ""));
    if (userId.isBlank()) {
      throw new IllegalArgumentException("userId is required");
    }
    var query = String.valueOf(request.getOrDefault("query", ""));
    if (query.isBlank()) {
      throw new IllegalArgumentException("query is required");
    }
    var tenant = namespaceOf((String) request.get("namespace"));
    var scope = MemoryScope.of(tenant, userId);
    var maxHops = Integer.parseInt(String.valueOf(request.getOrDefault("maxHops", "2")));
    var maxSeeds = Integer.parseInt(String.valueOf(request.getOrDefault("maxSeeds", "4")));
    var maxPaths = Integer.parseInt(String.valueOf(request.getOrDefault("maxPaths", "40")));

    // As the caller the body names (#233): the walk follows only claims the caller may read, by
    // the same predicate recall uses (PR #451 final check), so neither another agent's private
    // claim nor one above the caller's clearance is an edge in it.
    var who = principalFor(userId, tenant, (String) request.get("agentId"));
    var graph =
        com.integrallis.memory.core.graph.ClaimGraph.assemble(
            memory.engine(), scope, Instant.now(), record -> memory.secured().mayRead(who, record));
    var seeds = graph.seedsIn(query, maxSeeds);
    var paths = new ArrayList<Map<String, Object>>();
    for (var seed : seeds) {
      for (var path : graph.walk(seed, maxHops)) {
        if (paths.size() >= maxPaths) {
          break;
        }
        paths.add(
            Map.of(
                "path", path.toString(),
                "end", path.end(),
                "hops", path.edges().size(),
                "evidence", path.evidence().stream().map(MemoryRecord::content).toList()));
      }
    }
    return ResponseEntity.ok(
        ApiResponse.success(
            Map.of(
                "edges",
                graph.size(),
                "entities",
                graph.entities().size(),
                "seeds",
                seeds,
                "paths",
                paths)));
  }

  // ------------------------------------------------------------------
  // Agent tools — the memory-mcp catalog over HTTP. An MCP transport binds the same specs;
  // exposing them here means an agent host without MCP can still call them.
  // ------------------------------------------------------------------

  @GetMapping("/tools")
  public ResponseEntity<ApiResponse<List<Map<String, Object>>>> listTools() {
    var listed =
        tools.specs().stream()
            .map(
                spec ->
                    Map.of(
                        "name",
                        (Object) spec.name(),
                        "description",
                        spec.description(),
                        "parameters",
                        spec.parameters().stream()
                            .map(
                                p ->
                                    Map.of(
                                        "name", (Object) p.name(),
                                        "type", p.type(),
                                        "description", p.description(),
                                        "required", p.required()))
                            .toList()))
            .toList();
    return ResponseEntity.ok(ApiResponse.success(listed));
  }

  @PostMapping("/tools/{name}")
  public ResponseEntity<ApiResponse<String>> callTool(
      @PathVariable String name,
      @com.integrallis.memory.server.api.RequestKeys(
              checkedBy = "callTool: the tool's declared parameters")
          @RequestBody
          Map<String, Object> arguments) {
    var spec = tools.tool(name);
    if (spec.isEmpty()) {
      throw new IllegalArgumentException(
          "Unknown tool: "
              + name
              + " (available: "
              + tools.specs().stream().map(com.integrallis.memory.mcp.MemoryToolSpec::name).toList()
              + ")");
    }
    // The checks the MCP endpoint applies too (#471, #458 S1): one gate for both surfaces.
    com.integrallis.memory.server.access.ToolCallGate.admit(spec.get(), arguments, tools.tenant());
    return ResponseEntity.ok(ApiResponse.success(spec.get().call(arguments)));
  }

  /**
   * The fields an update does not apply, refused with a 400 naming them (#235). An update replaces
   * the text and carries the old version's claim key, valid time, trust and session; a request
   * naming any of these would otherwise be answered 200 while its value was ignored.
   */
  private static void refuseCreateOnlyFields(MemoryRequest request) {
    var named = new ArrayList<String>();
    if (request.singleValued() != null) {
      named.add("singleValued");
    }
    var names =
        List.of("subject", "predicate", "object", "validFrom", "occurredAt", "source", "sessionId");
    var values =
        java.util.Arrays.asList(
            request.subject(),
            request.predicate(),
            request.object(),
            request.validFrom(),
            request.occurredAt(),
            request.source(),
            request.sessionId());
    for (int i = 0; i < names.size(); i++) {
      var value = values.get(i);
      if (value != null && !value.isBlank()) {
        named.add(names.get(i));
      }
    }
    if (!named.isEmpty()) {
      throw new IllegalArgumentException(
          named
              + " not accepted on an update: an update replaces the text, authority, topics,"
              + " entities, pin, status, staleAfter and attestation, and keeps the old version's"
              + " claim, valid time and session (and its trust and verifications when the text is"
              + " unchanged). Store a new memory to change those.");
    }
  }

  /** The request's write authority (#22); absent or unknown is a refusal (400), never a default. */
  /**
   * The response header every read carries (#340): the segment's erasure epoch, which a client
   * hands back on a write derived from what it read ({@link #ERASURE_EPOCH_REQUEST}).
   */
  public static final String ERASURE_EPOCH_RESPONSE = "Memory-Erasure-Epoch";

  /** JSON object of partition names to erasure epochs on an explicit scopes search. */
  public static final String ERASURE_EPOCHS_RESPONSE = "Memory-Erasure-Epochs";

  private static final JsonMapper EPOCH_JSON =
      JsonMapper.builder().enable(JsonWriteFeature.ESCAPE_NON_ASCII).build();

  /**
   * The request header a derived write carries: the epoch the client read under. When the segment
   * has been erased since, the write is a 409 and nothing is written.
   */
  public static final String ERASURE_EPOCH_REQUEST = "If-Erasure-Epoch";

  /** The segment's current erasure epoch, as {@link #ERASURE_EPOCH_RESPONSE} carries it. */
  private long epochOf(MemoryScope scope) {
    return memory.engine().erasureEpoch(scope.segment());
  }

  private static WriteAuthority authorityOf(MemoryRequest request) {
    if (request.authority() == null || request.authority().isBlank()) {
      throw new SecuredMemoryStore.MissingWriteAuthorityException("(request)");
    }
    // Only an authority the credential lists (#458 S1); any under asserted identity.
    return RequestIdentity.current().authority(WriteAuthority.parse(request.authority()));
  }

  /** A strong ETag over a content hash. */
  private static String etagOf(String contentHash) {
    return "\"" + contentHash + "\"";
  }

  /**
   * The hash an If-Match header names, or null when absent; weak and strong forms both accepted.
   */
  private static String hashOf(String ifMatch) {
    if (ifMatch == null || ifMatch.isBlank() || ifMatch.trim().equals("*")) {
      return null;
    }
    var value = ifMatch.trim();
    if (value.startsWith("W/")) {
      value = value.substring(2);
    }
    return value.replace("\"", "");
  }

  /**
   * A conditional write whose hash was stale (#24): 412 with the current version's hash as the
   * ETag, so the caller can re-read exactly what replaced the version it held.
   */
  @ExceptionHandler(com.integrallis.memory.api.admission.StaleWriteException.class)
  public ResponseEntity<ApiResponse<Void>> stale(
      com.integrallis.memory.api.admission.StaleWriteException e) {
    var response = ResponseEntity.status(HttpStatus.PRECONDITION_FAILED);
    e.currentHash().ifPresent(hash -> response.eTag(etagOf(hash)));
    return response.body(ApiResponse.error(e.getMessage()));
  }

  @ExceptionHandler(IllegalArgumentException.class)
  public ResponseEntity<ApiResponse<Void>> badRequest(IllegalArgumentException e) {
    return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
  }

  /** A write into a scope the caller is attached to read-only (#23). */
  @ExceptionHandler(SecuredMemoryStore.ReadOnlyAttachmentException.class)
  public ResponseEntity<ApiResponse<Void>> readOnly(
      SecuredMemoryStore.ReadOnlyAttachmentException e) {
    return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
  }

  @ExceptionHandler(SecuredMemoryStore.AccessDeniedException.class)
  public ResponseEntity<ApiResponse<Void>> denied(SecuredMemoryStore.AccessDeniedException e) {
    return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
  }

  /**
   * When this content was true, which is what supersession must order by.
   *
   * <p>Falls back to arrival. That is correct only when arrival preserves source order, and
   * concurrent ingestion does not: measured 2026-09-06, a document stating "the author is Dickens"
   * at item 107 and "the author is Darwin" at item 146 was stored with Dickens current, because
   * four workers raced and the wall clock decided. The later statement is the correction and must
   * win, so a caller that knows the source ordering sends it.
   */
  private static Instant occurredAt(MemoryRequest request) {
    var declared = request.occurredAt();
    if (declared == null || declared.isBlank()) {
      return Instant.now();
    }
    try {
      return Instant.parse(declared.trim());
    } catch (java.time.format.DateTimeParseException malformed) {
      // Loudly, not silently: a run that quietly fell back to arrival time would look exactly like
      // a run that had ordered correctly and would be wrong in a way nothing reports.
      throw new IllegalArgumentException(
          "occurredAt must be an ISO-8601 instant, got '" + declared + "'", malformed);
    }
  }

  /** An optional ISO-8601 instant from a request; a 400 naming the field when malformed. */
  private static Optional<Instant> instantParam(String name, String value) {
    if (value == null || value.isBlank()) {
      return Optional.empty();
    }
    try {
      return Optional.of(Instant.parse(value.trim()));
    } catch (java.time.format.DateTimeParseException malformed) {
      throw new IllegalArgumentException(
          name + " must be an ISO-8601 instant, got '" + value + "'", malformed);
    }
  }

  private void requireKnownType(String typeId) {
    if (types.spec(typeId).isEmpty()) {
      throw new IllegalArgumentException(
          "Unknown memory type: "
              + typeId
              + " (available: "
              + types.all().stream().map(spec -> spec.typeId()).toList()
              + ")");
    }
  }

  /**
   * The memory with this id and type in the requester's own segment, read as the requester.
   *
   * <p>Only that segment is consulted (#175). These endpoints once searched every segment the
   * server had seen and read each as its owner, which returned any tenant's record to anyone who
   * knew its id without evaluating access. A record outside the segment is absent; one inside it
   * that the principal may not read throws {@link SecuredMemoryStore.AccessDeniedException}, a 403.
   */
  private Optional<MemoryRecord> findOwn(
      String userId, String tenant, String agentId, String id, String typeId) {
    return memory
        .get(principalFor(userId, tenant, agentId), MemoryScope.of(tenant, userId), id)
        .filter(record -> record.typeId().equals(typeId));
  }

  /**
   * {@link #findOwn} for a write (PUT, DELETE): a memory the caller may not read is answered as one
   * that does not exist (#469 review), since 403 there and 404 for a missing id told a writer which
   * ids exist. The read already journalled the refusal. A memory the caller may read but not write
   * is still refused with 403 by the write itself.
   */
  private Optional<MemoryRecord> findOwnForWrite(
      String userId, String tenant, String agentId, String id, String typeId) {
    try {
      return findOwn(userId, tenant, agentId, id, typeId);
    } catch (com.integrallis.memory.security.SecuredMemoryStore.AccessDeniedException refused) {
      return Optional.empty();
    }
  }

  /** The request's user, required as it is on every other endpoint; absent is a 400. */
  private static String requireUser(String userId) {
    if (userId == null || userId.isBlank()) {
      throw new IllegalArgumentException("userId is required");
    }
    return userId;
  }

  /**
   * Fields that read as filters but that this server does not apply are refused when set away from
   * the reference's default (review of #477). {@code includeRaptorSummaries} and {@code
   * includeRaptorLeaves} default to true, and there are no RAPTOR tiers here, so true changes
   * nothing and is reported in {@code Memory-Ignored-Fields}; false asks to exclude something and
   * would be silently ignored, so it is a 400.
   */
  private static void refuseUnappliedFilters(SearchRequest request) {
    var refused = new java.util.TreeSet<String>();
    if (Boolean.FALSE.equals(request.includeRaptorSummaries())) {
      refused.add("includeRaptorSummaries");
    }
    if (Boolean.FALSE.equals(request.includeRaptorLeaves())) {
      refused.add("includeRaptorLeaves");
    }
    if (!refused.isEmpty()) {
      throw new IllegalArgumentException(
          refused
              + " set to false asks to exclude RAPTOR tiers, which this server does not have, so the"
              + " filter cannot be applied; omit the field or send true");
    }
  }

  private void warnAboutIgnoredFields(SearchRequest request) {
    warnIf(
        request.effectiveMode() != SearchRequest.SearchMode.HYBRID
            && !modeName(request.effectiveMode()).equals(serverRetrievalMode),
        "mode",
        "request mode "
            + request.effectiveMode()
            + " ignored — retrieval profile is fixed per server run (currently '"
            + serverRetrievalMode
            + "'); restart with memory.server.retrieval.mode, or the profile's retrieval.mode, to"
            + " change it");
    warnIf(
        request.textWeight() != null || request.vectorWeight() != null,
        "channelWeights",
        "textWeight/vectorWeight ignored — this engine fuses channels by reciprocal rank, not"
            + " weighted sum (fusion smoothing is the analogous knob, fixed per server run)");
    warnIf(
        Boolean.TRUE.equals(request.includeHierarchicalContext())
            || Boolean.TRUE.equals(request.globalContextMode()),
        "raptor",
        "RAPTOR hierarchical/global-context options ignored — no RAPTOR subsystem here yet");
    warnIf(
        Boolean.TRUE.equals(request.enableReranking()),
        "reranking",
        "enableReranking ignored — no cross-encoder reranker here yet");
  }

  private void warnIf(boolean condition, String field, String message) {
    if (condition && warnedFields.add(field)) {
      log.warn("[ignored-field] {}", message);
    }
  }

  private static String modeName(SearchRequest.SearchMode mode) {
    return switch (mode) {
      case TEXT -> "lexical";
      case VECTOR -> "semantic";
      case HYBRID -> "hybrid";
      case FILTER_ONLY -> "filter-only";
    };
  }

  private MemoryResponse toResponse(MemoryRecord record) {
    return toResponse(record, Instant.now());
  }

  /**
   * Marked stale as of {@code believedAt} under memory.server.retrieval.exclude-stale (#58, #612);
   * unmarked while it is off.
   */
  private MemoryResponse toResponse(MemoryRecord record, Instant believedAt) {
    return MemoryResponse.rendering(memory.engine().excludeStale(), believedAt).apply(record);
  }

  /**
   * The attestation a request declares (#59), validated before anything runs, written into the
   * metadata; whether there was one. One that names nothing is refused rather than stored, since it
   * would make the memory "attested" while saying nothing about any computation.
   */
  private static boolean putAttestation(Map<String, String> metadata, MemoryRequest request) {
    if (request.attestation() == null) {
      return false;
    }
    request.attestation().toAttestation().putInto(metadata);
    return true;
  }

  /**
   * The authored lifecycle a request declares (#58), validated before anything runs. A value that
   * is not one OKF defines is refused rather than stored: a misspelt status would be surfaced as if
   * the author had said it, and a stale_after that does not parse would silently never retire
   * anything. Absent leaves the metadata as it is, which on an update keeps the old reading's
   * values.
   */
  /**
   * A request may supply the four stored-summary fields on any type, with a matching source hash.
   * Other metadata is restricted to the agent type's declared fields (#40). Neither path sets
   * authority, trust or server-stamped provenance. An empty value removes a field on update; a
   * partially cleared summary is refused.
   */
  private static void putTypeFields(
      Map<String, String> metadata, String typeId, MemoryRequest request, boolean replacing) {
    var given = request.metadata();
    if (given == null || given.isEmpty()) {
      return;
    }
    var remaining = new java.util.LinkedHashMap<>(given);
    var summaryKeys = com.integrallis.memory.api.packing.StoredContextSummary.KEYS;
    if (summaryKeys.stream().anyMatch(given::containsKey)) {
      for (var key : summaryKeys) {
        if (!remaining.containsKey(key)) continue;
        var value = remaining.remove(key);
        if (value == null || value.isBlank()) metadata.remove(key);
        else metadata.put(key, value);
      }
      if (summaryKeys.stream().anyMatch(metadata::containsKey)) {
        if (!metadata.keySet().containsAll(summaryKeys))
          throw new IllegalArgumentException(
              "stored summary requires text, sourceHash, model and promptVersion");
        var summary =
            new com.integrallis.memory.api.packing.StoredContextSummary(
                metadata.get("contextSummary.text"),
                metadata.get("contextSummary.sourceHash"),
                metadata.get("contextSummary.model"),
                metadata.get("contextSummary.promptVersion"));
        if (!summary
            .sourceHash()
            .equals(
                com.integrallis.memory.api.packing.StoredContextSummary.sourceHash(request.text())))
          throw new IllegalArgumentException(
              "stored summary sourceHash does not match the supplied text");
        metadata.putAll(summary.metadata());
      }
    }
    given = remaining;
    if (given.isEmpty()) return;
    var fields = com.integrallis.memory.core.types.AgentTypes.fieldsOf(typeId);
    if (fields.isEmpty()) {
      throw new IllegalArgumentException(
          "metadata is not accepted for memoryType "
              + typeId
              + "; only the agent types "
              + com.integrallis.memory.core.types.AgentTypes.ids()
              + " take metadata, each with its own fields");
    }
    // For one release a task's progress may still be given as metadata.status (#614 item 2): it
    // is read as metadata.progress here, before the merge, so it wins over the progress the old
    // version carries, an empty one clears the progress (not the lifecycle), and it never meets
    // a top-level status, which is the lifecycle.
    given = asCurrentFields(typeId, given);
    var unknown = new java.util.TreeSet<>(given.keySet());
    fields.forEach(unknown::remove);
    if (!unknown.isEmpty()) {
      throw new IllegalArgumentException(
          "metadata "
              + unknown
              + " is not a "
              + typeId
              + " field; a "
              + typeId
              + " takes "
              + fields);
    }
    given.forEach(
        (key, value) -> {
          if (value == null || value.isBlank()) {
            if (replacing) {
              metadata.remove(key);
            }
          } else {
            metadata.put(key, value.strip());
          }
        });
  }

  /**
   * A request's type fields with a field given under an earlier release's key renamed to its
   * current one (#614 item 2): on a task, metadata.status is metadata.progress, whatever its value,
   * so an unreadable value is refused as a progress and an empty one clears the progress. Both
   * given, with different values, is a 400: the request would say two things.
   */
  private static Map<String, String> asCurrentFields(String typeId, Map<String, String> given) {
    if (!com.integrallis.memory.core.types.AgentTypes.TASK.equals(typeId)
        || !given.containsKey(com.integrallis.memory.core.types.TaskGraph.LEGACY_PROGRESS_KEY)) {
      return given;
    }
    var legacy = given.get(com.integrallis.memory.core.types.TaskGraph.LEGACY_PROGRESS_KEY);
    var current = given.get(com.integrallis.memory.core.types.TaskGraph.PROGRESS_KEY);
    if (current != null && !java.util.Objects.equals(strip(current), strip(legacy))) {
      throw new IllegalArgumentException(
          "metadata.status (a task's progress, accepted for one more release) and metadata."
              + com.integrallis.memory.core.types.TaskGraph.PROGRESS_KEY
              + " give different values; send "
              + com.integrallis.memory.core.types.TaskGraph.PROGRESS_KEY
              + " only");
    }
    var out = new java.util.LinkedHashMap<>(given);
    out.remove(com.integrallis.memory.core.types.TaskGraph.LEGACY_PROGRESS_KEY);
    out.put(com.integrallis.memory.core.types.TaskGraph.PROGRESS_KEY, legacy);
    return out;
  }

  private static String strip(String value) {
    return value == null ? "" : value.strip();
  }

  private static void putLifecycle(Map<String, String> metadata, MemoryRequest request) {
    if (request.status() != null && !request.status().isBlank()) {
      var status =
          AuthoredStatus.parse(request.status())
              .orElseThrow(
                  () ->
                      new IllegalArgumentException(
                          "status must be draft, stable or deprecated: " + request.status()));
      metadata.put(AuthoredStatus.KEY, status.declared());
    }
    if (request.staleAfter() != null && !request.staleAfter().isBlank()) {
      var declared =
          StaleAfter.declared(request.staleAfter())
              .orElseThrow(
                  () ->
                      new IllegalArgumentException(
                          "staleAfter must be an ISO 8601 datetime with an offset or a YYYY-MM-DD"
                              + " date: "
                              + StaleAfter.problem(request.staleAfter()).orElse("")));
      metadata.put(StaleAfter.KEY, declared);
    }
  }

  /** Who the request acts as, naming no agent (#458 S1: the credential's, under one). */
  private static Principal principalOf(String userId, String tenant) {
    return RequestIdentity.current().principal(tenant, userId, null);
  }

  /**
   * The user, or the agent acting for them when the request names one (#83); under a credential,
   * the credential's principal, the request's fields narrowed against it (#458 S1).
   */
  private static Principal principalFor(String userId, String tenant, String agentId) {
    return RequestIdentity.current().principal(tenant, userId, agentId);
  }

  /**
   * The user's segment, narrowed to the writing agent and to the session when the request names
   * them (#83). The session is part of the scope, not only metadata, so a policy requiring one can
   * be satisfied (#232); reads are unaffected, since a filter naming no session matches any.
   */
  private static MemoryScope scopeFor(
      String tenant, String userId, String requestedAgent, String sessionId) {
    // Under a credential the partition is checked before anything reads it, and an agent
    // credential's writes carry its own agent whether or not the request names it (#458 S1).
    var caller = RequestIdentity.current();
    caller.requirePartition(tenant, userId);
    var agentId = caller.agent(requestedAgent);
    var scope = MemoryScope.of(tenant, userId);
    if (agentId != null && !agentId.isBlank()) {
      scope = scope.withAgent(agentId);
    }
    return sessionId == null || sessionId.isBlank() ? scope : scope.withSession(sessionId);
  }

  /** The tenant the request names; under a credential, one of the credential's (#458 S1). */
  private static String namespaceOf(String namespace) {
    return RequestIdentity.current().tenant(namespace);
  }

  private static void putCsv(Map<String, String> metadata, String key, List<String> values) {
    if (values != null && !values.isEmpty()) {
      metadata.put(key, String.join(",", values));
    }
  }

  private static List<String> csvList(String csv) {
    return csv == null || csv.isBlank() ? List.of() : List.of(csv.split(","));
  }

  private static boolean csvIntersects(String csv, List<String> wanted) {
    var present = csvList(csv);
    return wanted.stream().anyMatch(present::contains);
  }

  private static String newId() {
    return "mem-" + UUID.randomUUID();
  }
}
