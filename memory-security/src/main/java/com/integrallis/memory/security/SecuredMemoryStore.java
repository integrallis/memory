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
package com.integrallis.memory.security;

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.Verification;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.security.Permission;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.security.Sensitivity;
import com.integrallis.memory.core.MemoryStore;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * The engine with a caller: every operation takes a {@link Principal} and passes the record-level
 * policy gate before anything is returned or written.
 *
 * <p>This is the single enforcement point in front of {@link MemoryStore}, and every serving
 * surface — plain Java, REST, MCP, the framework adapters — is expected to go through it. The
 * engine underneath stays principal-free, which keeps the unsecured embedded path honest and the
 * policy logic in exactly one place. Tenant isolation does not depend on this class: the segment
 * key space makes cross-tenant access structurally impossible, and the evaluator's tenant check is
 * belt-and-braces on top.
 *
 * <p>Reads <b>filter</b> rather than fail: a recall returns what the principal may see, because
 * "here is what you are allowed to know" is the correct answer to a search. Point reads and writes
 * <b>deny loudly</b>, because silently swallowing a targeted operation hides a policy problem.
 *
 * <p>Admission additionally runs PII protection: findings are annotated (raising sensitivity to
 * CONFIDENTIAL), redacted, or rejected per {@link PiiHandling}.
 */
public final class SecuredMemoryStore {

  /** Metadata key under which annotated PII findings travel with a record. */
  public static final String PII_METADATA_KEY = "pii";

  /**
   * The detail every withheld-by-clearance journal line starts with (#462): {@code recall
   * withheld-by-clearance caller=<type>:<id> count=<n> level=<highest withheld>
   * clearance=<caller's>}. No record id, no content. The facade shows the line only to a reader
   * cleared for {@code level} ({@link #withheldLevel}), so it reaches operators, never the
   * uncleared caller.
   */
  public static final String WITHHELD_BY_CLEARANCE = "recall withheld-by-clearance";

  private static final java.util.regex.Pattern WITHHELD_LEVEL =
      java.util.regex.Pattern.compile(" level=([A-Z]+)");

  /**
   * The highest sensitivity a withheld-by-clearance journal line counts, or empty when the line is
   * not one: what a reader's clearance must admit to see the line.
   */
  public static java.util.Optional<Sensitivity> withheldLevel(
      com.integrallis.memory.api.admission.AdmissionJournal.Entry entry) {
    if (!entry.detail().startsWith(WITHHELD_BY_CLEARANCE)) {
      return java.util.Optional.empty();
    }
    var level = WITHHELD_LEVEL.matcher(entry.detail());
    return java.util.Optional.of(
        level.find() ? Sensitivity.valueOf(level.group(1)) : Sensitivity.RESTRICTED);
  }

  private final java.util.concurrent.atomic.AtomicLong withheldByClearance =
      new java.util.concurrent.atomic.AtomicLong();

  /**
   * Metadata naming a sensitivity raise PII handling made, {@code <before>-><after> (<kinds>)}
   * (#462): present exactly when a finding raised the record's level.
   */
  public static final String PII_SENSITIVITY_METADATA_KEY = "piiSensitivity";

  private final MemoryStore store;
  private final MemoryAccessEvaluator evaluator;

  /**
   * The capability the engine paths ({@link #admitDerived}, {@link #supersedeDerived}, {@link
   * #admissibleDerived}) require: handed out once ({@link #claimEngineToken}), to the facade that
   * builds this store, before anyone else can reach the store.
   */
  private final java.util.concurrent.atomic.AtomicReference<EngineToken> engineToken =
      new java.util.concurrent.atomic.AtomicReference<>();

  /**
   * Proof of being the engine that owns this store (review of #467): the only way to write engine
   * provenance through it. Obtainable once per store, from {@link #claimEngineToken}; no public
   * constructor, and a token from another store is refused.
   *
   * <p><b>Threat model.</b> Engine provenance (a system authority, the reserved keys of {@code
   * EngineProvenance}) is enforced against every surface (REST, MCP, CLI, the Spring AI and
   * LangChain4j adapters) and every caller path of this store and the facade. Code running in the
   * embedding JVM is trusted and can bypass it by design: it can reach the engine directly ({@code
   * Memory.engine()}), wrap it in a second store and claim that store's token, or use reflection.
   * The token protects against surface callers and against accidental misuse, not against the
   * embedder ({@code EngineTokenTest.inProcessCodeIsTrustedByDesign}).
   */
  public static final class EngineToken {
    private EngineToken() {}
  }

  /**
   * Hands out this store's engine token, once. The facade claims it when it builds the store, so a
   * library embedder holding the store afterwards ({@code Memory.secured()}) cannot claim it.
   *
   * @throws IllegalStateException when the token was already claimed
   */
  public EngineToken claimEngineToken() {
    var token = new EngineToken();
    if (!engineToken.compareAndSet(null, token)) {
      throw new IllegalStateException("this store's engine token was already claimed");
    }
    return token;
  }

  private void requireEngine(EngineToken token) {
    var owner = engineToken.get();
    if (token == null || owner == null || token != owner) {
      throw new SecurityException(
          "an engine path of this store was called without the engine's token");
    }
  }

  private final PiiProtector pii;
  private final PiiHandling piiHandling;

  /** Secret detection on write (#463); on unless switched off. */
  private final SecretRedactor secrets = new SecretRedactor();

  private volatile boolean secretRedaction = true;

  /** Secrets replaced by a placeholder in text written since start (#463). */
  private final java.util.concurrent.atomic.AtomicLong secretsRedacted =
      new java.util.concurrent.atomic.AtomicLong();

  /**
   * Switches secret redaction on write (#463; owner decision: redact on write). On, the default,
   * every secret {@link SecretRedactor} finds in a memory's content is replaced by its typed
   * placeholder ({@code [REDACTED:aws-key]}) before the memory is admitted, embedded or stored, on
   * every path that applies the PII policy; the facade installs the same rewrite on conversation
   * turns ({@link #redactSecrets(String)}). Off, text is stored as written.
   */
  public void secretRedaction(boolean on) {
    this.secretRedaction = on;
  }

  /** Whether secret redaction on write is on (#463). */
  public boolean secretRedaction() {
    return secretRedaction;
  }

  /** How many secrets were replaced in text written since start (#463). */
  public long secretsRedacted() {
    return secretsRedacted.get();
  }

  /**
   * {@code text} as it will be stored: each secret replaced by its placeholder while redaction is
   * on, unchanged while it is off. Counts nothing: the caller counts what it writes ({@link
   * #countRedacted}).
   */
  public SecretRedactor.Redaction redactSecrets(String text) {
    return secretRedaction
        ? secrets.redact(text)
        : new SecretRedactor.Redaction(text, java.util.List.of());
  }

  /**
   * {@code text} with its secrets replaced, counted as written (#463): for a surface that derives a
   * stored key from a caller's text (a claim's subject is lower-cased before it is stored, which
   * hides a key's shape), so it redacts before it keys.
   */
  public String redactAndCount(String text) {
    var redacted = redactSecrets(text);
    countRedacted(redacted.findings().size());
    return redacted.text();
  }

  /**
   * Whether secret redaction rewrites the value under {@code key} (review of #591, round 2): not
   * for the keys only the engine writes ({@link
   * com.integrallis.memory.api.provenance.EngineProvenance#RESERVED_KEYS} and its prefixes), and
   * not for the keys whose value names records by id ({@link #RECORD_ID_KEYS}). An id is a link:
   * redacting it while the record it names keeps its id breaks the link, and a derived-source
   * cascade, silently.
   */
  public static boolean redactsMetadataKey(String key) {
    return !com.integrallis.memory.api.provenance.EngineProvenance.RESERVED_KEYS.contains(key)
        && com.integrallis.memory.api.provenance.EngineProvenance.RESERVED_PREFIXES.stream()
            .noneMatch(key::startsWith)
        && !RECORD_ID_KEYS.contains(key);
  }

  /** Counts {@code count} secrets replaced in text that was written (#463). */
  public void countRedacted(int count) {
    if (count > 0) {
      secretsRedacted.addAndGet(count);
    }
  }

  public SecuredMemoryStore(
      MemoryStore store,
      MemoryAccessEvaluator evaluator,
      PiiProtector pii,
      PiiHandling piiHandling) {
    this(store, evaluator, pii, piiHandling, new Attachments());
  }

  /**
   * A secured store whose attachments are {@code attachments}: kept in a document store when they
   * must survive a restart (#222).
   */
  public SecuredMemoryStore(
      MemoryStore store,
      MemoryAccessEvaluator evaluator,
      PiiProtector pii,
      PiiHandling piiHandling,
      Attachments attachments) {
    this.store = Objects.requireNonNull(store, "store");
    this.evaluator = Objects.requireNonNull(evaluator, "evaluator");
    this.pii = Objects.requireNonNull(pii, "pii");
    this.piiHandling = Objects.requireNonNull(piiHandling, "piiHandling");
    this.attachments = Objects.requireNonNull(attachments, "attachments");
    // A caller's citation of a record it may not read is inert (#685), until it may read it.
    store.citationReach(this::citationLive);
  }

  /** The default policy evaluator and pattern-based PII protection, annotating findings. */
  public static SecuredMemoryStore withDefaults(MemoryStore store) {
    return new SecuredMemoryStore(
        store, new PolicyAccessEvaluator(), new RegexPiiProtector(), PiiHandling.ANNOTATE);
  }

