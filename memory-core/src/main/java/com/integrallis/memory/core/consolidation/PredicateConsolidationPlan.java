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
package com.integrallis.memory.core.consolidation;

import com.integrallis.memory.api.model.MemoryScope;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * What a predicate consolidation pass would do to a scope, computed without doing any of it (#54).
 *
 * <p>A value, so it can be printed, compared, stored beside a measurement or handed to a reviewer.
 * Producing one changes nothing; {@code MemoryStore.applyPredicateConsolidation} is the separate,
 * explicit call that acts on it, and it refuses a plan whose {@link #fingerprint} no longer matches
 * the scope.
 *
 * @param id the plan's name, derived from the fingerprint and the signal, so the same scope under
 *     the same signal always yields the same id
 * @param scope the segment the plan was computed over
 * @param signal what proposed the merges, in the caller's words — recorded beside the result
 * @param fingerprint SHA-256 over every claim in the scope as read; the compare-and-set
 *     precondition an application checks
 * @param merges the proposed predicate merges, each with its evidence
 * @param moves every claim whose {@code (subject, predicate)} key would change
 * @param newlyFiring supersessions a replay under the merged keys produces that the replay under
 *     the separate keys does not
 * @param stoppedFiring supersessions the replay under the separate keys produces that the merged
 *     replay no longer does, because a claim from another spelling now sits between the two
 * @param totals scope-wide counts before and after, which is where fragmentation shows
 * @param erasureEpoch the segment's erasure epoch captured before the plan read the segment (#317,
 *     #340); applying refuses the plan if the segment has been erased since
 */
public record PredicateConsolidationPlan(
    String id,
    MemoryScope scope,
    String signal,
    String fingerprint,
    List<Merge> merges,
    List<KeyMove> moves,
    List<Supersession> newlyFiring,
    List<Supersession> stoppedFiring,
    Totals totals,
    long erasureEpoch) {

  public PredicateConsolidationPlan {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(signal, "signal");
    Objects.requireNonNull(fingerprint, "fingerprint");
    merges = List.copyOf(merges);
    moves = List.copyOf(moves);
    newlyFiring = List.copyOf(newlyFiring);
    stoppedFiring = List.copyOf(stoppedFiring);
    Objects.requireNonNull(totals, "totals");
  }

  /** Whether the pass found nothing to propose. */
  public boolean isEmpty() {
    return merges.isEmpty();
  }

  /**
   * One proposed merge: several spellings of a relation, folded onto one.
   *
   * @param target the spelling every member moves to — the member with the most claims, ties broken
   *     alphabetically, so the plan never invents a predicate the scope has not used
   * @param members every spelling in the group, the target included, with its own counts
   * @param signalEdges the pairs the signal itself proposed, as {@code a -> b}; a group larger than
   *     two is their transitive closure, and these say which links were direct
   * @param sharedSubjects subjects holding claims under two or more members — the keys that
   *     collide, and so the places a supersession can change
   * @param keysBefore distinct {@code (subject, predicate)} keys across the members now
   * @param keysAfter distinct keys once merged — one per subject
   */
  public record Merge(
      String target,
      List<Member> members,
      List<String> signalEdges,
      int sharedSubjects,
      int keysBefore,
      int keysAfter) {

    public Merge {
      Objects.requireNonNull(target, "target");
      members = List.copyOf(members);
      signalEdges = List.copyOf(signalEdges);
    }
  }

  /**
   * One spelling in a merge, and the evidence it carries.
   *
   * @param predicate the spelling
   * @param claims claim records stored under it, every version included
   * @param subjects distinct subjects it is used with
   */
  public record Member(String predicate, int claims, int subjects) {

    public Member {
      Objects.requireNonNull(predicate, "predicate");
    }
  }

  /**
   * A claim whose key would change: {@code (subject, from)} becomes {@code (subject, to)}.
   *
   * @param recordId the claim record
   * @param subject its subject, unchanged
   * @param from its predicate now
   * @param to its predicate once merged
   */
  public record KeyMove(String recordId, String subject, String from, String to) {

    public KeyMove {
      Objects.requireNonNull(recordId, "recordId");
      Objects.requireNonNull(subject, "subject");
      Objects.requireNonNull(from, "from");
      Objects.requireNonNull(to, "to");
    }
  }

  /**
   * One supersession, earlier claim to later claim, under one subject.
   *
   * @param subject the subject both claims are about
   * @param earlierId the claim whose validity the later one bounds
   * @param earlierPredicate the earlier claim's predicate as stored, so a reviewer sees which
   *     spellings the pair crosses
   * @param laterId the claim that bounds it
   * @param laterPredicate the later claim's predicate as stored
   */
  public record Supersession(
      String subject,
      String earlierId,
      String earlierPredicate,
      String laterId,
      String laterPredicate) {

    public Supersession {
      Objects.requireNonNull(subject, "subject");
      Objects.requireNonNull(earlierId, "earlierId");
      Objects.requireNonNull(earlierPredicate, "earlierPredicate");
      Objects.requireNonNull(laterId, "laterId");
      Objects.requireNonNull(laterPredicate, "laterPredicate");
    }
  }

  /**
   * Scope-wide counts.
   *
   * @param claims claim records considered
   * @param predicatesBefore distinct predicates among them now
   * @param predicatesAfter distinct predicates once every merge is applied
   * @param keysBefore distinct {@code (subject, predicate)} keys now
   * @param keysAfter distinct keys once every merge is applied
   * @param skippedUnderReview claims left out because a review item holds them open (#84): moving
   *     one would orphan its review item
   */
  public record Totals(
      int claims,
      int predicatesBefore,
      int predicatesAfter,
      int keysBefore,
      int keysAfter,
      int skippedUnderReview) {}

  /**
   * What applying or reverting a plan did.
   *
   * @param planId the plan acted on
   * @param versions old record id to the id of the version that replaced it
   * @param supersessionsFired the newly firing supersessions written (zero on a revert)
   */
  public record Outcome(String planId, Map<String, String> versions, int supersessionsFired) {

    public Outcome {
      Objects.requireNonNull(planId, "planId");
      versions = Map.copyOf(versions);
    }
  }

  /** A plain-text report, one line per finding, for a reviewer or a result file. */
  public String render() {
    var out = new StringBuilder(256);
    out.append("predicate consolidation ")
        .append(id)
        .append(" (dry run) scope=")
        .append(scope.segmentKey())
        .append(" signal=")
        .append(signal)
        .append('\n')
        .append("claims=")
        .append(totals.claims())
        .append(" predicates ")
        .append(totals.predicatesBefore())
        .append(" -> ")
        .append(totals.predicatesAfter())
        .append(" keys ")
        .append(totals.keysBefore())
        .append(" -> ")
        .append(totals.keysAfter())
        .append(" skippedUnderReview=")
        .append(totals.skippedUnderReview())
        .append('\n');
    for (var merge : merges) {
      out.append("merge -> ").append(merge.target()).append(':');
      for (var member : merge.members()) {
        out.append(' ')
            .append(member.predicate())
            .append(" (claims=")
            .append(member.claims())
            .append(", subjects=")
            .append(member.subjects())
            .append(')');
      }
      out.append(" sharedSubjects=")
          .append(merge.sharedSubjects())
          .append(" keys ")
          .append(merge.keysBefore())
          .append(" -> ")
          .append(merge.keysAfter())
          .append(" edges=")
          .append(merge.signalEdges())
          .append('\n');
    }
    out.append("moves=").append(moves.size()).append('\n');
    for (var s : newlyFiring) {
      out.append("newly fires: ").append(describe(s)).append('\n');
    }
    for (var s : stoppedFiring) {
      out.append("stops firing: ").append(describe(s)).append('\n');
    }
    return out.toString();
  }

  private static String describe(Supersession s) {
    return s.subject()
        + ": "
        + s.earlierId()
        + " ("
        + s.earlierPredicate()
        + ") superseded by "
        + s.laterId()
        + " ("
        + s.laterPredicate()
        + ")";
  }
}
