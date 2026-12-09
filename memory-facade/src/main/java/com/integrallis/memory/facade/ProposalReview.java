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
package com.integrallis.memory.facade;

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.provenance.Verification;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.review.ResolutionRefusedException;
import com.integrallis.memory.api.review.ReviewItem;
import com.integrallis.memory.api.review.ReviewResolution;
import com.integrallis.memory.api.security.AccessMode;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.security.PrincipalType;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.dreaming.Change;
import com.integrallis.memory.core.dreaming.DreamCadence;
import com.integrallis.memory.core.dreaming.Generation;
import com.integrallis.memory.core.dreaming.ProposalDiff;
import com.integrallis.memory.core.dreaming.ProposedGeneration;
import com.integrallis.memory.core.dreaming.StaleProposalException;
import com.integrallis.memory.security.SecuredMemoryStore;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/**
 * Review and acceptance of dreaming proposals (#29): list them, read one as a diff, accept it as a
 * compare-and-set commit, or reject it.
 *
 * <p><b>Acceptance is a CAS over the generation.</b> A proposal records the {@link
 * Generation.Basis} it was computed from, including the generation's {@link Generation#stateHash()
 * state hash}. Accepting it takes the store's write lock ({@link MemoryStore#atomically}), reads
 * the segment's generation under that hold, and compares its state hash with the proposal's. A
 * segment that moved is refused with {@link StaleProposalException}, whose message names what
 * changed, and nothing is applied. Of two acceptances computed on one basis, one commits and moves
 * the segment, and the other then finds it moved: exactly one wins, and the loser is told the
 * current hash.
 *
 * <p><b>Why the state hash and not the content hash.</b> {@link Generation#contentHash()} covers
 * access state and read-side journal lines, both written without the store's lock. A reviewer
 * recalling the records a proposal cites would make it stale. The state hash leaves exactly those
 * out, so it moves when something is written and not when something is read.
 *
 * <p><b>Every change goes through the path a direct write takes.</b> ADD is {@link
 * SecuredMemoryStore#admit}, SUPERSEDE {@link SecuredMemoryStore#supersede} (or, for one naming a
 * survivor, {@link SecuredMemoryStore#retireInFavourOf}, which closes the target as SUPERSEDED in
 * favour of the survivor and writes nothing new), INVALIDATE {@link
 * SecuredMemoryStore#invalidate(Principal, MemoryScope, String, InvalidationClaim)}, VERIFY {@link
 * SecuredMemoryStore#verify}, all as the accepting principal: the access evaluator, PII policy,
 * write policy, agent isolation and the journal see each change as they see any write. A record the
 * proposal writes carries {@link WriteAuthority#CONSOLIDATION} and names the proposal under {@link
 * #PROPOSAL_KEY}; an invalidation's claim carries the proposal id as its provenance. After the
 * changes, one {@code PROPOSAL_ACCEPTED} journal line ties them together.
 *
 * <p><b>Never delete.</b> No change kind removes a record, and acceptance refuses, before writing
 * anything, a proposal that would overwrite one: an ADD or SUPERSEDE whose record id the segment
 * already holds, or two changes writing one id. A SUPERSEDE or INVALIDATE target must still be
 * open, and no target may be closed twice; a SUPERSEDE's survivor must be held, open, and not
 * closed by any change of the same proposal.
 *
 * <p><b>Rejection leaves no trace.</b> It stops keeping the proposal and writes nothing: no record,
 * no journal line. The serving generation is byte-for-byte what it was.
 *
 * <p><b>Who may review.</b> Listing and reading a diff need what reading a proposal needs: the
 * caller acts for the segment and is not an agent while agent memories are private (#83). Accepting
 * and rejecting are writes, so a read-only attachment is refused as well (#23).
 *
 * <p><b>One queue (#84).</b> Dreaming opens a {@link ReviewItem.Kind#PROPOSAL PROPOSAL} review item
 * for every proposal with changes, so the review queue lists proposals beside conflicts and
 * inferred records. The queue is an index, not a second path: resolving the item ({@code
 * Memory.resolve}) calls {@link #accept} or {@link #reject} here, with the same compare-and-set,
 * refusals and journal lines; and accepting or rejecting here closes the item, so the queue and the
 * proposal listing cannot disagree. The item is closed only when the proposal was decided: a stale
 * or refused acceptance leaves it open. Opening and closing it write no record and no journal line,
 * so neither moves the state hash, and a rejection still leaves the journal byte-for-byte
 * unchanged.
 */
