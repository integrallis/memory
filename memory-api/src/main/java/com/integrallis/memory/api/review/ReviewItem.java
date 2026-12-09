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
package com.integrallis.memory.api.review;

import com.integrallis.memory.api.model.MemoryScope;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Something admission did not settle on its own and a person should (#84): a conflict left standing
 * — a claim not trusted enough, or not authorised, to supersede the one it contradicts — or an
 * inferred record awaiting approval — or a dreamed proposal awaiting acceptance (#29). While an
 * item is open its candidate is not recalled.
 *
 * <p>A {@link Kind#PROPOSAL} item is the queue's index entry for a proposal, not a copy of it: its
 * {@code candidateId} is the proposal id, the proposal itself stays where dreaming keeps it, and
 * resolving the item accepts or rejects that proposal on its own compare-and-set path.
 *
 * @param candidateId the record awaiting review; for a proposal, the proposal's id
 * @param incumbentId the claim a conflict's candidate contradicts; empty for an inferred record and
 *     for a proposal
 * @param derivedFrom the records an inferred candidate was derived from, or the records a
 *     proposal's changes act on; empty for a conflict
 * @param evidence why it was queued, in the detector's words
 * @param namedIds every record id {@code evidence} names (#685): what the review queue checks
 *     before it shows the evidence to a reader who may not read every record. Empty when the writer
 *     did not say, as on every item raised before it existed; a present, empty list says the
 *     evidence names no record
 */
public record ReviewItem(
    String id,
    MemoryScope segment,
    Kind kind,
    String candidateId,
    Optional<String> incumbentId,
    List<String> derivedFrom,
    String evidence,
    Status status,
    Instant createdAt,
    Optional<ReviewResolution> resolution,
    Optional<List<String>> namedIds) {

  /** What kind of thing awaits review. */
  public enum Kind {
    /**
     * Two claims about the same subject and predicate disagree, and admission left both standing.
     */
    CONFLICT,
    /**
     * A record this system inferred from others (its {@code derivedFrom}), awaiting approval. It
     * has no incumbent, so it is accepted, kept or dismissed; KEEP_INCUMBENT does not apply.
     */
    INFERRED,
    /**
     * A dreamed proposal (#29): a set of changes computed against one generation of the segment,
     * accepted whole as a compare-and-set or rejected whole. ACCEPT_CANDIDATE accepts it;
     * KEEP_INCUMBENT and DISMISS reject it, keeping the current generation; KEEP_BOTH does not
     * apply.
     */
    PROPOSAL,
    /**
     * A derived record whose source was retired while it stayed current (#267). The candidate is
     * the derived record, {@code derivedFrom} its sources; accepting or keeping it clears the mark,
     * dismissing it retires it.
     */
    STALE_SOURCE,
    /**
     * A predicate consolidation plan (#54): relations proposed to be folded under one key, computed
     * as a dry run against one fingerprint of the segment. The candidate is the plan id, {@code
     * derivedFrom} the claims it would move. ACCEPT_CANDIDATE applies it as a compare-and-set (a
     * segment that moved since refuses it and the item stays open); DISMISS and KEEP_INCUMBENT
     * discard it, writing nothing; KEEP_BOTH does not apply.
     */
    PREDICATE_CONSOLIDATION
  }

  /** Whether the item still awaits a decision. */
  public enum Status {
    OPEN,
    RESOLVED
  }

  public ReviewItem {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(segment, "segment");
    Objects.requireNonNull(kind, "kind");
    Objects.requireNonNull(candidateId, "candidateId");
    Objects.requireNonNull(incumbentId, "incumbentId");
    derivedFrom = derivedFrom == null ? List.of() : List.copyOf(derivedFrom);
    evidence = evidence == null ? "" : evidence;
    Objects.requireNonNull(status, "status");
    Objects.requireNonNull(createdAt, "createdAt");
    Objects.requireNonNull(resolution, "resolution");
    namedIds = Objects.requireNonNull(namedIds, "namedIds").map(List::copyOf);
  }

  /** An item that does not say which records its evidence names: one raised before #685. */
  public ReviewItem(
      String id,
      MemoryScope segment,
      Kind kind,
      String candidateId,
      Optional<String> incumbentId,
      List<String> derivedFrom,
      String evidence,
      Status status,
      Instant createdAt,
      Optional<ReviewResolution> resolution) {
    this(
        id,
        segment,
        kind,
        candidateId,
        incumbentId,
        derivedFrom,
        evidence,
        status,
        createdAt,
        resolution,
        Optional.empty());
  }

  /** This item, saying its evidence names exactly {@code ids} (#685). */
  public ReviewItem naming(java.util.Collection<String> ids) {
    return new ReviewItem(
        id,
        segment,
        kind,
        candidateId,
        incumbentId,
        derivedFrom,
        evidence,
        status,
        createdAt,
        resolution,
        Optional.of(List.copyOf(ids)));
  }

  /** This item, settled. */
  public ReviewItem resolvedBy(ReviewResolution how) {
    return new ReviewItem(
        id,
        segment,
        kind,
        candidateId,
        incumbentId,
        derivedFrom,
        evidence,
        Status.RESOLVED,
        createdAt,
        Optional.of(how),
        namedIds);
  }
}
