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
 * inferred record awaiting approval. While an item is open its candidate is not recalled.
 *
 * @param incumbentId the claim a conflict's candidate contradicts; empty for an inferred record
 * @param derivedFrom the records an inferred candidate was derived from; empty for a conflict
 * @param evidence why it was queued, in the detector's words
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
    Optional<ReviewResolution> resolution) {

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
    INFERRED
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
        Optional.of(how));
  }
}