  /** Thrown when a principal is refused a targeted operation. */
  public static final class AccessDeniedException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public AccessDeniedException(Principal principal, String what) {
      super("principal " + principal.id() + " may not " + what);
    }
  }

  /**
   * Thrown when a write reaches the secured surface without a write authority (#22).
   *
   * <p>A refusal, not a default: every surface stamps whose authority its writes carry (REST from
   * the request, MCP as the agent's tool, consolidation as itself), so a write arriving without one
   * came from a path nobody accounted for, and guessing an authority for it would make the policy
   * that reads it meaningless.
   */
  public static final class MissingWriteAuthorityException extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;

    public MissingWriteAuthorityException(String recordId) {
      super(
          "memory "
              + recordId
              + " carries no write authority (metadata '"
              + com.integrallis.memory.api.provenance.WriteAuthority.KEY
              + "'); one of "
              + java.util.Arrays.toString(
                  com.integrallis.memory.api.provenance.WriteAuthority.values())
              + " is required");
    }
  }

  /** Thrown when a principal writes into a scope it is attached to read-only (#23). */
  public static final class ReadOnlyAttachmentException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public ReadOnlyAttachmentException(Principal principal, MemoryScope scope) {
      super(
          "principal "
              + principal.id()
              + " is attached read-only to "
              + scope.segmentKey().replace((char) 0x1F, '/')
              + "; writes are refused");
    }
  }

  /** Thrown when a later call asks to widen a read-only attachment to read-write (#23). */
  public static final class AttachmentWideningException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    public AttachmentWideningException(Principal principal, MemoryScope scope) {
      super(
          "principal "
              + principal.id()
              + " is attached read-only to "
              + scope.segmentKey().replace((char) 0x1F, '/')
              + "; an attachment can be narrowed, never widened");
    }
  }

  private final Attachments attachments;

  /** Thrown when a write's scope lacks a component the isolation policy requires (#83). */
  public static final class MissingScopeComponentException extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;

    public MissingScopeComponentException(String recordId, String component) {
      super(
          "memory "
              + recordId
              + " has no "
              + component
              + " in its scope, and the isolation policy requires one");
    }
  }

  private volatile com.integrallis.memory.api.provenance.Validator validator;

  /**
   * Installs a validator (#25) that recall consults before handing memories out; null removes it.
   */
  public void validator(com.integrallis.memory.api.provenance.Validator value) {
    this.validator = value;
  }

  /** The validator in force, if any. */
  public Optional<com.integrallis.memory.api.provenance.Validator> validator() {
    return Optional.ofNullable(validator);
  }

  /**
   * Checks each memory about to be handed out (#25): every outcome is recorded on the memory as a
   * verification under the validator's identity (journalled as VERIFIED with the outcome); a
   * refuted memory is withheld; the rest are handed out carrying their outcome under {@link
   * com.integrallis.memory.api.provenance.Validation#STATUS_KEY}.
   */
  private List<MemoryRecord> validate(List<MemoryRecord> found, Instant now) {
    return validate(found, now, true);
  }

  /**
   * The validator's check on read: a refuted record is withheld and every other carries its
   * outcome. With {@code recordVerification} false the check is pure (review of #596): it withholds
   * exactly as a recall does, but records no verification, so a replay serves what recall would
   * have served without writing.
   */
  private List<MemoryRecord> validate(
      List<MemoryRecord> found, Instant now, boolean recordVerification) {
    var checker = validator;
    if (checker == null) {
      return found;
    }
    var kept = new java.util.ArrayList<MemoryRecord>(found.size());
    for (var record : found) {
      var result = checker.validate(record, now);
      var trust = com.integrallis.memory.api.provenance.Trust.of(record.metadata());
      var at = now.isBefore(record.validity().recordedAt()) ? record.validity().recordedAt() : now;
      if (recordVerification) {
        store.verify(
            record.scope(),
            record.id(),
            new com.integrallis.memory.api.provenance.Verification(
                checker.id(),
                at,
                result.conferred(trust),
                Optional.of(result.outcome() + ": " + result.evidence())));
      }
      if (result.outcome() != com.integrallis.memory.api.provenance.Validation.Outcome.REFUTED) {
        kept.add(
            record.withMetadata(
                com.integrallis.memory.api.provenance.Validation.STATUS_KEY,
                result.outcome().name()));
      }
    }
    return kept;
  }

  private volatile com.integrallis.memory.api.security.IsolationPolicy isolation =
      com.integrallis.memory.api.security.IsolationPolicy.open();

  /** Installs the isolation policy (#83): required scope components, agent privacy, grants. */
  public void isolation(com.integrallis.memory.api.security.IsolationPolicy policy) {
    this.isolation = Objects.requireNonNull(policy, "policy");
  }

  /** The isolation policy in force. */
  public com.integrallis.memory.api.security.IsolationPolicy isolation() {
    return isolation;
  }

  /**
   * Refuses, on a caller's write, provenance only the engine stamps ({@link
   * com.integrallis.memory.api.provenance.EngineProvenance}): a system authority (CONSOLIDATION)
   * and any reserved key ({@code supersededBy}, {@code supersedes}, {@code proposal}, {@code
   * wm.sourceTurns}, {@code dreaming.*}). Every user-facing surface writes through this store's
   * caller paths ({@link #admit}, {@link #supersede}, {@link #admissible}); the engine's own writes
   * (dreaming acceptance, consolidation's summaries) use {@link #admitDerived} and {@link
   * #supersedeDerived}. The same line as #454's admission view: a caller's write is checked as the
   * caller's, the system's is the system's.
   *
   * @throws IllegalArgumentException naming the authority or key
   */
  private static void requireCallerProvenance(MemoryRecord candidate) {
    var authority = com.integrallis.memory.api.provenance.WriteAuthority.of(candidate.metadata());
    if (authority
        .filter(com.integrallis.memory.api.provenance.EngineProvenance::isSystemAuthority)
        .isPresent()) {
      throw new IllegalArgumentException(
          "memory "
              + candidate.id()
              + " states authority "
              + authority.get()
              + ", which only the engine stamps on its own writes");
    }
    com.integrallis.memory.api.provenance.EngineProvenance.reservedKeyIn(candidate.metadata())
        .ifPresent(
            key -> {
              throw new IllegalArgumentException(
                  "memory " + candidate.id() + " sets " + key + ", a key only the engine writes");
            });
  }

  /**
   * {@code candidate} stamped with who it is attributed to and who wrote it (#460, {@link
   * com.integrallis.memory.api.provenance.Authorship}), the one place every write is: a caller's
   * write is the principal's (it may state none of the keys, {@link #requireCallerProvenance}); an
   * engine derivation is its job's, consolidation's or, for a dreaming proposal's acceptance,
   * dreaming's, written for the principal, unless the engine already attributed it.
   */
  private static MemoryRecord authored(
      Principal principal, MemoryRecord candidate, boolean engine) {
    if (!engine) {
      return com.integrallis.memory.api.provenance.Authorship.stamped(
          candidate, com.integrallis.memory.api.provenance.Authorship.of(principal));
    }
    if (com.integrallis.memory.api.provenance.Authorship.authorOf(candidate.metadata())
        .isPresent()) {
      return candidate;
    }
    var job =
        candidate
                .metadata()
                .containsKey(com.integrallis.memory.core.dreaming.ProposedGeneration.PROPOSAL_KEY)
            ? com.integrallis.memory.api.provenance.Authorship.DREAMING
            : com.integrallis.memory.api.provenance.Authorship.CONSOLIDATION;
    return com.integrallis.memory.api.provenance.Authorship.stamped(
        candidate, com.integrallis.memory.api.provenance.Authorship.engine(job, principal));
  }

  /**
   * Whether {@code principal} holds {@code permission} on {@code record} under the access
   * evaluator. Answers only; writes nothing, journals nothing. Acceptance asks it of every record a
   * proposal would write or close before writing any (#29), so a proposal is refused whole rather
   * than applied in part.
   */
  public boolean permits(Principal principal, MemoryRecord record, Permission permission) {
    return evaluator.permits(principal, record, permission);
  }

  /** Refuses a write whose scope lacks a component the policy requires (#83). */
  private void requireComponents(MemoryRecord candidate) {
    requireComponents(candidate.scope(), candidate.id());
  }

  /**
   * The relations of the claims in {@code scope} that {@code principal} may read ({@link
   * #mayRead}), most frequent first: the vocabulary a caller's fact extraction is offered. Another
   * agent's private claims, or claims above the caller's clearance, contribute no relation.
   */
  public List<String> knownPredicates(Principal principal, MemoryScope scope, int limit) {
    requireTenant(principal, scope);
    var policy = isolation;
    var isolatedAgent =
        policy.agentPrivate()
            && principal.type() == com.integrallis.memory.api.security.PrincipalType.AGENT;
    // Another agent's claims are left out by their owner, unread; a read claim must pass mayRead.
    var vocabulary =
        store.knownPredicates(
            scope,
            limit,
            owner ->
                !isolatedAgent
                    || owner.isEmpty()
                    || owner.equals(principal.id())
                    || policy.grantFor(principal.id(), owner).isPresent(),
            record -> mayRead(principal, record));
    if (isolatedAgent) {
      // A filtering path journals what it withheld (#83), as the review queue and a forget's dry
      // run do.
      journalWithheld(
          principal, scope, "the known predicates of " + scope.segmentKey(), vocabulary.withheld());
    }
    return vocabulary.predicates();
  }

  /**
   * Whether {@code principal} may read {@code record} at all: the evaluator's READ check
   * (visibility, grants, clearance) and agent isolation. The one predicate every read that builds
   * from records uses before it restates them: recall, the claim walk inside it, and the REST walk
   * route (PR #451 final check), so a claim above the caller's clearance contributes nothing to any
   * of them.
   */
  public boolean mayRead(Principal principal, MemoryRecord record) {
    return evaluator.permits(principal, record, Permission.READ)
        && visibleUnderIsolation(principal, record);
  }

  /**
   * Whether agent isolation would let {@code principal} see {@code record} at all: its own or an
   * unowned record, or one whose owner granted it. A grant's cap is not counted here; this answers
   * "may this record reach the caller", which is what the difficulty gate must restrict itself to
   * (PR #451 review), and {@link #isolate} still enforces the cap on what is served.
   */
  private boolean visibleUnderIsolation(Principal principal, MemoryRecord record) {
    var policy = isolation;
    if (!policy.agentPrivate()
        || principal.type() != com.integrallis.memory.api.security.PrincipalType.AGENT) {
      return true;
    }
    var owner = record.scope().agentId().orElse(null);
    if (owner == null) {
      return restatedForeignAgent(principal, record).isEmpty();
    }
    return owner.equals(principal.id()) || policy.grantFor(principal.id(), owner).isPresent();
  }

  /**
   * The grant-cap rule of a secured recall (#83, PR #451): an isolated agent is served its own and
   * unowned records, and a granted owner's records up to the grant's cap, counted in {@code used}.
   * The recall's admit spends one count; the #478 deepening asks a fresh one (review of #487).
   */
  private java.util.function.Predicate<MemoryRecord> grantCaps(
      Principal principal, java.util.Map<String, Integer> used) {
    var policy = isolation;
    return record -> {
      var owner = record.scope().agentId().orElse(null);
      if (!policy.agentPrivate()
          || principal.type() != com.integrallis.memory.api.security.PrincipalType.AGENT
          || owner == null
          || owner.equals(principal.id())) {
        return true;
      }
      var grant = policy.grantFor(principal.id(), owner);
      if (grant.isEmpty()) {
        return false;
      }
      var count = used.getOrDefault(owner, 0);
      if (count >= grant.get().cap()) {
        return false;
      }
      used.put(owner, count + 1);
      return true;
    };
  }

  /**
   * The first agent other than {@code principal} whose record {@code record} restates, when {@code
   * record} is one of the engine's own derivations and names no agent itself (#480). A summary,
   * arc, global or trunk derived while agent privacy was off sits in the segment's scope, names no
   * agent, and may restate several agents' records; read as "the user's own memory" it would hand
   * one agent another's content once privacy is switched on. So under agent privacy such a record
   * is read as owned by every agent its derivation trail reaches, through derived intermediates (a
   * global's arcs, an arc's sections), and an agent reads it only when that is no agent but itself.
   * A grant does not open it: a grant's cap counts records, and one summary can restate any number.
   *
   * <p>Only the engine's derivations are followed (review of #487): a record and each intermediate
   * must carry the {@code CONSOLIDATION} authority, which no caller may state ({@link
   * com.integrallis.memory.api.provenance.EngineProvenance}). A caller's {@code derivedFrom} is
   * never walked, so citing another agent's id neither hides the citing note (which would tell the
   * caller the id exists and is another agent's) nor hides a user's note from other agents. A claim
   * walk's narration carries no authority and is left alone. A derivation written since the
   * re-review of #487 carries the agents it restates ({@code RESTATES_AGENTS}, stamped by {@link
   * #withRestatedAgents}) and is never walked; a legacy one is walked once per record version and
   * remembered ({@link #restatedOwners}), and a trail longer than {@link #derivationWalkLimit()}
   * records is treated as restating an unknown agent, so it is hidden from every agent rather than
   * walked without bound.
   */
  private java.util.Optional<String> restatedForeignAgent(
      Principal principal, MemoryRecord record) {
    if (record.scope().agentId().isPresent() || !engineDerivation(record)) {
      return java.util.Optional.empty();
    }
    for (var owner : restatedOwners(record)) {
      if (!owner.equals(principal.id())) {
        return java.util.Optional.of(owner);
      }
    }
    return java.util.Optional.empty();
  }

  /**
   * How many records one legacy derivation trail may visit before it is treated as restating an
   * unknown agent (#480). Far above a segment's size: fact extraction writes about 20,000 records a
   * segment, and a stamped derivation is never walked at all.
   */
  private volatile int derivationWalkLimit = 1_000_000;

  /** The legacy walk's cap; package-private, for the boundary test. */
  int derivationWalkLimit() {
    return derivationWalkLimit;
  }

  /** Sets the legacy walk's cap; package-private, for the boundary test. */
  void derivationWalkLimit(int limit) {
    this.derivationWalkLimit = limit;
  }

  /** The owner reported for a trail too long to walk: no agent's id, so no agent reads it. */
  private static final String UNKNOWN_OWNER = "(a derivation trail too long to walk)";

  /** Whether {@code record} is one of the engine's derivations: CONSOLIDATION, with sources. */
  private static boolean engineDerivation(MemoryRecord record) {
    return com.integrallis.memory.api.provenance.WriteAuthority.of(record.metadata())
            .filter(com.integrallis.memory.api.provenance.EngineProvenance::isSystemAuthority)
            .isPresent()
        && !com.integrallis.memory.api.model.Derivation.sourceIdsOf(record).isEmpty();
  }

  /**
   * The agents whose records {@code record}'s engine derivation trail reaches, remembered per
   * segment, id and content hash: a stored version never changes its sources, and a source's scope
   * never changes. Bounded at 4096 entries, least recently used first out.
   */
  private final java.util.Map<String, java.util.Set<String>> restatedOwnersCache =
      java.util.Collections.synchronizedMap(
          new java.util.LinkedHashMap<String, java.util.Set<String>>(256, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(
                java.util.Map.Entry<String, java.util.Set<String>> eldest) {
              return size() > 4096;
            }
          });

  /** The agents a stamped engine derivation restates ({@code RESTATES_AGENTS}), if stamped. */
  private static java.util.Optional<java.util.Set<String>> stampedAgents(MemoryRecord record) {
    var stamp =
        record
            .metadata()
            .get(com.integrallis.memory.api.provenance.EngineProvenance.RESTATES_AGENTS);
    if (stamp == null) {
      return java.util.Optional.empty();
    }
    return java.util.Optional.of(
        stamp.isEmpty()
            ? java.util.Set.of()
            : java.util.Set.copyOf(java.util.Arrays.asList(stamp.split(","))));
  }

  /**
   * The agents {@code record}'s sources restate: an owned source's agent, a stamped derivation's
   * stamp (not walked further), and an unstamped engine derivation's own sources, iteratively. Past
   * {@code limit} visited records the answer includes an unknown owner, so no agent reads it.
   */
  private java.util.Set<String> walkRestatedAgents(MemoryRecord record, int limit) {
    var owners = new java.util.TreeSet<String>();
    var pending =
        new java.util.ArrayDeque<String>(
            com.integrallis.memory.api.model.Derivation.sourceIdsOf(record));
    var seen = new java.util.HashSet<String>();
    while (!pending.isEmpty()) {
      var id = pending.poll();
      if (!seen.add(id)) {
        continue;
      }
      if (seen.size() > limit) {
        owners.add(UNKNOWN_OWNER);
        break;
      }
      var source = store.get(record.scope(), id);
      if (source.isEmpty()) {
        continue;
      }
      var owner = source.get().scope().agentId();
      var stamp = stampedAgents(source.get());
      if (owner.isPresent()) {
        owners.add(owner.get());
      } else if (stamp.isPresent() && engineDerivation(source.get())) {
        owners.addAll(stamp.get());
      } else if (engineDerivation(source.get())) {
        pending.addAll(com.integrallis.memory.api.model.Derivation.sourceIdsOf(source.get()));
      }
    }
    return java.util.Collections.unmodifiableSet(owners);
  }

  /**
   * {@code candidate} stamped with the agents it restates, when it is an engine derivation that
   * names no agent (re-review of #487); unchanged otherwise. Its sources are current records, and a
   * source derivation carries its own stamp, so this walks one level, never a whole trail (only an
   * unstamped legacy intermediate is walked through, once, at write time).
   */
  private MemoryRecord withRestatedAgents(MemoryRecord candidate) {
    if (candidate.scope().agentId().isPresent() || !engineDerivation(candidate)) {
      return candidate;
    }
    var owners = walkRestatedAgents(candidate, Integer.MAX_VALUE);
    return candidate.withMetadata(
        com.integrallis.memory.api.provenance.EngineProvenance.RESTATES_AGENTS,
        String.join(",", owners));
  }

  /**
   * The agents whose records {@code record} restates when it is one of the engine's derivations
   * that names no agent (#488): a summary, arc, global or trunk in the segment's own scope. Empty
   * for any other record. Under agent privacy the segment's tier reads only records no agent owns,
   * so such a derivation restating an agent was written while privacy was off. A trail too long to
   * walk answers an owner that is no agent's id.
   */
  public java.util.Set<String> restatedAgents(MemoryRecord record) {
    Objects.requireNonNull(record, "record");
    if (record.scope().agentId().isPresent() || !engineDerivation(record)) {
      return java.util.Set.of();
    }
    return restatedOwners(record);
  }

  private java.util.Set<String> restatedOwners(MemoryRecord record) {
    var key =
        record.scope().segmentKey() + "\u0000" + record.id() + "\u0000" + record.contentHash();
    var known = restatedOwnersCache.get(key);
    if (known != null) {
      return known;
    }
    var stamp = stampedAgents(record);
    if (stamp.isPresent()) {
      return stamp.get();
    }
    var result = walkRestatedAgents(record, derivationWalkLimit);
    restatedOwnersCache.put(key, result);
    return result;
  }

  /**
   * Applies agent isolation to a read (#83): for an agent principal, memories another agent wrote
   * are kept only through a grant and at most its cap; every owner whose memories were read through
   * a grant, and every owner whose memories were withheld, is one journal line per read. In a
   * hybrid recall "withheld" means withheld from the result: another agent's records that held one
   * of the first k positions of the fused order, or a granted owner's records refused for the cap,
   * not every unreadable record the recall passed over (PR #451 re-review).
   */
  private List<MemoryRecord> isolate(
      Principal principal, MemoryScope scope, List<MemoryRecord> found, Instant now) {
    return isolate(principal, scope, found, now, java.util.Map.of(), new java.util.HashMap<>());
  }

  /**
   * As {@link #isolate(Principal, MemoryScope, List, Instant)}, with records a claim walk narrated
   * through a grant: they reached the caller inside an unowned narration, not as themselves, so
   * they are counted toward each owner's GRANT_USED line here (PR #451 final check). The audit then
   * does not depend on whether expansion is narrated.
   */
  private List<MemoryRecord> isolate(
      Principal principal,
      MemoryScope scope,
      List<MemoryRecord> found,
      Instant now,
      java.util.Map<String, Integer> narratedThroughGrant,
      java.util.Map<String, Integer> used) {
    var policy = isolation;
    if (!policy.agentPrivate()
        || principal.type() != com.integrallis.memory.api.security.PrincipalType.AGENT) {
      return found;
    }
    var kept = new java.util.ArrayList<MemoryRecord>(found.size());
    var granted = new java.util.LinkedHashMap<String, Integer>();
    var withheld = new java.util.LinkedHashMap<String, Integer>();
    var restated = new java.util.LinkedHashMap<String, Integer>();
    for (var record : found) {
      var owner = record.scope().agentId().orElse(null);
      if (owner == null) {
        var foreign = restatedForeignAgent(principal, record);
        if (foreign.isPresent()) {
          restated.merge(foreign.get(), 1, Integer::sum);
        } else {
          kept.add(record);
        }
        continue;
      }
      if (owner.equals(principal.id())) {
        kept.add(record);
        continue;
      }
      var grant = policy.grantFor(principal.id(), owner);
      if (grant.isPresent() && used.getOrDefault(owner, 0) < grant.get().cap()) {
        kept.add(record);
        granted.merge(owner, 1, Integer::sum);
        used.merge(owner, 1, Integer::sum);
      } else {
        withheld.merge(owner, 1, Integer::sum);
      }
    }
    narratedThroughGrant.forEach(
        (owner, n) -> {
          granted.merge(owner, n, Integer::sum);
          used.merge(owner, n, Integer::sum);
        });
    granted.forEach(
        (owner, n) ->
            store.journalRead(
                scope,
                com.integrallis.memory.api.admission.AdmissionJournal.Outcome.GRANT_USED,
                "agent "
                    + principal.id()
                    + " read "
                    + owner
                    + ": "
                    + n
                    + " of cap "
                    + policy.grantFor(principal.id(), owner).orElseThrow().cap(),
                com.integrallis.memory.api.provenance.WriteAuthority.AGENT,
                now));
    withheld.forEach(
        (owner, n) ->
            store.journalRead(
                scope,
                com.integrallis.memory.api.admission.AdmissionJournal.Outcome.ACCESS_DENIED,
                "agent "
                    + principal.id()
                    + " withheld "
                    + n
                    + " of "
                    + owner
                    + (policy.grantFor(principal.id(), owner).isPresent()
                        ? " (over the grant's cap)"
                        : " (no grant)"),
                com.integrallis.memory.api.provenance.WriteAuthority.AGENT,
                now));
    restated.forEach(
        (owner, n) ->
            store.journalRead(
                scope,
                com.integrallis.memory.api.admission.AdmissionJournal.Outcome.ACCESS_DENIED,
                "agent "
                    + principal.id()
                    + " withheld "
                    + n
                    + " unowned derived restating "
                    + owner,
                com.integrallis.memory.api.provenance.WriteAuthority.AGENT,
                now));
    return kept;
  }

  /**
   * Whether the isolation policy lets {@code principal} reach what {@code owned} belongs to (#83):
   * always, unless agent privacy is on and an agent principal reaches a memory or session another
   * agent owns. Grants are read grants for long-term memories; none lets one agent write, retire or
   * verify another's memory, or read or change another's working memory.
   */
  public boolean ownsOrShared(Principal principal, MemoryScope owned) {
    if (!isolation.agentPrivate()
        || principal.type() != com.integrallis.memory.api.security.PrincipalType.AGENT) {
      return true;
    }
    var owner = owned.agentId();
    return owner.isEmpty() || owner.get().equals(principal.id());
  }

  /**
   * Refuses, with an {@code ACCESS_DENIED} journal line, an agent principal reaching what another
   * agent owns (#83). Public because working memory, promotion, scoped forgets and review items
   * write through the engine rather than this class, and the facade applies the same rule on each.
   */
  public void requireOwnsOrShared(Principal principal, MemoryScope owned, String what) {
    if (!ownsOrShared(principal, owned)) {
      throw denied(
          principal, owned, what + " (owned by agent " + owned.agentId().orElseThrow() + ")");
    }
  }

  /**
   * Refuses a segment-wide operation (erasure, a dreaming run, its proposals) to an agent principal
   * while agent privacy is on (#83): such an operation reads or removes every agent's memories at
   * once, so it is the user's, or a non-agent principal's, to run.
   */
  public void requireNotIsolatedAgent(Principal principal, MemoryScope scope, String what) {
    if (isolation.agentPrivate()
        && principal.type() == com.integrallis.memory.api.security.PrincipalType.AGENT) {
      throw denied(principal, scope, what + " (segment-wide, and agent memories are private)");
    }
  }

  /**
   * Refuses any agent principal, whatever the isolation policy, journalled as every refusal is: for
   * a decision only a person (a user, or an operator the deployment credentialed) may take, such as
   * accepting or reverting a predicate consolidation that re-keys the whole segment (owner decision
   * 2026-12-06, review of #585).
   */
  public void requireNotAgent(Principal principal, MemoryScope scope, String what) {
    if (principal.type() == com.integrallis.memory.api.security.PrincipalType.AGENT) {
      throw denied(
          principal, scope, what + " (a user's or an operator's decision, not an agent's)");
    }
  }

  /**
   * Journals that an agent principal was not shown {@code count} memories another agent owns (#83),
   * for paths that filter rather than refuse: a forget's dry run, the review queue.
   */
  public void journalWithheld(Principal principal, MemoryScope scope, String what, int count) {
    if (count > 0) {
      store.journalRead(
          scope,
          com.integrallis.memory.api.admission.AdmissionJournal.Outcome.ACCESS_DENIED,
          "agent " + principal.id() + " withheld " + count + " from " + what,
          com.integrallis.memory.api.provenance.WriteAuthority.AGENT,
          Instant.now());
    }
  }

  /** Refuses a write into a scope lacking a component the policy requires (#83). */
  public void requireComponents(MemoryScope scope, String what) {
    var policy = isolation;
    if (policy.requireAgent() && scope.agentId().isEmpty()) {
      throw new MissingScopeComponentException(what, "agent");
    }
    if (policy.requireSession() && scope.sessionId().isEmpty()) {
      throw new MissingScopeComponentException(what, "session");
    }
  }

  /** Journals the refusal as {@code ACCESS_DENIED} and answers the exception to throw. */
  private AccessDeniedException denied(Principal principal, MemoryScope scope, String what) {
    store.journalRead(
        scope,
        com.integrallis.memory.api.admission.AdmissionJournal.Outcome.ACCESS_DENIED,
        "agent " + principal.id() + " refused: " + what,
        com.integrallis.memory.api.provenance.WriteAuthority.AGENT,
        Instant.now());
    return new AccessDeniedException(principal, what);
  }

  /** Attaches a principal to a scope in a mode (#23); a read-only attachment cannot be widened. */
  public void attach(
      Principal principal, MemoryScope scope, com.integrallis.memory.api.security.AccessMode mode) {
    requireTenant(principal, scope);
    attachments.attach(principal, scope, mode);
  }

  /** The attachments in force. */
  public Attachments attachments() {
    return attachments;
  }

  /** Refuses a write by a principal attached read-only to the scope (#23). */
  private void requireWritable(Principal principal, MemoryScope scope) {
    if (attachments.modeFor(principal, scope).orElse(null)
        == com.integrallis.memory.api.security.AccessMode.READ_ONLY) {
      throw new ReadOnlyAttachmentException(principal, scope);
    }
  }

  /**
   * The memory, if the principal may read it. A memory it may not read is answered exactly as one
   * that does not exist (owner decision on the #469 review, superseding #83's refusal): a refusal
   * for it and "not found" for a missing id told the caller which ids exist. The refusal is still
   * journalled for operators; agents never read refusal lines (Memory's journal views).
   */
  public Optional<MemoryRecord> get(Principal principal, MemoryScope scope, String id) {
    requireTenant(principal, scope);
    var record = store.get(scope, id);
    // Agent isolation (#83) on the direct read too, or an id would be the way around it. Answered
    // as a missing id (#469 review). The journal line names the record as its other id, and is
    // shown only to those who may read it, so the caller's journal tells nothing either (#614).
    if (record.isPresent()
        && hiddenFrom(principal, scope, record.get(), "read a memory outside its reach")) {
      return Optional.empty();
    }
    return record.map(r -> shownTo(principal, r));
  }

  /**
   * Metadata keys whose value names other records by id, comma-separated where it may name several
   * (#493): version links, derivation and its stale sources, the source a fact was extracted from,
   * the belief a task revert reinstated, a re-key's two ends, and the memory a dreamed pattern note
   * names as recurring, and the survivor a merged copy stands in for and the summary an un-folded
   * episode came out of (#552), and recall's current-version marks (#520). {@link #shownTo} drops
   * from each the ids of stored records the caller may not read. {@code
   * RecordIdKeysConformanceTest} classifies every metadata key constant in the library as one of
   * these or as naming no record.
   */
  public static final java.util.Set<String> RECORD_ID_KEYS =
      java.util.Set.of(
          MemoryStore.SUPERSEDED_BY_KEY,
          MemoryStore.SUPERSEDES_KEY,
          com.integrallis.memory.api.model.Derivation.DERIVED_FROM_KEY,
          com.integrallis.memory.api.model.Derivation.STALE_SOURCE_KEY,
          com.integrallis.memory.api.model.SourceLayer.SOURCE_ID_KEY,
          com.integrallis.memory.core.TaskRevertPlan.REINSTATES_KEY,
          com.integrallis.memory.core.consolidation.PredicateConsolidation.REKEYED_FROM_KEY,
          com.integrallis.memory.core.consolidation.PredicateConsolidation.REKEYED_TO_KEY,
          com.integrallis.memory.core.dreaming.DreamStages.PATTERN_OF_KEY,
          MemoryStore.MERGED_INTO_KEY,
          MemoryStore.UNFOLDED_FROM_KEY,
          MemoryStore.CURRENT_VERSION_KEY,
          MemoryStore.CURRENT_VERSION_OF_KEY,
          MemoryStore.STALE_SOURCE_RETIRED_KEY,
          MemoryStore.STALE_SOURCE_CURRENT_KEY,
          MemoryStore.CURRENT_VERSION_OF_SOURCE_KEY,
          MemoryStore.CURRENT_VERSION_OF_SOURCE_FOR_KEY);

  /**
   * {@code record} as {@code principal} may be shown it (#493): every id under {@link
   * #RECORD_ID_KEYS} that names a stored record the principal may not read ({@link #mayRead}) is
   * left out, and a key left with no id is removed; {@code wm.sourceTurnRefs}, which names other
   * sessions, is never shown (#72). A record another agent may not read is answered as one that
   * does not exist (#469 review), so its id must not reach that agent as a link either. An id
   * naming nothing stored is kept: it tells nothing. The record's content hash is then the hash of
   * what was shown, which a conditional write by the same principal matches ({@link #viewOf}).
   */
  public MemoryRecord shownTo(Principal principal, MemoryRecord record) {
    // Turns of other sessions that restated this memory (#72 review D1): they name another session
    // and its incarnation, which no caller of this record is shown. The engine reads them. The
    // writer a citation was made as (#685) is the engine's too, never a reader's.
    var shown =
        record
            .withoutMetadata(com.integrallis.memory.core.WorkingMemorySessions.SOURCE_TURN_REFS)
            .withoutMetadata(com.integrallis.memory.api.provenance.EngineProvenance.CITED_AS);
    // The writer reads its own citations back as it wrote them (#685): it supplied those ids, so
    // showing them tells it nothing, and redacting only the hidden ones would tell a hidden id from
    // a missing one.
    var writer = writtenBy(principal, record);
    var paired = com.integrallis.memory.api.provenance.EngineProvenance.PAIRED_RECALL_MARKS;
    for (var key : RECORD_ID_KEYS) {
      if (paired.containsKey(key) || paired.containsValue(key)) {
        continue;
      }
      var value = record.metadata().get(key);
      if (value == null
          || value.isBlank()
          || (writer && com.integrallis.memory.api.model.Derivation.CITATION_KEYS.contains(key))) {
        continue;
      }
      var kept = new java.util.ArrayList<String>();
      var dropped = false;
      // Each entry is one whole id: an id may contain any character but ',' (an OKF import yields
      // ids with '='), so it is never split further. A record stored under an id holding ','
      // before such ids were refused is one entry, never its pieces (#696).
      for (var id : store.linkedIds(record.scope(), value)) {
        if (id.isEmpty()) {
          continue;
        }
        if (hidden(principal, record.scope(), id)) {
          dropped = true;
        } else {
          kept.add(id);
        }
      }
      if (dropped) {
        shown =
            kept.isEmpty()
                ? shown.withoutMetadata(key)
                : shown.withMetadata(key, String.join(",", kept));
      }
    }
    for (var pair : paired.entrySet()) {
      shown = shownPairs(principal, record.scope(), shown, pair.getKey(), pair.getValue());
    }
    return shown;
  }

  /**
   * Whether {@code id} names a stored record in {@code scope} that {@code principal} may not read.
   */
  private boolean hidden(Principal principal, MemoryScope scope, String id) {
    var named = store.get(scope, id);
    return named.isPresent() && !mayRead(principal, named.get());
  }

  /**
   * Recall's paired marks (#520) as {@code principal} may be shown them: {@code left} and {@code
   * right} hold comma-separated ids that correspond by position, and a pair is kept only when
   * neither id names a record the caller may not read; otherwise it leaves both keys, so they stay
   * aligned. A key without its partner, keys of unequal length or an empty entry cannot be paired
   * and are both removed.
   */
  private MemoryRecord shownPairs(
      Principal principal, MemoryScope scope, MemoryRecord record, String left, String right) {
    var lefts = record.metadata().get(left);
    var rights = record.metadata().get(right);
    if (lefts == null && rights == null) {
      return record;
    }
    var unpaired = record.withoutMetadata(left).withoutMetadata(right);
    if (lefts == null || rights == null) {
      return unpaired;
    }
    var l = store.linkedIds(scope, lefts);
    var r = store.linkedIds(scope, rights);
    if (l.size() != r.size()) {
      return unpaired;
    }
    var keptLeft = new java.util.ArrayList<String>();
    var keptRight = new java.util.ArrayList<String>();
    for (var i = 0; i < l.size(); i++) {
      var a = l.get(i);
      var b = r.get(i);
      if (a.isEmpty() || b.isEmpty()) {
        return unpaired;
      }
      if (!hidden(principal, scope, a) && !hidden(principal, scope, b)) {
        keptLeft.add(a);
        keptRight.add(b);
      }
    }
    if (keptLeft.isEmpty()) {
      return unpaired;
    }
    if (keptLeft.size() == l.size()) {
      return record;
    }
    return record
        .withMetadata(left, String.join(",", keptLeft))
        .withMetadata(right, String.join(",", keptRight));
  }

  /** Whether {@code record}'s citations were written by {@code principal} (its stamp, #685). */
  private static boolean writtenBy(Principal principal, MemoryRecord record) {
    var stamp =
        record.metadata().get(com.integrallis.memory.api.provenance.EngineProvenance.CITED_AS);
    return stamp != null
        && CitingWriter.decode(stamp)
            .filter(
                writer ->
                    writer.type() == principal.type()
                        && writer.id().equals(principal.id())
                        && writer.tenantId().equals(principal.tenantId()))
            .isPresent();
  }

  /**
   * A caller's write as it is stored (#685, owner decision 2026-12-08): exactly as written, its
   * citations included, and stamped {@link
   * com.integrallis.memory.api.provenance.EngineProvenance#CITED_AS} with the writer whenever it
   * cites anything, so an id nothing holds at write time and stored later by a record the writer
   * may not read is judged against the writer too (review of #693). Admission then answers it
   * exactly as a write citing an id nothing holds (a decision log citing only such records is
   * refused alike, since admission counts a source the writer may not reach as absent), {@link
   * #shownTo} leaves the hidden id out of what anyone who may not read it is shown, and the
   * derived-source cascade does not follow the citation ({@link #citationLive}).
   */
  private MemoryRecord citedAs(Principal principal, MemoryRecord candidate) {
    return com.integrallis.memory.api.model.Derivation.sourceIdsOf(candidate).isEmpty()
        ? candidate
        : candidate.withMetadata(
            com.integrallis.memory.api.provenance.EngineProvenance.CITED_AS,
            CitingWriter.encode(principal));
  }

  /**
   * The cascade's rule (#685): a caller's record, stamped with its writer, follows a citation only
   * of a record that writer may read now, by the isolation policy and grants in force, whether or
   * not the record existed when the citation was written; so a citation becomes live once the
   * writer is granted the record. A record with no stamp (the engine's own, or one written before
   * #685) follows every citation. A stamp that does not decode follows nothing.
   */
  private boolean citationLive(MemoryRecord citing, MemoryRecord cited) {
    var writer =
        citing.metadata().get(com.integrallis.memory.api.provenance.EngineProvenance.CITED_AS);
    if (writer == null) {
      return true;
    }
    return CitingWriter.decode(writer).map(p -> mayRead(p, cited)).orElse(false);
  }

  /** {@link #shownTo} over a list, keeping its order. */
  private List<MemoryRecord> shownTo(Principal principal, List<MemoryRecord> records) {
    return records.stream().map(record -> shownTo(principal, record)).toList();
  }

  /**
   * The recalled records {@code principal} may read. Those withheld because the caller's clearance
   * is below their sensitivity are counted for operators only (#462, owner decision 2026-12-02):
   * the caller sees no hint of them, {@link #recallWithheldByClearance()} adds the count, and one
   * {@code ACCESS_DENIED} journal line names the caller and the count, never a record id or its
   * content.
   */
  private List<MemoryRecord> readable(
      Principal principal, MemoryScope scope, List<MemoryRecord> found, Instant now) {
    var kept = new java.util.ArrayList<MemoryRecord>(found.size());
    var withheld = 0;
    var highest = principal.clearance();
    for (var record : found) {
      if (evaluator.permits(principal, record, Permission.READ)) {
        kept.add(record);
      } else if (!principal.clearance().admits(record.access().sensitivity())) {
        withheld++;
        if (record.access().sensitivity().ordinal() > highest.ordinal()) {
          highest = record.access().sensitivity();
        }
      }
    }
    if (withheld > 0) {
      withheldByClearance.addAndGet(withheld);
      store.journalRead(
          scope,
          com.integrallis.memory.api.admission.AdmissionJournal.Outcome.ACCESS_DENIED,
          WITHHELD_BY_CLEARANCE
              + " caller="
              + principal.type().name().toLowerCase(java.util.Locale.ROOT)
              + ":"
              + principal.id()
              + " count="
              + withheld
              + " level="
              + highest
              + " clearance="
              + principal.clearance(),
          principal.type() == com.integrallis.memory.api.security.PrincipalType.AGENT
              ? com.integrallis.memory.api.provenance.WriteAuthority.AGENT
              : null,
          now);
    }
    return kept;
  }

  /**
   * Records withheld from recalls since start because the caller's clearance was below their
   * sensitivity (#462): an operator's count, never shown to the caller.
   */
  public long recallWithheldByClearance() {
    return withheldByClearance.get();
  }

  /**
   * Whether {@code record} is outside what {@code principal} may read, by the evaluator or by agent
   * isolation. A write naming such a record answers as for a missing id (#469 review), so a refusal
   * cannot tell the caller which ids exist; the refusal is journalled here, for operators.
   */
  private boolean hiddenFrom(
      Principal principal, MemoryScope scope, MemoryRecord record, String what) {
    if (evaluator.permits(principal, record, Permission.READ)
        && !isolate(principal, scope, List.of(record), Instant.now()).isEmpty()) {
      return false;
    }
    journalRefusedRead(principal, scope, record.id(), what);
    return true;
  }

  /**
   * Journals a read answered as "not found" because it was refused, naming the refused record as
   * the line's other record (#614). A journal view shows the line only to those who may read that
   * record ({@code Memory#journal}), so the refused caller's own view grows by nothing, exactly as
   * for an id nothing holds: one request naming many ids (a replay, #596) cannot sort them into
   * hidden and absent by counting journal lines.
   */
  private void journalRefusedRead(
      Principal principal, MemoryScope scope, String recordId, String what) {
    store.journalRead(
        scope,
        com.integrallis.memory.api.admission.AdmissionJournal.Outcome.ACCESS_DENIED,
        recordId,
        principal.type().name().toLowerCase(java.util.Locale.ROOT)
            + " "
            + principal.id()
            + " refused: "
            + what,
        principal.type() == com.integrallis.memory.api.security.PrincipalType.AGENT
            ? com.integrallis.memory.api.provenance.WriteAuthority.AGENT
            : com.integrallis.memory.api.provenance.WriteAuthority.HUMAN,
        Instant.now());
  }

  /** Semantic recall, filtered to what the principal may read. */
  public List<MemoryRecord> recall(
      Principal principal,
      MemoryScope scope,
      float[] query,
      int k,
      MemoryFilter filter,
      Instant now) {
    requireTenant(principal, scope);
    var found =
        new java.util.ArrayList<>(
            readable(principal, scope, store.recall(scope, query, k, filter, now), now));
    var versions = currentVersions(principal, found, now, filter.knownAt());
    found.addAll(versions.appended());
    return shownTo(
        principal, marked(validate(isolate(principal, scope, found, now), now), versions));
  }

  /**
   * What a recall appends under {@link MemoryStore#appendCurrentVersion} (#520): the current
   * records not already served, in the order found, and for each served record what it found: each
   * current record with the retired source it was found through, none for the record's own chain.
   */
  private record CurrentVersions(
      List<MemoryRecord> appended, java.util.Map<String, List<MemoryStore.CurrentVersion>> found) {
    static final CurrentVersions NONE = new CurrentVersions(List.of(), java.util.Map.of());
  }

  /**
   * The current versions of the records a recall is about to serve (#520), found by {@link
   * MemoryStore#currentVersionsOf} through records {@code principal} may read ({@link #mayRead}),
   * so a chain through or ending at a record the caller may not read brings nothing and names
   * nothing, and one recorded after the recall's known-at instant is not served by it. The records
   * appended still pass {@link #isolate} (a grant's cap) and {@link #validate} with the ranked
   * ones, after them. Nothing when the switch is off.
   */
  private CurrentVersions currentVersions(
      Principal principal,
      List<MemoryRecord> served,
      Instant now,
      java.util.Optional<Instant> knownAt) {
    if (!store.appendCurrentVersion()) {
      return CurrentVersions.NONE;
    }
    var servedIds = new java.util.HashSet<String>();
    served.forEach(record -> servedIds.add(record.id()));
    var appended = new java.util.LinkedHashMap<String, MemoryRecord>();
    var found = new java.util.LinkedHashMap<String, List<MemoryStore.CurrentVersion>>();
    for (var record : served) {
      var versions =
          store.currentVersionsOf(record, candidate -> mayRead(principal, candidate), now, knownAt);
      if (versions.isEmpty()) {
        continue;
      }
      found.put(record.id(), versions);
      for (var version : versions) {
        if (!servedIds.contains(version.head().id())) {
          appended.putIfAbsent(version.head().id(), version.head());
        }
      }
    }
    return new CurrentVersions(List.copyOf(appended.values()), found);
  }

  /**
   * The served records with recall's #520 marks, each case in its own words:
   *
   * <ul>
   *   <li>a served historical record names the served current records it was replaced by ({@link
   *       MemoryStore#CURRENT_VERSION_KEY}), and each such appended record names the historical
   *       records it is the current version of ({@link MemoryStore#CURRENT_VERSION_OF_KEY});
   *   <li>a served derived record marked {@code staleSource}, itself current, names each retired
   *       source ({@link MemoryStore#STALE_SOURCE_RETIRED_KEY}) and, at the same position, its
   *       served current version ({@link MemoryStore#STALE_SOURCE_CURRENT_KEY}); each such appended
   *       record names the source ({@link MemoryStore#CURRENT_VERSION_OF_SOURCE_KEY}) and, at the
   *       same position, the derived record ({@link
   *       MemoryStore#CURRENT_VERSION_OF_SOURCE_FOR_KEY}): it is a version of the source, not of
   *       the derived record. A pair is two keys, since an id may contain any character but ','.
   * </ul>
   *
   * An appended record that stands for nothing served (the validator refuted the record it was
   * found for) is left out. A current record that ranked on its own keeps its place and carries no
   * mark; the record it was found for still names it.
   */
  private static List<MemoryRecord> marked(List<MemoryRecord> served, CurrentVersions versions) {
    if (versions.found().isEmpty()) {
      return served;
    }
    var servedIds = new java.util.HashSet<String>();
    served.forEach(record -> servedIds.add(record.id()));
    var appendedIds = new java.util.HashSet<String>();
    versions.appended().forEach(record -> appendedIds.add(record.id()));
    // For each served current record, what it stands for, in each case's words.
    var versionOf = new java.util.LinkedHashMap<String, List<String>>();
    var versionOfSource = new java.util.LinkedHashMap<String, List<String[]>>();
    versions
        .found()
        .forEach(
            (by, found) -> {
              if (!servedIds.contains(by)) {
                return;
              }
              for (var version : found) {
                var head = version.head().id();
                if (!servedIds.contains(head)) {
                  continue;
                }
                if (version.retiredSource().isEmpty()) {
                  versionOf.computeIfAbsent(head, id -> new java.util.ArrayList<>()).add(by);
                } else {
                  versionOfSource
                      .computeIfAbsent(head, id -> new java.util.ArrayList<>())
                      .add(new String[] {version.retiredSource().get(), by});
                }
              }
            });
    var out = new java.util.ArrayList<MemoryRecord>(served.size());
    for (var record : served) {
      var shown = record;
      if (appendedIds.contains(record.id())) {
        var of = versionOf.get(record.id());
        var ofSource = versionOfSource.get(record.id());
        if (of == null && ofSource == null) {
          continue;
        }
        if (of != null) {
          shown = shown.withMetadata(MemoryStore.CURRENT_VERSION_OF_KEY, String.join(",", of));
        }
        if (ofSource != null) {
          shown =
              withPairs(
                  shown,
                  MemoryStore.CURRENT_VERSION_OF_SOURCE_KEY,
                  MemoryStore.CURRENT_VERSION_OF_SOURCE_FOR_KEY,
                  ofSource);
        }
        out.add(shown);
        continue;
      }
      var heads = new java.util.ArrayList<String>();
      var sources = new java.util.ArrayList<String[]>();
      for (var version : versions.found().getOrDefault(record.id(), List.of())) {
        var head = version.head().id();
        if (!servedIds.contains(head)) {
          continue;
        }
        if (version.retiredSource().isEmpty()) {
          heads.add(head);
        } else {
          sources.add(new String[] {version.retiredSource().get(), head});
        }
      }
      if (!heads.isEmpty()) {
        shown = shown.withMetadata(MemoryStore.CURRENT_VERSION_KEY, String.join(",", heads));
      }
      if (!sources.isEmpty()) {
        shown =
            withPairs(
                shown,
                MemoryStore.STALE_SOURCE_RETIRED_KEY,
                MemoryStore.STALE_SOURCE_CURRENT_KEY,
                sources);
      }
      out.add(shown);
    }
    return out;
  }

  /**
   * {@code record} with each pair's first id under {@code left} and its second, by position, under
   * {@code right}.
   */
  private static MemoryRecord withPairs(
      MemoryRecord record, String left, String right, List<String[]> pairs) {
    var lefts = new java.util.ArrayList<String>(pairs.size());
    var rights = new java.util.ArrayList<String>(pairs.size());
    for (var pair : pairs) {
      lefts.add(pair[0]);
      rights.add(pair[1]);
    }
    return record
        .withMetadata(left, String.join(",", lefts))
        .withMetadata(right, String.join(",", rights));
  }

  /**
   * Primary-first backfill over host-authorized partitions in encounter order. The host binds a
   * caller for every named partition; tenant checks run for the whole selection before any read.
   * Each queried partition applies candidate filtering, clearance, validation and agent isolation
   * before deciding whether supplementary results are needed. A single graph walk then joins
   * accessible claims across the selection, retaining each source partition. Only the primary
   * partition writes access times back.
   *
   * <p>Scores are not compared across partitions. Current versions appended to historical results
   * remain attached without consuming ranked slots. Additional graph evidence is narrated only when
   * it belongs to one source segment; otherwise its individually scoped records follow the ranked
   * results. Record identity includes its segment.
   */
  public List<MemoryRecord> recall(
      java.util.SequencedMap<MemoryScope, Principal> callers,
      String queryText,
      float[] query,
      int k,
      MemoryFilter filter,
      Instant now,
      boolean touch) {
    var selected = new java.util.LinkedHashMap<>(callers);
    if (selected.isEmpty() || k < 1)
      throw new IllegalArgumentException("recall needs a partition and a positive limit");
    var primary = Objects.requireNonNull(selected.firstEntry().getKey());
    selected.forEach(
        (scope, who) -> {
          requireTenant(Objects.requireNonNull(who), Objects.requireNonNull(scope));
          if (!primary.tenantId().equals(scope.tenantId()))
            throw new IllegalArgumentException(
                "multi-partition recall must stay within one tenant");
        });
    if (selected.size() == 1)
      return recall(selected.get(primary), primary, queryText, query, k, filter, now, touch);
    var runs = new java.util.LinkedHashMap<String, RecallRun>();
    var access = new java.util.LinkedHashMap<MemoryScope, MemoryStore.RecallAccess>();
    // A grant belongs to a reader/owner pair, not a partition. Share the admission and
    // final-serving budgets across every bound scope, including subsequent graph expansion.
    var admitted = new java.util.HashMap<String, java.util.Map<String, Integer>>();
    var served = new java.util.HashMap<String, java.util.Map<String, Integer>>();
    selected.forEach(
        (scope, who) -> {
          if (runs.containsKey(scope.segmentKey()))
            throw new IllegalArgumentException(
                "each partition must have exactly one caller binding");
          var run =
              beginRecall(
                  who,
                  scope,
                  null,
                  admitted.computeIfAbsent(who.id(), ignored -> new java.util.HashMap<>()),
                  served.computeIfAbsent(who.id(), ignored -> new java.util.HashMap<>()));
          runs.put(scope.segmentKey(), run);
          access.put(scope, run.access());
        });
    var ranked = new java.util.ArrayList<MemoryRecord>();
    var appended = new java.util.ArrayList<MemoryRecord>();
    var seen = new java.util.HashSet<RecalledId>();
    for (var entry : selected.entrySet()) {
      if (ranked.size() >= k) break;
      var run = runs.get(entry.getKey().segmentKey());
      var candidates =
          store.recallRanked(
              entry.getKey(),
              queryText,
              query,
              k,
              filter,
              now,
              touch && entry.getKey().equals(primary),
              run.access());
      var partial = finishRecall(run, candidates, filter, now, now, true);
      for (var record : partial) {
        if (store.appendCurrentVersion()
            && com.integrallis.memory.core.packing.ContextAssembler.appendedCurrentVersion(record))
          appended.add(record);
        else if (ranked.size() < k && seen.add(recalledId(record))) ranked.add(record);
      }
      // These decisions have already been journalled. Keep the access object's grant counters,
      // but do not report the same withheld records a second time after graph expansion.
      run.withheld().clear();
      run.withheldByClearance().clear();
      run.walked().clear();
    }
    var expanded = store.expandClaims(access, queryText, ranked, k, filter, now);
    var finished = new java.util.LinkedHashMap<RecalledId, MemoryRecord>();
    ranked.forEach(record -> finished.put(recalledId(record), record));
    for (var entry : runs.entrySet()) {
      var fresh =
          expanded.stream()
              .filter(record -> !seen.contains(recalledId(record)))
              .filter(record -> record.scope().segmentKey().equals(entry.getKey()))
              .toList();
      for (var record : finishRecall(entry.getValue(), fresh, filter, now, now, true))
        finished.putIfAbsent(recalledId(record), record);
    }
    var result = new java.util.ArrayList<MemoryRecord>();
    var returned = new java.util.HashSet<RecalledId>();
    for (var record : expanded) {
      var shown = finished.remove(recalledId(record));
      if (shown != null && returned.add(recalledId(shown))) result.add(shown);
    }
    for (var record : finished.values()) if (returned.add(recalledId(record))) result.add(record);
    for (var record : appended) {
      var keptSource =
          com.integrallis.memory.core.packing.ContextAssembler.appendedFor(record).stream()
              .anyMatch(id -> seen.contains(new RecalledId(record.scope().segmentKey(), id)));
      if (keptSource && returned.add(recalledId(record))) result.add(record);
    }
    return List.copyOf(result);
  }

  private record RecalledId(String segment, String id) {}

  private static RecalledId recalledId(MemoryRecord record) {
    return new RecalledId(record.scope().segmentKey(), record.id());
  }

  /** Hybrid recall, filtered to what the principal may read. */
  public List<MemoryRecord> recall(
      Principal principal,
      MemoryScope scope,
      String queryText,
      float[] query,
      int k,
      MemoryFilter filter,
      Instant now) {
    return recall(principal, scope, queryText, query, k, filter, now, true);
  }

  /**
   * Hybrid recall, filtered to what the principal may read, with the access-time write-back chosen
   * by the caller (#128): with {@code touch} false the store records no access. Validation on read
   * and the isolation journal lines are unaffected; they are the policy's, not the recall's.
   */
  public List<MemoryRecord> recall(
      Principal principal,
      MemoryScope scope,
      String queryText,
      float[] query,
      int k,
      MemoryFilter filter,
      Instant now,
      boolean touch) {
    return recall(principal, scope, queryText, query, k, filter, now, touch, null);
  }

  /**
   * As {@link #recall(Principal, MemoryScope, String, float[], int, MemoryFilter, Instant,
   * boolean)}, recording in {@code trace} (#519) why each candidate not served was left out: by the
   * store's stages, and here a record isolation or the evaluator withholds is counted as unreadable
   * and one the validator refutes is a {@code CONFLICT}. Records served are marked so.
   *
   * @param trace where the manifest's exclusions are recorded, or null for none
   */
  public List<MemoryRecord> recall(
      Principal principal,
      MemoryScope scope,
      String queryText,
      float[] query,
      int k,
      MemoryFilter filter,
      Instant now,
      boolean touch,
      com.integrallis.memory.core.RecallTrace trace) {
    return recall(principal, scope, queryText, query, k, filter, now, touch, trace, now, true);
  }

  /**
   * As {@link #recall(Principal, MemoryScope, String, float[], int, MemoryFilter, Instant, boolean,
   * RecallTrace)}, scored at {@code now} but writing every journal line at {@code journalAt}, and
   * recording the validator's verifications only when {@code recordVerifications} is set (review of
   * #596). A replay of a recorded recall scores at the recorded instant, dates what it journals
   * when it actually ran, and runs the validator as a pure check: it withholds what the validator
   * refutes, exactly as a recall does, but records no verification. With {@code touch} and {@code
   * recordVerifications} false, a recall writes nothing but journal lines dated {@code journalAt}.
   *
   * @param journalAt the instant every journal line this recall writes is dated
   * @param recordVerifications whether the installed validator's check on each record served is
   *     recorded as a verification; the check withholds refuted records either way
   */
  public List<MemoryRecord> recall(
      Principal principal,
      MemoryScope scope,
      String queryText,
      float[] query,
      int k,
      MemoryFilter filter,
      Instant now,
      boolean touch,
      com.integrallis.memory.core.RecallTrace trace,
      Instant journalAt,
      boolean recordVerifications) {
    Objects.requireNonNull(journalAt, "journalAt");
    var run = beginRecall(principal, scope, trace);
    return finishRecall(
        run,
        store.recall(scope, queryText, query, k, filter, now, touch, run.access()),
        filter,
        now,
        journalAt,
        recordVerifications);
  }

  private record RecallRun(
      Principal principal,
      MemoryScope scope,
      MemoryStore.RecallAccess access,
      java.util.LinkedHashMap<String, MemoryRecord> withheld,
      java.util.LinkedHashMap<String, MemoryRecord> withheldByClearance,
      java.util.LinkedHashMap<String, MemoryRecord> walked,
      java.util.Map<String, Integer> served,
      com.integrallis.memory.core.RecallTrace trace) {}

  private RecallRun beginRecall(
      Principal principal, MemoryScope scope, com.integrallis.memory.core.RecallTrace trace) {
    return beginRecall(
        principal, scope, trace, new java.util.HashMap<>(), new java.util.HashMap<>());
  }

  private RecallRun beginRecall(
      Principal principal,
      MemoryScope scope,
      com.integrallis.memory.core.RecallTrace trace,
      java.util.Map<String, Integer> granted,
      java.util.Map<String, Integer> served) {
    requireTenant(principal, scope);
    // What the caller may be served, enforced inside recall (PR #451 reviews): a record it may not
    // read takes no part in ranking, the reranker, the gate or the claim walk, and a granted
    // owner's records beyond the grant's cap take no place and are not touched. What isolation
    // withheld from the result is remembered and handed to isolate() after the served records, so
    // the read journals it; isolate() drops those again, so they never reach the caller. A record
    // the evaluator denies is never handed to isolate(), which would keep an unowned one; one
    // withheld for the caller's clearance is handed to readable(), which counts it for operators
    // (#462) and drops it.
    var withheld = new java.util.LinkedHashMap<String, MemoryRecord>();
    var withheldByClearance = new java.util.LinkedHashMap<String, MemoryRecord>();
    var walked = new java.util.LinkedHashMap<String, MemoryRecord>();
    var access =
        new MemoryStore.RecallAccess() {
          @Override
          public boolean readable(MemoryRecord record) {
            return mayRead(principal, record);
          }

          @Override
          public boolean admit(MemoryRecord record) {
            return grantCaps(principal, granted).test(record);
          }

          @Override
          public java.util.function.Predicate<MemoryRecord> admitter() {
            // Simulate the remaining budget without spending it. Earlier partitions may
            // already have consumed some of this same reader's grant.
            return grantCaps(principal, new java.util.HashMap<>(granted));
          }

          @Override
          public MemoryFilter narrow(MemoryFilter filter) {
            var policy = isolation;
            if (!policy.agentPrivate()
                || principal.type() != com.integrallis.memory.api.security.PrincipalType.AGENT) {
              return filter;
            }
            // The agent owners this agent may be served: none (""), itself, and every owner that
            // granted it reads (#478). Legacy unowned summaries (#480) pass here and are still
            // checked by readable.
            var owners = new java.util.LinkedHashSet<String>();
            owners.add("");
            owners.add(principal.id());
            policy.grants().stream()
                .filter(grant -> grant.reader().equals(principal.id()))
                .forEach(grant -> owners.add(grant.owner()));
            return filter.ownedByAnyOf(owners);
          }

          @Override
          public void withheld(MemoryRecord record) {
            if (evaluator.permits(principal, record, Permission.READ)) {
              withheld.putIfAbsent(record.id(), record);
            } else if (!principal.clearance().admits(record.access().sensitivity())) {
              withheldByClearance.putIfAbsent(record.id(), record);
            }
          }

          @Override
          public void walked(MemoryRecord record) {
            walked.putIfAbsent(record.id(), record);
          }

          @Override
          public com.integrallis.memory.core.RecallTrace trace() {
            return trace;
          }
        };
    return new RecallRun(
        principal, scope, access, withheld, withheldByClearance, walked, served, trace);
  }

  private List<MemoryRecord> finishRecall(
      RecallRun run,
      List<MemoryRecord> results,
      MemoryFilter filter,
      Instant now,
      Instant journalAt,
      boolean recordVerifications) {
    var principal = run.principal();
    var scope = run.scope();
    var withheld = run.withheld();
    var withheldByClearance = run.withheldByClearance();
    var walked = run.walked();
    var trace = run.trace();
    var recalled = new java.util.ArrayList<>(results);
    recalled.addAll(withheldByClearance.values());
    var found = new java.util.ArrayList<>(readable(principal, scope, recalled, journalAt));
    // #520: computed from what the caller may read, before the withheld records join for the
    // journal; appended after them, so the ranked records keep their places and a grant's cap.
    var versions = currentVersions(principal, found, now, filter.knownAt());
    found.addAll(withheld.values());
    found.addAll(versions.appended());
    // Walked claims served inside a narration rather than as themselves: count the granted ones
    // toward GRANT_USED. One served as itself (narration off) is in `found` and counted there.
    var servedIds = new java.util.HashSet<String>();
    found.forEach(record -> servedIds.add(record.id()));
    var narrated = new java.util.LinkedHashMap<String, Integer>();
    for (var record : walked.values()) {
      var owner = record.scope().agentId().orElse(null);
      if (servedIds.contains(record.id())
          || owner == null
          || owner.equals(principal.id())
          || isolation.grantFor(principal.id(), owner).isEmpty()) {
        continue;
      }
      narrated.merge(owner, 1, Integer::sum);
    }
    var isolated = isolate(principal, scope, found, journalAt, narrated, run.served());
    // A replay still runs the check, so it withholds what recall withholds; it only records no
    // verification (review of #596, round 2).
    var validated = marked(validate(isolated, now, recordVerifications), versions);
    if (trace != null) {
      var kept = new java.util.HashSet<String>();
      isolated.forEach(record -> kept.add(record.id()));
      var valid = new java.util.HashSet<String>();
      validated.forEach(record -> valid.add(record.id()));
      for (var record : recalled) {
        if (!kept.contains(record.id())) {
          trace.unreadable(record.id());
        } else if (!valid.contains(record.id())) {
          trace.exclude(
              record.id(),
              com.integrallis.memory.api.query.RecallManifest.Rule.CONFLICT,
              "refuted on read by validator " + validator().map(v -> v.id()).orElse("(removed)"));
        }
      }
      valid.forEach(trace::served);
    }
    return shownTo(principal, validated);
  }

  /**
   * Every version a claim ever had, filtered to what the principal may read.
   *
   * <p>The per-record read check is not a formality here. {@code history} deliberately returns
   * superseded and invalidated versions, so it is the one read path that can surface a memory whose
   * <em>current</em> version a caller is allowed to see while an earlier one carried a sensitivity
   * they are not cleared for. Filtering per version rather than per claim is what keeps history
   * from being the way around a clearance.
   */
  public List<MemoryRecord> history(
      Principal principal, MemoryScope scope, String subject, String predicate) {
    requireTenant(principal, scope);
    return shownTo(
        principal,
        isolate(
            principal,
            scope,
            store.history(scope, subject, predicate).stream()
                .filter(record -> evaluator.permits(principal, record, Permission.READ))
                .collect(Collectors.toList()),
            java.time.Instant.now()));
  }

  /** What changed at or after an instant, filtered to what the principal may read. */
  public List<MemoryRecord> since(Principal principal, MemoryScope scope, Instant transactionTime) {
    requireTenant(principal, scope);
    return shownTo(
        principal,
        isolate(
            principal,
            scope,
            store.since(scope, transactionTime).stream()
                .filter(record -> evaluator.permits(principal, record, Permission.READ))
                .collect(Collectors.toList()),
            java.time.Instant.now()));
  }

  /**
   * Records that someone checked a memory.
   *
   * <p>Guarded as a WRITE, not a READ. A verification changes a record's trust, and trust decides
   * which claims may supersede which — so a principal who could verify anything they can read could
   * raise the standing of a memory they may not modify, and then let admission act on it. A
   * read-only attachment refuses it, as every other write.
   *
   * <p>The event is recorded as the principal's ({@code by} = the principal's id), whatever {@code
   * verification.by()} says: a verifier named by the caller would let anyone put an auditor's name
   * on a check the auditor never made (#474's class).
   */
  public Optional<MemoryRecord> verify(
      Principal principal, MemoryScope scope, String id, Verification verification) {
    requireTenant(principal, scope);
    requireWritable(principal, scope);
    var asCaller =
        new Verification(
            principal.id(), verification.at(), verification.conferred(), verification.note());
    var existing = store.get(scope, id);
    if (existing.isEmpty()
        || hiddenFrom(principal, scope, existing.get(), "verify a memory outside its reach")) {
      return Optional.empty();
    }
    if (!evaluator.permits(principal, existing.get(), Permission.WRITE)) {
      throw new AccessDeniedException(principal, "verify memory " + id);
    }
    requireOwnsOrShared(principal, existing.get().scope(), "verify memory " + id);
    return store.verify(scope, id, asCaller).map(record -> shownTo(principal, record));
  }

  /**
   * Admission with the caller checked and PII handled.
   *
   * <p>The candidate is inspected before it is embedded or compared: a rejected memory never
   * touches the store, and a redacted one is embedded in its redacted form so the vector cannot
   * leak what the text no longer says.
   */
  public AdmissionDecision admit(
      Principal principal,
      MemoryRecord candidate,
      java.util.function.Function<String, float[]> embed,
      AdmissionSettings settings,
      MemoryGovernor governor,
      Instant now) {
    return admit(principal, candidate, embed, settings, governor, now, null, false);
  }

  /**
   * As {@link #admit(Principal, MemoryRecord, java.util.function.Function, AdmissionSettings,
   * MemoryGovernor, Instant)}, for a record this system derived (#317, #340): refused with {@code
   * MemoryStore.StaleErasureEpochException} if the segment's erasure epoch is no longer {@code
   * readEpoch}, the epoch the derivation captured before it read its sources.
   */
  public AdmissionDecision admit(
      Principal principal,
      MemoryRecord candidate,
      java.util.function.Function<String, float[]> embed,
      AdmissionSettings settings,
      MemoryGovernor governor,
      Instant now,
      long readEpoch) {
    return admit(
        principal, candidate, embed, settings, governor, now, Long.valueOf(readEpoch), false);
  }

  /**
   * Admission of a record the engine itself wrote (dreaming acceptance, consolidation's summaries):
   * checked for the principal it is written for exactly as {@link #admit} is, except that it may
   * carry the provenance only the engine stamps (a system authority, reserved keys). No user-facing
   * surface calls it.
   *
   * @param readEpoch the erasure epoch the derivation captured, or null when it read nothing
   */
  public AdmissionDecision admitDerived(
      EngineToken token,
      Principal principal,
      MemoryRecord candidate,
      java.util.function.Function<String, float[]> embed,
      AdmissionSettings settings,
      MemoryGovernor governor,
      Instant now,
      Long readEpoch) {
    requireEngine(token);
    return admit(principal, candidate, embed, settings, governor, now, readEpoch, true);
  }

  /**
   * A caller's write the engine adds its own provenance to (#269): checked exactly as {@link
   * #admit} checks it (a reserved key or system authority the caller states is refused) and
   * prepared under the PII policy once, then {@code stamp} adds what only the engine writes, and it
   * is admitted. The document path's extracted facts come through here, so they are admitted as
   * {@code remember} admits them, with only {@code assertedBy} added. No user-facing surface passes
   * its own stamp.
   *
   * @param stamp adds engine provenance to the prepared record; it must not change its text
   * @param readEpoch the erasure epoch the caller read under, or null when it read nothing
   */
  public AdmissionDecision admitStamped(
      EngineToken token,
      Principal principal,
      MemoryRecord candidate,
      java.util.function.UnaryOperator<MemoryRecord> stamp,
      java.util.function.Function<String, float[]> embed,
      AdmissionSettings settings,
      MemoryGovernor governor,
      Instant now,
      Long readEpoch) {
    requireEngine(token);
    Objects.requireNonNull(stamp, "stamp");
    var prepared = admissible(principal, candidate, false, true);
    var stamped = Objects.requireNonNull(stamp.apply(prepared), "stamped");
    if (!stamped.content().equals(prepared.content())) {
      throw new IllegalArgumentException("an engine stamp may not change a caller's text");
    }
    return admitPrepared(principal, stamped, embed, settings, governor, now, readEpoch);
  }

  private AdmissionDecision admit(
      Principal principal,
      MemoryRecord candidate,
      java.util.function.Function<String, float[]> embed,
      AdmissionSettings settings,
      MemoryGovernor governor,
      Instant now,
      Long readEpoch,
      boolean engine) {
    var prepared = admissible(principal, candidate, engine, true);
    return admitPrepared(principal, prepared, embed, settings, governor, now, readEpoch);
  }

  private AdmissionDecision admitPrepared(
      Principal principal,
      MemoryRecord prepared,
      java.util.function.Function<String, float[]> embed,
      AdmissionSettings settings,
      MemoryGovernor governor,
      Instant now,
      Long readEpoch) {
    var embedding = embed.apply(prepared.content());
    // Admission compares the candidate only with what this principal may write (#454 review):
    // under agent privacy one agent's claim must not close, deduplicate against or name another's.
    var view = viewOf(principal);
    return readEpoch == null
        ? store.admit(prepared, embedding, settings, governor, now, view)
        : store.admit(prepared, embedding, settings, governor, now, readEpoch, view);
  }

  /**
   * The engine's view of {@code principal}'s reach ({@link
   * com.integrallis.memory.core.MemoryStore.CandidateAccess}): what every admission, supersession,
   * promotion and import the principal makes may compare with, close or name. Built from {@link
   * #mayTouch}.
   */
  public MemoryStore.CandidateAccess viewOf(Principal principal) {
    Objects.requireNonNull(principal, "principal");
    // The id names everything the rule depends on (#469 review): who, in which tenant, under which
    // isolation policy and evaluator. A value, so two requests by one principal are one view.
    return MemoryStore.CandidateAccess.of(
            "principal "
                + principal.type()
                + " "
                + principal.tenantId()
                + "/"
                + principal.id()
                + " acting for "
                + new java.util.TreeSet<>(principal.actsFor())
                + " cleared "
                + principal.clearance()
                + "; isolation "
                + isolation.describe()
                + "; evaluator "
                + evaluator.getClass().getName(),
            existing -> mayTouch(principal, existing))
        // A conditional write names the hash of the record as the caller was shown it (#493).
        .showing(record -> shownTo(principal, record));
  }

  /**
   * Whether {@code principal} may close, verify or supersede {@code existing}: {@link
   * Permission#WRITE} on it and, under agent privacy, ownership (#83). Nothing is journalled: this
   * is the filter admission and the OKF import apply to what they compare with, not a refusal.
   */
  public boolean mayTouch(Principal principal, MemoryRecord existing) {
    return principal.tenantId().equals(existing.scope().tenantId())
        && evaluator.permits(principal, existing, Permission.WRITE)
        && ownsOrShared(principal, existing.scope());
  }

  /**
   * Checks {@code candidate} exactly as {@link #admit} does before it writes (tenant, read-only
   * attachment, required scope components, a write authority, {@link Permission#WRITE}, agent
   * ownership) and answers it as admission would store it under the PII policy, writing nothing.
   * For a path that admits through the engine itself, such as the OKF import (#19), so that it is
   * held to the same rules as a {@code remember}.
   *
   * @throws AccessDeniedException when the principal may not write it, or the PII policy rejects it
   * @throws ReadOnlyAttachmentException under a read-only attachment
   * @throws MissingWriteAuthorityException when the candidate carries no write authority
   * @throws MissingScopeComponentException when the isolation policy requires a scope component the
   *     candidate lacks
   */
  public MemoryRecord admissible(Principal principal, MemoryRecord candidate) {
    return admissible(principal, candidate, false, false);
  }

  /**
   * As {@link #admissible(Principal, MemoryRecord)}, for a record the engine itself writes
   * (dreaming acceptance): the same checks and PII rewrite, except that it may carry the provenance
   * only the engine stamps. What {@link #admitDerived} will store, so acceptance prepares the typed
   * gate's answers (#475) from the records it will actually write. No user-facing surface calls it.
   */
  public MemoryRecord admissibleDerived(
      EngineToken token, Principal principal, MemoryRecord candidate) {
    requireEngine(token);
    return admissible(principal, candidate, true, false);
  }

  /**
   * Whether {@link #admitDerived} would store {@code candidate} for {@code principal}: the same
   * checks it makes (tenant, read-only attachment, required scope components, a write authority,
   * {@link Permission#WRITE}, agent ownership, and a PII policy that rejects), answered rather than
   * thrown, writing and journalling nothing. For a derivation that must know before it retires
   * anything whether its replacement will be admitted (#633): a trunk re-derivation asked only
   * {@link #permits}, so under PII REJECT a replacement narrating a claim stored before REJECT
   * threw after the trunk it replaces was retired.
   */
  public boolean mayAdmitDerived(EngineToken token, Principal principal, MemoryRecord candidate) {
    requireEngine(token);
    try {
      admissible(principal, candidate, true, false);
      return true;
    } catch (AccessDeniedException
        | ReadOnlyAttachmentException
        | MissingScopeComponentException
        | MissingWriteAuthorityException refused) {
      return false;
    }
  }

  /**
   * The checks and the rewrite a write applies; {@code written} counts the secrets replaced (#463),
   * false for a preview whose record the caller may still refuse to store (an OKF import refuses a
   * rewritten concept).
   */
  private MemoryRecord admissible(
      Principal principal, MemoryRecord candidate, boolean engine, boolean written) {
    if (engine) {
      candidate = withRestatedAgents(candidate);
    }
    requireTenant(principal, candidate.scope());
    requireWritable(principal, candidate.scope());
    requireComponents(candidate);
    // Read strictly: a misspelled authority is refused with the parser's message, an absent one
    // here.
    if (com.integrallis.memory.api.provenance.WriteAuthority.of(candidate.metadata()).isEmpty()) {
      throw new MissingWriteAuthorityException(candidate.id());
    }
    if (!engine) {
      requireCallerProvenance(candidate);
    }
    candidate = authored(principal, candidate, engine);
    if (!evaluator.permits(principal, candidate, Permission.WRITE)) {
      throw new AccessDeniedException(principal, "write into " + candidate.scope().segmentKey());
    }
    // An agent writes as itself (#83): a memory naming another agent would be readable as theirs.
    requireOwnsOrShared(principal, candidate.scope(), "write memory " + candidate.id());
    if (!engine) {
      candidate = citedAs(principal, candidate);
    }
    return applyPiiPolicy(principal, candidate, written);
  }

  /**
   * Closes a memory's real-world validity with the caller checked: the record must exist and the
   * principal must hold {@link Permission#WRITE} on it. History is never deleted — the memory stops
   * surfacing at recall time but remains answerable as of earlier instants, which is what makes
   * this the secured face of retirement rather than of deletion.
   *
   * <p>The claim is the caller's own (review of #564): it names the principal as its writer and
   * states no {@link com.integrallis.memory.api.temporal.InvalidationClaim#causeContentHash()}. A
   * cause hash is what marks the claims only the engine writes (a compaction fold, a supersession,
   * the derived-source cascade, #562); a caller stating one, or writing in another writer's name,
   * could pass a retraction off as a fold, which un-folding would undo.
   *
   * @return {@code true} if a memory was found and invalidated
   * @throws IllegalArgumentException if the claim states a cause hash
   * @throws AccessDeniedException if the claim names a writer other than the principal
   */
  public boolean invalidate(
      Principal principal,
      MemoryScope scope,
      String id,
      com.integrallis.memory.api.temporal.InvalidationClaim claim) {
    Objects.requireNonNull(claim, "claim");
    if (claim.causeContentHash().isPresent()) {
      throw new IllegalArgumentException(
          "a caller's claim may not state a cause hash: only the engine writes one (#562)");
    }
    if (!claim.writerId().equals(principal.id())) {
      throw new AccessDeniedException(
          principal, "write an invalidation claim as " + claim.writerId());
    }
    requireTenant(principal, scope);
    requireWritable(principal, scope);
    var record = store.get(scope, id);
    if (record.isEmpty()
        || hiddenFrom(principal, scope, record.get(), "invalidate a memory outside its reach")) {
      return false;
    }
    if (!evaluator.permits(principal, record.get(), Permission.WRITE)) {
      throw new AccessDeniedException(principal, "invalidate memory " + id);
    }
    requireOwnsOrShared(principal, record.get().scope(), "invalidate memory " + id);
    return store.invalidate(scope, id, claim);
  }

  /**
   * Replaces a memory with a new version, conditionally on the content hash the caller expects to
   * replace (#24), with the caller checked: write permission on the memory being replaced, a write
   * authority on the replacement (#22), and the PII policy applied to the replacement exactly as to
   * any admission.
   *
   * @throws com.integrallis.memory.api.admission.StaleWriteException when the hash is stale
   */
  public com.integrallis.memory.api.admission.AdmissionDecision supersede(
      Principal principal,
      MemoryScope scope,
      String id,
      String expectedHash,
      MemoryRecord replacement,
      java.util.function.Function<String, float[]> embed,
      AdmissionSettings settings,
      MemoryGovernor governor,
      Instant now) {
    return supersede(
        principal,
        scope,
        id,
        expectedHash,
        replacement,
        embed,
        settings,
        governor,
        now,
        false,
        null);
  }

  /**
   * As {@link #supersede(Principal, MemoryScope, String, String, MemoryRecord,
   * java.util.function.Function, AdmissionSettings, MemoryGovernor, Instant)}, for a replacement
   * the caller derived from what it read at erasure epoch {@code readEpoch} (#340): refused with
   * {@code MemoryStore.StaleErasureEpochException}, writing nothing, if the segment was erased
   * since, checked under the store's lock at write time.
   */
  public com.integrallis.memory.api.admission.AdmissionDecision supersede(
      Principal principal,
      MemoryScope scope,
      String id,
      String expectedHash,
      MemoryRecord replacement,
      java.util.function.Function<String, float[]> embed,
      AdmissionSettings settings,
      MemoryGovernor governor,
      Instant now,
      long readEpoch) {
    return supersede(
        principal,
        scope,
        id,
        expectedHash,
        replacement,
        embed,
        settings,
        governor,
        now,
        false,
        Long.valueOf(readEpoch));
  }

  /**
   * As {@link #supersede}, for a replacement the engine itself wrote (dreaming acceptance): it may
   * carry the provenance only the engine stamps. No user-facing surface calls it.
   */
  public com.integrallis.memory.api.admission.AdmissionDecision supersedeDerived(
      EngineToken token,
      Principal principal,
      MemoryScope scope,
      String id,
      String expectedHash,
      MemoryRecord replacement,
      java.util.function.Function<String, float[]> embed,
      AdmissionSettings settings,
      MemoryGovernor governor,
      Instant now) {
    requireEngine(token);
    return supersede(
        principal,
        scope,
        id,
        expectedHash,
        replacement,
        embed,
        settings,
        governor,
        now,
        true,
        null);
  }

  private com.integrallis.memory.api.admission.AdmissionDecision supersede(
      Principal principal,
      MemoryScope scope,
      String id,
      String expectedHash,
      MemoryRecord replacement,
      java.util.function.Function<String, float[]> embed,
      AdmissionSettings settings,
      MemoryGovernor governor,
      Instant now,
      boolean engine,
      Long readEpoch) {
    requireTenant(principal, scope);
    requireTenant(principal, replacement.scope());
    requireWritable(principal, scope);
    requireWritable(principal, replacement.scope());
    requireComponents(replacement);
    if (!engine) {
      requireCallerProvenance(replacement);
    }
    replacement = authored(principal, replacement, engine);
    var existing =
        store
            .get(scope, id)
            .orElseThrow(() -> new java.util.NoSuchElementException("no memory " + id));
    // A memory the caller may not read is answered as one that does not exist (#469 review): a
    // refusal for it and "not found" for a missing id would tell the caller which ids exist. The
    // refusal is still journalled, without the id, as an agent's refusals are (#83).
    if (hiddenFrom(principal, scope, existing, "replace a memory outside its reach")) {
      throw new java.util.NoSuchElementException("no memory " + id);
    }
    if (!evaluator.permits(principal, existing, Permission.WRITE)) {
      throw new AccessDeniedException(principal, "replace memory " + id);
    }
    // Readable (a grant) but another agent's: refused, as before; its existence is no secret.
    requireOwnsOrShared(principal, existing.scope(), "replace memory " + id);
    requireOwnsOrShared(principal, replacement.scope(), "write memory " + replacement.id());
    if (com.integrallis.memory.api.provenance.WriteAuthority.of(replacement.metadata()).isEmpty()) {
      throw new MissingWriteAuthorityException(replacement.id());
    }
    if (!evaluator.permits(principal, replacement, Permission.WRITE)) {
      throw new AccessDeniedException(principal, "write into " + replacement.scope().segmentKey());
    }
    var prepared =
        applyPiiPolicy(principal, engine ? replacement : citedAs(principal, replacement), true);
    var embedding = embed.apply(prepared.content());
    // The replacement is admitted against the segment like any write (#469 review): only what the
    // caller may write is compared with, closed or named.
    var view = viewOf(principal);
    return readEpoch == null
        ? store.supersede(
            scope,
            id,
            expectedHash,
            prepared,
            embedding,
            settings,
            governor,
            now,
            principal.id(),
            view)
        : store.supersede(
            scope,
            id,
            expectedHash,
            prepared,
            embedding,
            settings,
            governor,
            now,
            principal.id(),
            readEpoch,
            view);
  }

  /**
   * Closes a memory as superseded by another the segment already holds (#28), with the caller
   * checked as {@code invalidate} checks it: write permission on the memory closed, read permission
   * on the survivor, and both within the caller's reach.
   *
   * @return whether the memory was closed; see {@link MemoryStore#retireInFavourOf}
   */
  public boolean retireInFavourOf(
      Principal principal,
      MemoryScope scope,
      String id,
      String survivorId,
      com.integrallis.memory.api.temporal.InvalidationClaim claim) {
    requireTenant(principal, scope);
    requireWritable(principal, scope);
    var record = store.get(scope, id);
    var survivor = store.get(scope, survivorId);
    if (record.isEmpty()
        || survivor.isEmpty()
        || hiddenFrom(principal, scope, record.get(), "retire a memory outside its reach")
        || hiddenFrom(
            principal, scope, survivor.get(), "retire in favour of a memory outside its reach")) {
      return false;
    }
    if (!evaluator.permits(principal, record.get(), Permission.WRITE)) {
      throw new AccessDeniedException(principal, "invalidate memory " + id);
    }
    requireOwnsOrShared(principal, record.get().scope(), "invalidate memory " + id);
    requireOwnsOrShared(principal, survivor.get().scope(), "read memory " + survivorId);
    return store.retireInFavourOf(scope, id, survivorId, claim);
  }

  /**
   * Retires a memory conditionally on its current content hash (#24), with the caller checked.
   *
   * @throws com.integrallis.memory.api.admission.StaleWriteException when the hash is stale
   */
  public boolean invalidate(
      Principal principal,
      MemoryScope scope,
      String id,
      String expectedHash,
      com.integrallis.memory.api.temporal.InvalidationReason reason,
      Instant now) {
    requireTenant(principal, scope);
    requireWritable(principal, scope);
    var record = store.get(scope, id);
    if (record.isEmpty()
        || hiddenFrom(principal, scope, record.get(), "invalidate a memory outside its reach")) {
      return false;
    }
    if (!evaluator.permits(principal, record.get(), Permission.WRITE)) {
      throw new AccessDeniedException(principal, "invalidate memory " + id);
    }
    requireOwnsOrShared(principal, record.get().scope(), "invalidate memory " + id);
    return store.invalidate(
        scope, id, expectedHash, reason, principal.id(), now, viewOf(principal));
  }

  /**
   * Applies an invalidation event (#26) with the caller checked as {@code invalidate} checks it,
   * claim by claim: the caller must act for the segment, must not be attached to it read-only, and
   * must hold {@link Permission#WRITE} on every claim the event matches, so another owner's private
   * claim, or one above the caller's clearance, refuses the event. A refused event closes nothing.
   * The event carries its own write authority, and the journal names the caller who applied it.
   *
   * @return the ids of the claims the event closed
   * @throws AccessDeniedException when the caller may not close one of the matching claims
   */
  public List<String> applyEvent(
      Principal principal,
      MemoryScope scope,
      com.integrallis.memory.api.temporal.InvalidationEvent event) {
    requireEventCaller(principal, scope);
    return store.applyEvent(scope, event, principal.id(), eventGuard(principal, event));
  }

  /** An event dry run checks the same attachment, ownership and write permissions as apply. */
  public List<String> previewEvent(
      Principal principal,
      MemoryScope scope,
      com.integrallis.memory.api.temporal.InvalidationEvent event) {
    requireEventCaller(principal, scope);
    return store.previewEvent(scope, event, eventGuard(principal, event));
  }

  private void requireEventCaller(Principal principal, MemoryScope scope) {
    requireTenant(principal, scope);
    requireWritable(principal, scope);
    if (!principal.canActFor(scope.scopeId())) {
      throw new AccessDeniedException(principal, "apply an event to " + scope.segmentKey());
    }
  }

  /** Runs under the store's write lock, for every matching claim before any is retired. */
  private java.util.function.Consumer<MemoryRecord> eventGuard(
      Principal principal, com.integrallis.memory.api.temporal.InvalidationEvent event) {
    return record -> {
      requireOwnsOrShared(principal, record.scope(), "close claim " + record.id() + " by event");
      if (!evaluator.permits(principal, record, Permission.WRITE)) {
        throw new AccessDeniedException(
            principal,
            "close "
                + record.access().visibility().name().toLowerCase(java.util.Locale.ROOT)
                + " "
                + record.access().sensitivity().name().toLowerCase(java.util.Locale.ROOT)
                + " claim "
                + record.id()
                + " by event "
                + event.source()
                + "; nothing was closed");
      }
    };
  }

  /**
   * Segment erasure with the caller checked: the principal must act for the segment, and an agent
   * principal is refused while agent memories are private. It leaves the ledger entry {@code BEGUN}
   * when {@code complete} is false, for a caller with further stages to run before it calls {@code
   * MemoryStore.completeErasure} (#317).
   */
  public com.integrallis.memory.api.erasure.ErasureCertificate erase(
      Principal principal, MemoryScope scope, String requestId, Instant at, boolean complete) {
    requireTenant(principal, scope);
    if (!principal.canActFor(scope.scopeId())) {
      throw new AccessDeniedException(principal, "erase segment " + scope.segmentKey());
    }
    requireNotIsolatedAgent(principal, scope, "erase segment " + scope.segmentKey());
    return store.erase(scope, requestId, at, principal.id(), complete);
  }

  private MemoryRecord applyPiiPolicy(Principal principal, MemoryRecord raw, boolean written) {
    // Recomputed on every write, never copied forward (#462): an update starts from the old
    // version's metadata, and a note about text the update removed would be false.
    var candidate =
        raw.withoutMetadata(PII_METADATA_KEY).withoutMetadata(PII_SENSITIVITY_METADATA_KEY);
    // Secrets first (#463): replaced before PII is inspected, embedded or stored, in the content
    // and in every metadata value, since a caller's structured fields (subject, object, topics,
    // entities, any metadata it sends) are served back as well (review of #591).
    var secrets = 0;
    var redacted = redactSecrets(candidate.content());
    if (!redacted.findings().isEmpty()) {
      candidate = candidate.withContent(redacted.text());
      secrets += redacted.findings().size();
    }
    for (var entry : candidate.metadata().entrySet()) {
      if (!redactsMetadataKey(entry.getKey())) {
        continue;
      }
      var value = redactSecrets(entry.getValue());
      if (!value.findings().isEmpty()) {
        candidate = candidate.withMetadata(entry.getKey(), value.text());
        secrets += value.findings().size();
      }
    }
    if (written) {
      countRedacted(secrets);
    }
    var findings = new java.util.ArrayList<>(pii.inspect(candidate.content()));
    // Stored summaries and their displayed producer labels are readable representation text,
    // even when malformed or stale. They cannot bypass the source record's PII policy.
    for (var key :
        java.util.List.of(
            "contextSummary.text", "contextSummary.model", "contextSummary.promptVersion")) {
      var value = candidate.metadata().get(key);
      if (value != null) findings.addAll(pii.inspect(value));
    }
    if (findings.isEmpty()) {
      return candidate;
    }
    return switch (piiHandling) {
      case REJECT ->
          throw new AccessDeniedException(
              principal, "store personally identifying information (" + kinds(findings) + ")");
      case REDACT -> {
        var safe = candidate.withContent(pii.redact(candidate.content()));
        // Do not silently assert that an edited derivative still describes an edited source.
        for (var key : com.integrallis.memory.api.packing.StoredContextSummary.KEYS)
          safe = safe.withoutMetadata(key);
        yield raised(safe, findings);
      }
      case ANNOTATE -> raised(candidate.withMetadata(PII_METADATA_KEY, kinds(findings)), findings);
    };
  }

  /**
   * Raises a record with PII findings to at least {@code CONFIDENTIAL}, and says so (#462): when
   * the level actually rises, {@value #PII_SENSITIVITY_METADATA_KEY} records the change ({@code
   * INTERNAL->CONFIDENTIAL (PHONE)}), so a record agents can no longer read never became so
   * silently. A record already at or above the level keeps it: a finding never lowers a record.
   */
  private static MemoryRecord raised(MemoryRecord record, List<PiiProtector.Finding> findings) {
    var before = record.access().sensitivity();
    if (before.ordinal() >= Sensitivity.CONFIDENTIAL.ordinal()) {
      return record;
    }
    return record
        .withMetadata(
            PII_SENSITIVITY_METADATA_KEY,
            before.name() + "->" + Sensitivity.CONFIDENTIAL.name() + " (" + kinds(findings) + ")")
        .withAccess(record.access().withSensitivity(Sensitivity.CONFIDENTIAL));
  }

  private static String kinds(List<PiiProtector.Finding> findings) {
    return findings.stream()
        .map(finding -> finding.type().name())
        .distinct()
        .sorted()
        .collect(Collectors.joining(","));
  }

  /** The structural wall, restated: a principal never operates outside its tenant. */
  private static void requireTenant(Principal principal, MemoryScope scope) {
    if (!principal.tenantId().equals(scope.tenantId())) {
      throw new AccessDeniedException(principal, "operate on tenant " + scope.tenantId());
    }
  }
}