public final class ProposalReview {

  /** Metadata naming the proposal a record was written by. */
  public static final String PROPOSAL_KEY = ProposedGeneration.PROPOSAL_KEY;

  /**
   * What one change did when its proposal was accepted.
   *
   * @param index the change's position in the proposal
   * @param operation what it was
   * @param target the record it acted on, for every operation but ADD
   * @param recordId the record it wrote, for ADD and SUPERSEDE
   * @param outcome what its write path decided, e.g. {@code Admitted} or {@code invalidated}
   */
  public record Applied(
      int index,
      Change.Operation operation,
      Optional<String> target,
      Optional<String> recordId,
      String outcome) {

    public Applied {
      Objects.requireNonNull(operation, "operation");
      Objects.requireNonNull(target, "target");
      Objects.requireNonNull(recordId, "recordId");
      Objects.requireNonNull(outcome, "outcome");
    }
  }

  /**
   * An accepted proposal.
   *
   * @param proposalId the proposal
   * @param basis the generation it was computed from, and the one acceptance found
   * @param acceptedBy the accepting principal's id
   * @param applied one entry per change, in order
   * @param state the segment's state hash after the commit
   */
  public record Acceptance(
      String proposalId,
      Generation.Basis basis,
      String acceptedBy,
      List<Applied> applied,
      String state) {

    public Acceptance {
      Objects.requireNonNull(proposalId, "proposalId");
      Objects.requireNonNull(basis, "basis");
      Objects.requireNonNull(acceptedBy, "acceptedBy");
      applied = List.copyOf(applied);
      Objects.requireNonNull(state, "state");
    }
  }

