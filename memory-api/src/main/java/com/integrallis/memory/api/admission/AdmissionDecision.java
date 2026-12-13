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
package com.integrallis.memory.api.admission;

import com.integrallis.memory.api.model.MemoryRecord;
import java.util.List;

/**
 * What admission decided about one candidate memory.
 *
 * <p>Decisions are data rather than side effects so that an observer — a metrics sink, an audit
 * log, or an external governance process — can see what happened and why without the pipeline
 * knowing any of them exist.
 */
public sealed interface AdmissionDecision {

  /** The candidate the decision is about. */
  MemoryRecord candidate();

  /**
   * Whose authority the write carried (#22), read from the candidate; empty when the write reached
   * admission without one (only internal paths below the secured surface can do that).
   */
  default java.util.Optional<com.integrallis.memory.api.provenance.WriteAuthority> authority() {
    return com.integrallis.memory.api.provenance.WriteAuthority.of(candidate().metadata());
  }

  /** Nothing in the store objected; the candidate was written. */
  record Admitted(MemoryRecord candidate) implements AdmissionDecision {}

  /**
   * The segment already holds this exact content; the candidate was not written again.
   *
   * <p>Nothing raw is lost — the bytes already exist under {@code existingId}.
   */
  record ExactDuplicate(MemoryRecord candidate, String existingId) implements AdmissionDecision {}

  /**
   * The candidate contradicts an existing memory: same subject and predicate, different content.
   *
   * <p>Both survive. The candidate is written as the current belief; the existing memory is
   * invalidated by claim — readable as of the time it was believed, never deleted.
   *
   * @param invalidatedId the incumbent adjudication picked and closed
   * @param alsoClosed other readings on the same key the candidate closed with it, by the same
   *     claim: under speaker-precedence a user's correction closes the held assistant claim beside
   *     the user's earlier one (#269). Empty otherwise. Everything that reacts to what a
   *     contradiction retired reads {@link #closedIds()}.
   */
  record Contradicts(MemoryRecord candidate, String invalidatedId, List<String> alsoClosed)
      implements AdmissionDecision {

    public Contradicts {
      alsoClosed = List.copyOf(alsoClosed);
    }

    /** A contradiction that closed only the incumbent. */
    public Contradicts(MemoryRecord candidate, String invalidatedId) {
      this(candidate, invalidatedId, List.of());
    }

    /** Every reading the candidate closed: the incumbent, then {@link #alsoClosed()}. */
    public List<String> closedIds() {
      var out = new java.util.ArrayList<String>();
      out.add(invalidatedId);
      out.addAll(alsoClosed);
      return List.copyOf(out);
    }
  }

  /**
   * The candidate contradicts a memory it is not trusted enough to overturn.
   *
   * <p>Both survive and <b>neither is retired</b>. The candidate is written, because refusing it
   * would discard raw memory and this store never does that; the incumbent keeps its validity,
   * because letting a less-trusted claim close it is precisely the attack. The segment is left
   * holding two claims that disagree, which is the honest state — something asserted this, we
   * recorded it, and we did not believe it over what we had.
   *
   * <p>This is the difference between "the newest claim wins" and "the newest claim wins among
   * equals". The first is what every shipping system does and what MINJA-class attacks exploit by
   * writing last; the second costs an attacker the trust level they cannot forge.
   *
   * @param candidate the claim that was written but did not take effect as the current belief
   * @param unseatedId the incumbent it failed to retire
   * @param candidateTrust what the candidate brought
   * @param incumbentTrust what it needed to beat
   */
  record ContradictsUntrusted(
      MemoryRecord candidate,
      String unseatedId,
      com.integrallis.memory.api.provenance.Trust candidateTrust,
      com.integrallis.memory.api.provenance.Trust incumbentTrust)
      implements AdmissionDecision {}

  /**
   * The candidate closely resembles an existing memory but was admitted anyway.
   *
   * <p>Consolidation is a curation decision to be made later with more evidence; dropping the new
   * phrasing at admission would silently discard raw memory.
   */
  record NearDuplicate(MemoryRecord candidate, String existingId, double similarity)
      implements AdmissionDecision {}

  /**
   * A candidate on an incumbent's claim key that the update gate did not let supersede: the caller
   * sent no {@code updateSignal=true} metadata, the incumbent has no stored vector, or the measured
   * cosine similarity between the two is below the gate's threshold. {@code similarity} is the
   * measured value, or NaN when the incumbent had no vector. The candidate is written beside the
   * incumbent, which keeps its validity, and is routed to review (#70).
   */
  record PossibleUpdate(
      MemoryRecord candidate, String incumbentId, double similarity, String reason)
      implements AdmissionDecision {}

  /**
   * The scope's write policy does not let this authority admit (#22); nothing was stored.
   *
   * <p>The one decision that stores nothing new. It is not a loss of raw memory in the sense the
   * other decisions avoid: the write was never the store's to keep, because no one with the
   * authority to write here made it. The refusal itself is journalled.
   *
   * @param candidate the refused candidate
   * @param reason why, for the journal's detail
   * @param otherId the stored record the refusal names, when its reason names one (a semantic
   *     near-duplicate's original): journalled as the line's {@code otherId}, so a reader who may
   *     not read that record is not shown the line (review of #669). A reason never names a record
   *     that is not here
   */
  record Refused(MemoryRecord candidate, String reason, java.util.Optional<String> otherId)
      implements AdmissionDecision {

    public Refused {
      java.util.Objects.requireNonNull(otherId, "otherId");
    }

    /**
     * A refusal naming no other record.
     *
     * @param candidate the refused candidate
     * @param reason why
     */
    public Refused(MemoryRecord candidate, String reason) {
      this(candidate, reason, java.util.Optional.empty());
    }
  }

  /**
   * The candidate contradicts a memory, and its authority may admit here but may not supersede
   * (#22). As with {@link ContradictsUntrusted}, both survive and the incumbent keeps its validity.
   */
  record SupersessionDenied(
      MemoryRecord candidate,
      String unseatedId,
      com.integrallis.memory.api.provenance.WriteAuthority deniedAuthority)
      implements AdmissionDecision {}

  /**
   * The candidate contradicts a memory a user asserted, and is itself assistant-asserted, under
   * {@code attribution=speaker-precedence} (#269). As with {@link ContradictsUntrusted}, both
   * survive and the incumbent keeps its validity; the contradiction goes to review. No trust level
   * is read or changed: the speaker, recorded under {@code assertedBy}, decides.
   *
   * @param candidate the assistant's claim, written beside the incumbent
   * @param unseatedId the user's claim it did not override
   */
  record SpeakerPrecedenceHeld(MemoryRecord candidate, String unseatedId)
      implements AdmissionDecision {}

  /**
   * An authenticated lower-ranked author contradicted a higher-ranked author (#464). The candidate
   * is stored for review even when the ordinary conflict queue is disabled. Rank zero is highest;
   * neither trust nor authority is changed.
   */
  record RoleOutranked(
      MemoryRecord candidate, String incumbentId, int candidateRank, int incumbentRank)
      implements AdmissionDecision {}
}