  /**
   * Acceptance refused before anything was written, for a reason other than a stale basis: the
   * segment's write policy does not let consolidation write or supersede, the caller may not reach
   * a record the proposal touches, or the proposal would overwrite or double-close a record. The
   * proposal stays held, and nothing is journalled.
   */
  public static final class ProposalRefusedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public ProposalRefusedException(String message) {
      super(message);
    }
  }

  /**
   * A change failed on its write path after earlier changes of the same proposal were applied. Not
   * rolled back: rolling back would mean deleting what was written. {@link #applied()} lists what
   * landed, and the {@code PROPOSAL_ACCEPTED} line in the journal says the acceptance was partial.
   * The preflight checks exist so that this is reached only when a write path refuses for a reason
   * a preflight cannot see (the access evaluator's WRITE decision, the PII policy).
   */
  public static final class AcceptanceIncompleteException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final transient List<Applied> applied;

    AcceptanceIncompleteException(String message, List<Applied> applied, RuntimeException cause) {
      super(message, cause);
      this.applied = List.copyOf(applied);
    }

    /** The changes applied before the failing one. */
    public List<Applied> applied() {
      return applied;
    }
  }

  private final MemoryStore engine;
  private final SecuredMemoryStore secured;

  /**
   * The secured store's engine token: acceptance writes the engine's provenance (review of #467).
   */
  private final SecuredMemoryStore.EngineToken engineToken;

  private final DreamCadence cadence;
  private final Function<String, float[]> embed;
  private final AdmissionSettings settings;
  private final MemoryGovernor governor;
  private final Clock clock;

  /**
   * Told, after the store's lock is released, which records an acceptance closed: a dreamed merge's
   * targets and a dreamed invalidation's (#609). The facade hands them to its consolidation tiers,
   * as it does a deduplication's and a deletion's (#567).
   */
  private final java.util.function.BiConsumer<MemoryScope, List<String>> retired;

  /**
   * Review over one store's proposals, telling {@code retired} what each acceptance closed.
   *
   * @param engine the store the proposals are for
   * @param secured the secured face of that store, which every change is written through
   * @param engineToken {@code secured}'s engine token ({@link
   *     SecuredMemoryStore#claimEngineToken}), which acceptance needs to write the provenance only
   *     the engine stamps
   * @param cadence where the proposals are kept
   * @param embed how a proposed record's text is embedded; called before the write lock is taken
   * @param settings the admission settings an ADD or SUPERSEDE is admitted under
   * @param governor what observes each admission
   * @param clock the time each write is stamped with
   * @param retired told, once per acceptance and after the store's lock is released, the segment
   *     and the records the acceptance closed without writing a replacement: the targets of a
   *     dreamed merge ({@code SUPERSEDE} with a survivor) and of an {@code INVALIDATE}, including
   *     those a partial acceptance closed before it failed. Not called when it closed none.
   */
  public ProposalReview(
      MemoryStore engine,
      SecuredMemoryStore secured,
      SecuredMemoryStore.EngineToken engineToken,
      DreamCadence cadence,
      Function<String, float[]> embed,
      AdmissionSettings settings,
      MemoryGovernor governor,
      Clock clock,
      java.util.function.BiConsumer<MemoryScope, List<String>> retired) {
    this.retired = Objects.requireNonNull(retired, "retired");
    this.engine = Objects.requireNonNull(engine, "engine");
    this.secured = Objects.requireNonNull(secured, "secured");
    this.engineToken = Objects.requireNonNull(engineToken, "engineToken");
    this.cadence = Objects.requireNonNull(cadence, "cadence");
    this.embed = Objects.requireNonNull(embed, "embed");
    this.settings = Objects.requireNonNull(settings, "settings");
    this.governor = Objects.requireNonNull(governor, "governor");
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  /** The proposals kept for the caller's segment, oldest first. A read. */
  public List<ProposedGeneration> list(Principal who, MemoryScope scope) {
    requireReader(who, scope, "list proposals of");
    return cadence.proposals(scope.segment());
  }

  /**
   * A kept proposal of the caller's segment as a diff against the segment now; empty when there is
   * none under the id for this segment. A read: nothing is written.
   */
  public Optional<ProposalDiff> diff(Principal who, MemoryScope scope, String id) {
    requireReader(who, scope, "read proposals of");
    return held(scope, id)
        .map(proposal -> ProposalDiff.of(proposal, Generation.of(engine, scope.segment())));
  }

  /**
   * Rejects a kept proposal: it is no longer kept, and nothing is written, not even a journal line.
   *
   * @return whether a proposal was kept under the id for this segment
   */
  public boolean reject(Principal who, MemoryScope scope, String id) {
    return reject(
        who,
        scope,
        id,
        closing(ReviewResolution.Action.DISMISS, who, WriteAuthority.CONSOLIDATION, "rejected"));
  }

  private boolean reject(Principal who, MemoryScope scope, String id, ReviewResolution closing) {
    requireReviewer(who, scope, "reject proposals of");
    var rejected = held(scope, id).isPresent() && cadence.discard(id).isPresent();
    if (rejected) {
      engine.closeProposalReview(scope.segment(), id, closing);
    }
    return rejected;
  }

  /**
   * Accepts a kept proposal as the next generation of the caller's segment, if the segment is still
   * at the proposal's basis.
   *
   * @throws NoSuchElementException when no proposal is kept under the id for this segment
   * @throws StaleProposalException when the segment moved since the proposal's basis, or another
   *     caller accepted or rejected it first; nothing is applied
   * @throws ProposalRefusedException when a preflight check refuses it; nothing is applied
   * @throws AcceptanceIncompleteException when a write path refused a change after earlier ones
   *     landed
   */
  public Acceptance accept(Principal who, MemoryScope scope, String id) {
    return accept(
        who,
        scope,
        id,
        closing(
            ReviewResolution.Action.ACCEPT_CANDIDATE,
            who,
            WriteAuthority.CONSOLIDATION,
            "accepted"));
  }

  private Acceptance accept(Principal who, MemoryScope scope, String id, ReviewResolution closing) {
    requireReviewer(who, scope, "accept proposals of");
    var segment = scope.segment();
    var proposal =
        held(segment, id)
            .orElseThrow(
                () ->
                    new NoSuchElementException(
                        "no proposal " + id + " for " + segment.segmentKey()));
    var expected =
        proposal
            .basis()
            .state()
            .orElseThrow(
                () ->
                    new ProposalRefusedException(
                        "proposal " + id + " records no state hash to accept against"));
    var records = new ArrayList<Optional<MemoryRecord>>(proposal.changes().size());
    var vectors = new HashMap<String, float[]>();
    for (var change : proposal.changes()) {
      var record = change.record().map(r -> stamped(r, id));
      records.add(record);
      // Embedded now, before the write lock: under it every writer of the store waits.
      record.ifPresent(r -> vectors.computeIfAbsent(r.content(), embed));
    }
    Function<String, float[]> lookup =
        text -> {
          var vector = vectors.get(text);
          // A PII policy that redacts changes the text: that one is embedded where it is asked.
          return vector != null ? vector : embed.apply(text);
        };
    // The erasure epoch the proposal was dreamed under (#317, #340): accepting it after an erasure
    // of the segment would write what was derived from erased data, so that is refused.
    var readEpoch =
        cadence
            .epochOf(id)
            .orElseThrow(
                () ->
                    new NoSuchElementException(
                        "no proposal " + id + " for " + segment.segmentKey()));
    // The typed decision gate, a model call, is asked about each record the proposal adds before
    // the write lock is taken (#456, #475 review); every admission under it uses that answer.
    var adding = gateCandidates(who, proposal, records);
    // What the commit closed without a replacement (#609), told once the store's lock is released;
    // a partial acceptance's closures stand, so they are told too.
    var closed = new ArrayList<String>();
    Acceptance accepted;
    try {
      // Asked and applied under the accepting principal's reach (#469 review), as each admission
      // and supersession inside goes through the secured store under it.
      accepted =
          engine.atomicallyGated(
              adding,
              settings,
              secured.viewOf(who),
              () ->
                  engine.atomically(
                      segment,
                      snapshot -> {
                        engine.requireEpoch(segment, readEpoch);
                        var current =
                            new Generation(segment, snapshot.records(), snapshot.journal());
                        if (!current.stateHash().equals(expected)) {
                          throw StaleProposalException.moved(proposal, current);
                        }
                        preflight(who, proposal, records, current);
                        if (cadence.discard(id).isEmpty()) {
                          throw StaleProposalException.decided(id, current);
                        }
                        return commit(who, segment, proposal, records, lookup, closing, closed);
                      }));
    } catch (RuntimeException | Error failed) {
      // A partial acceptance's own failure is the one the caller sees; a failure telling the
      // tiers what it closed is attached to it, never put in its place.
      if (!closed.isEmpty()) {
        try {
          retired.accept(segment, List.copyOf(closed));
        } catch (RuntimeException later) {
          failed.addSuppressed(later);
        }
      }
      throw failed;
    }
    if (!closed.isEmpty()) {
      retired.accept(segment, List.copyOf(closed));
    }
    return accepted;
  }

  /**
   * What the proposal will admit, as admission will store it (#475 review F1, F2): each record put
   * through the secured store's own preparation for engine writes ({@code admissibleDerived}: its
   * checks and the PII policy's rewrite, the engine's provenance allowed, exactly as {@code
   * admitDerived} and {@code supersedeDerived} will prepare it), and a SUPERSEDE naming the version
   * it closes. A record the preparation refuses is left out; its change is refused again under the
   * lock, as before.
   */
  private List<MemoryStore.GateCandidate> gateCandidates(
      Principal who, ProposedGeneration proposal, List<Optional<MemoryRecord>> records) {
    var out = new ArrayList<MemoryStore.GateCandidate>();
    for (var i = 0; i < proposal.changes().size(); i++) {
      var change = proposal.changes().get(i);
      var record = records.get(i);
      if (record.isEmpty()) {
        continue;
      }
      MemoryRecord prepared;
      try {
        prepared = secured.admissibleDerived(engineToken, who, record.get());
      } catch (RuntimeException refused) {
        continue;
      }
      switch (change.operation()) {
        case ADD -> out.add(MemoryStore.GateCandidate.of(prepared));
        case SUPERSEDE ->
            change
                .target()
                .ifPresent(
                    target -> out.add(MemoryStore.GateCandidate.replacing(prepared, target)));
        default -> {}
      }
    }
    return out;
  }

  /**
   * Settles a {@link ReviewItem.Kind#PROPOSAL PROPOSAL} review item (#84) by deciding its proposal:
   * ACCEPT_CANDIDATE is {@link #accept}, KEEP_INCUMBENT and DISMISS are {@link #reject}, and the
   * item is closed with the resolver's action, authority and reason. KEEP_BOTH has no meaning for a
   * proposal and is refused.
   *
   * <p>The resolver's authority is judged by the segment's write policy as any resolution is
   * (#164): one that may not admit is refused for every action, and one that may not supersede is
   * refused acceptance of a proposal that closes a record. Unlike a conflict's refusal, this one is
   * not journalled: a REFUSED line would move the segment's state hash, and so make stale the very
   * proposal the refusal left standing. Nothing is written and the item stays open.
   *
   * <p>An item whose proposal is no longer held (dropped, or decided elsewhere between listing and
   * resolving) is closed by KEEP_INCUMBENT or DISMISS, there being nothing to reject; acceptance is
   * refused with {@link NoSuchElementException} and the item left open.
   *
   * @return the closed item
   */
  ReviewItem resolve(
      Principal who,
      MemoryScope scope,
      ReviewItem item,
      ReviewResolution.Action action,
      WriteAuthority authority,
      String reason) {
    Objects.requireNonNull(item, "item");
    Objects.requireNonNull(action, "action");
    Objects.requireNonNull(authority, "authority");
    requireReviewer(who, scope, "resolve proposals of");
    if (item.kind() != ReviewItem.Kind.PROPOSAL) {
      throw new IllegalArgumentException("review " + item.id() + " is not a proposal");
    }
    if (action == ReviewResolution.Action.KEEP_BOTH) {
      throw new IllegalArgumentException(
          "review "
              + item.id()
              + " is a proposal: accept it, or keep the current generation or dismiss it;"
              + " KEEP_BOTH does not apply");
    }
    var segment = scope.segment();
    var proposalId = item.candidateId();
    var proposal = held(segment, proposalId);
    var accepting = action == ReviewResolution.Action.ACCEPT_CANDIDATE;
    requireMayResolve(
        segment, authority, accepting && proposal.map(ProposalReview::closes).orElse(false));
    var closing = closing(action, who, authority, reason);
    if (accepting) {
      accept(who, scope, proposalId, closing);
    } else if (!reject(who, scope, proposalId, closing)) {
      engine.closeProposalReview(
          segment,
          proposalId,
          closing(
              action,
              who,
              authority,
              (reason == null || reason.isBlank() ? "" : reason + "; ")
                  + "proposal no longer held"));
    }
    return engine
        .reviewItem(segment, item.id())
        .filter(closed -> closed.status() == ReviewItem.Status.RESOLVED)
        .orElseThrow(() -> new NoSuchElementException("no open review item " + item.id()));
  }

  /** The resolver's authority under the segment's write policy, as any resolution's is (#164). */
  private void requireMayResolve(MemoryScope segment, WriteAuthority authority, boolean closes) {
    var policy = engine.writePolicies().forScope(segment);
    if (!policy.mayAdmit(authority)) {
      throw new ResolutionRefusedException(
          "authority " + authority + " may not write in this scope (" + policy.describe() + ")");
    }
    if (closes && !policy.maySupersede(authority)) {
      throw new ResolutionRefusedException(
          "authority "
              + authority
              + " may not supersede in this scope ("
              + policy.describe()
              + ")");
    }
  }

  /** Whether accepting the proposal closes a record: a SUPERSEDE or an INVALIDATE. */
  private static boolean closes(ProposedGeneration proposal) {
    return proposal.changes().stream()
        .anyMatch(
            c ->
                c.operation() == Change.Operation.SUPERSEDE
                    || c.operation() == Change.Operation.INVALIDATE);
  }

  private ReviewResolution closing(
      ReviewResolution.Action action, Principal who, WriteAuthority authority, String reason) {
    return new ReviewResolution(action, who.id(), authority, clock.instant(), reason);
  }

  /** Applies the changes in order; called holding the write lock, after the precondition held. */
  private Acceptance commit(
      Principal who,
      MemoryScope segment,
      ProposedGeneration proposal,
      List<Optional<MemoryRecord>> records,
      Function<String, float[]> lookup,
      ReviewResolution closing,
      List<String> closed) {
    var id = proposal.id();
    var now = clock.instant();
    var applied = new ArrayList<Applied>(proposal.changes().size());
    var changes = proposal.changes();
    for (var i = 0; i < changes.size(); i++) {
      var change = changes.get(i);
      try {
        applied.add(apply(who, segment, id, i, change, records.get(i), lookup, closed));
      } catch (RuntimeException e) {
        var failed =
            "proposal "
                + id
                + " PARTIALLY accepted by "
                + who.id()
                + ": "
                + i
                + " of "
                + changes.size()
                + " changes applied; change "
                + i
                + " ("
                + change.operation()
                + ") failed: ";
        // The journal and the review item say only the exception's kind (#686): its message is
        // the engine's text and may name any record, which no reader's view could tell apart
        // from the format around it. The caller that accepted is handed the message.
        var detail = failed + e.getClass().getSimpleName();
        engine.journalProposalAccepted(segment, id, detail, now, List.of());
        // The proposal is no longer held, so its item is closed too, saying what happened.
        engine.closeProposalReview(
            segment,
            id,
            new ReviewResolution(
                closing.action(), closing.by(), closing.authority(), closing.at(), detail));
        throw new AcceptanceIncompleteException(failed + e.getMessage(), applied, e);
      }
    }
    engine.journalProposalAccepted(
        segment, id, detailOf(who, proposal, applied), now, namedBy(proposal, applied));
    engine.closeProposalReview(segment, id, closing);
    return new Acceptance(
        id, proposal.basis(), who.id(), applied, Generation.of(engine, segment).stateHash());
  }

  private Applied apply(
      Principal who,
      MemoryScope segment,
      String proposalId,
      int index,
      Change change,
      Optional<MemoryRecord> record,
      Function<String, float[]> lookup,
      List<String> retiredHere) {
    var now = clock.instant();
    return switch (change.operation()) {
      case ADD -> {
        // The proposal's records are the engine's (CONSOLIDATION, the proposal stamped).
        var decision =
            secured.admitDerived(
                engineToken, who, record.orElseThrow(), lookup, settings, governor, now, null);
        yield new Applied(
            index,
            change.operation(),
            change.target(),
            record.map(MemoryRecord::id),
            name(decision));
      }
      case SUPERSEDE -> {
        if (change.survivor().isPresent()) {
          // Closed in favour of a record the segment already holds (#28's duplicate merge), as
          // Compaction.deduplicate retires a restatement: SUPERSEDED, caused by the survivor's
          // content, naming it; nothing is written in its place.
          var survivorId = change.survivor().get();
          var survivor = engine.get(segment, survivorId).orElseThrow();
          var claim =
              InvalidationClaim.causedBy(
                      now, InvalidationReason.SUPERSEDED, survivor.contentHash(), who.id(), now)
                  .withProvenance(proposalId);
          var closed =
              secured.retireInFavourOf(
                  who, segment, change.target().orElseThrow(), survivorId, claim);
          if (closed) {
            retiredHere.add(change.target().orElseThrow());
          }
          // Kept under compaction's rule (a pin, or trust above the survivor's) says why.
          var kept =
              closed
                  ? null
                  : engine
                      .get(segment, change.target().orElseThrow())
                      .filter(target -> target.validity().isOpenValidity())
                      .map(
                          target ->
                              com.integrallis.memory.core.MemoryStore.compactionKeeps(
                                  target,
                                  com.integrallis.memory.api.provenance.Trust.of(
                                      survivor.metadata())))
                      .orElse(null);
          yield new Applied(
              index,
              change.operation(),
              change.target(),
              Optional.empty(),
              closed
                  ? "superseded by " + survivorId
                  : kept == com.integrallis.memory.core.MemoryStore.CompactionRetirement.KEPT_PINNED
                      ? "not applied: kept, pinned"
                      : kept != null
                          ? "not applied: kept, its trust is above the survivor's"
                          : "not found");
        }
        var decision =
            secured.supersedeDerived(
                engineToken,
                who,
                segment,
                change.target().orElseThrow(),
                null,
                record.orElseThrow(),
                lookup,
                settings,
                governor,
                now);
        yield new Applied(
            index,
            change.operation(),
            change.target(),
            record.map(MemoryRecord::id),
            name(decision));
      }
      case INVALIDATE -> {
        // The cited inputs say the target no longer holds; nothing replaces it.
        var claim =
            InvalidationClaim.of(now, InvalidationReason.CONTRADICTED, who.id(), now)
                .withProvenance(proposalId);
        var closed = secured.invalidate(who, segment, change.target().orElseThrow(), claim);
        if (closed) {
          retiredHere.add(change.target().orElseThrow());
        }
        yield new Applied(
            index,
            change.operation(),
            change.target(),
            Optional.empty(),
            closed ? "invalidated" : "not found");
      }
      case VERIFY -> {
        var target = change.target().orElseThrow();
        var existing = engine.get(segment, target).orElseThrow();
        // A consolidation confirms; it does not raise a memory's standing. The trust conferred is
        // the trust the memory already has.
        var verification =
            new Verification(
                who.id(),
                now,
                Trust.of(existing.metadata()),
                Optional.of(
                    "proposal "
                        + proposalId
                        + " ("
                        + change.deliberation().stage()
                        + "): "
                        + change.deliberation().rationale()));
        var verified = secured.verify(who, segment, target, verification);
        yield new Applied(
            index,
            change.operation(),
            change.target(),
            Optional.empty(),
            verified.isPresent() ? "verified" : "not found");
      }
    };
  }

  /**
   * Every check that can be made before the first write, so a refusal applies nothing: the write
   * policy for consolidation, each record the proposal reaches, and the never-delete rules.
   */
  private void preflight(
      Principal who,
      ProposedGeneration proposal,
      List<Optional<MemoryRecord>> records,
      Generation current) {
    var changes = proposal.changes();
    if (changes.isEmpty()) {
      return;
    }
    var policy = engine.writePolicies().forScope(proposal.scope());
    if (!policy.mayAdmit(WriteAuthority.CONSOLIDATION)) {
      throw new ProposalRefusedException(
          "authority CONSOLIDATION may not write in this scope (" + policy.describe() + ")");
    }
    if (closes(proposal) && !policy.maySupersede(WriteAuthority.CONSOLIDATION)) {
      throw new ProposalRefusedException(
          "authority CONSOLIDATION may not supersede in this scope (" + policy.describe() + ")");
    }
    var closed = new HashSet<String>();
    var written = new HashSet<String>();
    // Every target the proposal closes, so a survivor one change keeps cannot be one another
    // closes.
    var closedByAny = new HashSet<String>();
    for (var change : changes) {
      if (change.operation() != Change.Operation.VERIFY) {
        change.target().ifPresent(closedByAny::add);
      }
    }
    for (var i = 0; i < changes.size(); i++) {
      var change = changes.get(i);
      var where = "change " + i + " (" + change.operation() + ")";
      if (change.target().isPresent()) {
        var targetId = change.target().get();
        var target =
            current
                .record(targetId)
                .orElseThrow(
                    () ->
                        new ProposalRefusedException(
                            where + " targets " + targetId + ", which the segment does not hold"));
        if (!secured.ownsOrShared(who, target.scope())
            || !secured.permits(
                who, target, com.integrallis.memory.api.security.Permission.WRITE)) {
          throw new ProposalRefusedException(
              where + " targets " + targetId + ", which " + who.id() + " may not write");
        }
        var closing = change.operation() != Change.Operation.VERIFY;
        if (closing && !target.validity().isOpenValidity()) {
          throw new ProposalRefusedException(where + " closes " + targetId + ", already closed");
        }
        if (closing && !closed.add(targetId)) {
          throw new ProposalRefusedException(where + " closes " + targetId + " a second time");
        }
      }
      if (change.survivor().isPresent()) {
        var survivorId = change.survivor().get();
        var survivor =
            current
                .record(survivorId)
                .orElseThrow(
                    () ->
                        new ProposalRefusedException(
                            where + " keeps " + survivorId + ", which the segment does not hold"));
        if (!survivor.validity().isOpenValidity() || !survivor.validity().isCurrentRecord()) {
          throw new ProposalRefusedException(where + " keeps " + survivorId + ", already closed");
        }
        if (closedByAny.contains(survivorId)) {
          throw new ProposalRefusedException(
              where + " keeps " + survivorId + ", which the proposal also closes");
        }
        if (!secured.ownsOrShared(who, survivor.scope())
            || !secured.permits(
                who, survivor, com.integrallis.memory.api.security.Permission.READ)) {
          throw new ProposalRefusedException(
              where + " keeps " + survivorId + ", which " + who.id() + " may not reach");
        }
      }
      if (records.get(i).isPresent()) {
        var record = records.get(i).get();
        // An admission under an id the segment holds would overwrite that record: a loss.
        if (current.record(record.id()).isPresent() || !written.add(record.id())) {
          throw new ProposalRefusedException(
              where
                  + " writes "
                  + record.id()
                  + ", an id already in use; it would replace a record");
        }
        if (!secured.ownsOrShared(who, record.scope())) {
          throw new ProposalRefusedException(
              where + " writes into " + record.scope().segmentKey() + " for another agent");
        }
        if (!secured.permits(who, record, com.integrallis.memory.api.security.Permission.WRITE)) {
          throw new ProposalRefusedException(
              where + " writes " + record.id() + ", which " + who.id() + " may not write");
        }
        secured.requireComponents(record.scope(), record.id());
      }
    }
  }

  private Optional<ProposedGeneration> held(MemoryScope scope, String id) {
    Objects.requireNonNull(id, "id");
    return cadence.proposal(id).filter(proposal -> proposal.scope().sameSegment(scope));
  }

  /** The record as acceptance writes it: consolidation's authority, and the proposal named. */
  private static MemoryRecord stamped(MemoryRecord record, String proposalId) {
    return record
        .withMetadata(WriteAuthority.KEY, WriteAuthority.CONSOLIDATION.name())
        .withMetadata(PROPOSAL_KEY, proposalId);
  }

  private static String name(AdmissionDecision decision) {
    return decision.getClass().getSimpleName();
  }

  /**
   * Every record id {@link #detailOf} names (#686): each change's target and the survivor a merge
   * kept, and each record a change wrote.
   */
  private static List<String> namedBy(ProposedGeneration proposal, List<Applied> applied) {
    var ids = new java.util.LinkedHashSet<String>();
    for (var change : proposal.changes()) {
      change.target().ifPresent(ids::add);
      change.survivor().ifPresent(ids::add);
    }
    for (var each : applied) {
      each.target().ifPresent(ids::add);
      each.recordId().ifPresent(ids::add);
    }
    return List.copyOf(ids);
  }

  private static String detailOf(
      Principal who, ProposedGeneration proposal, List<Applied> applied) {
    var out = new StringBuilder(128);
    out.append("proposal ")
        .append(proposal.id())
        .append(" accepted by ")
        .append(who.id())
        .append(" at state ")
        .append(proposal.basis().state().orElse("?"))
        .append(": ")
        .append(applied.size())
        .append(applied.size() == 1 ? " change" : " changes");
    for (var each : applied) {
      out.append("; ").append(each.operation());
      each.target().ifPresent(t -> out.append(' ').append(t));
      each.recordId().ifPresent(r -> out.append(" -> ").append(r));
      out.append(' ').append(each.outcome());
    }
    return out.toString();
  }

  private void requireReader(Principal who, MemoryScope scope, String what) {
    requireActsFor(who, scope, what);
    secured.requireNotIsolatedAgent(who, scope, what + " " + scope.segmentKey());
  }

  private void requireReviewer(Principal who, MemoryScope scope, String what) {
    requireReader(who, scope, what);
    if (secured.attachments().modeFor(who, scope).orElse(null) == AccessMode.READ_ONLY) {
      throw new SecuredMemoryStore.ReadOnlyAttachmentException(who, scope);
    }
  }

  /** The facade's rule (#83): the caller is the segment's user, or acts for it, in its tenant. */
  static void requireActsFor(Principal who, MemoryScope scope, String what) {
    var self = who.type() == PrincipalType.USER && who.id().equals(scope.scopeId());
    if (!who.tenantId().equals(scope.tenantId()) || !(self || who.canActFor(scope.scopeId()))) {
      throw new SecuredMemoryStore.AccessDeniedException(who, what + " " + scope.segmentKey());
    }
  }
}
