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
package com.integrallis.memory.core.dreaming;

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.model.MemoryRecord;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Objects;

/**
 * Acceptance of a proposal was refused because the segment is no longer at the proposal's basis
 * (#29), or because another caller already accepted or rejected it. Nothing was applied.
 *
 * <p>The message names what changed: the state hash the proposal expected and the one the segment
 * has now, the record count before and after, the journal lines written since the basis's last
 * sequence (outcome and record), and the cited records whose content hash moved. {@link
 * #currentState()} is the hash a caller re-dreams against; it is the {@link Generation#stateHash()}
 * read under the store's write lock at the moment of refusal.
 */
public final class StaleProposalException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  private static final int LISTED = 8;

  private final String proposalId;
  private final String currentState;

  private StaleProposalException(String proposalId, String currentState, String message) {
    super(message);
    this.proposalId = proposalId;
    this.currentState = currentState;
  }

  /** The segment moved between the proposal's basis and {@code current}. */
  public static StaleProposalException moved(ProposedGeneration proposal, Generation current) {
    Objects.requireNonNull(proposal, "proposal");
    Objects.requireNonNull(current, "current");
    var basis = proposal.basis();
    var state = current.stateHash();
    var out = new StringBuilder(256);
    out.append("proposal ")
        .append(proposal.id())
        .append(" is stale: the segment moved since it was computed (state ")
        .append(basis.state().orElse("unrecorded"))
        .append(" -> ")
        .append(state)
        .append("); records ")
        .append(basis.records())
        .append(" -> ")
        .append(current.records().size());
    if (current.journal().isPresent()) {
      var since = basis.sequence().orElse(-1L);
      var written = new ArrayList<String>();
      for (var entry : current.writtenEntries()) {
        if (entry.sequence() > since) {
          written.add(describe(entry));
        }
      }
      out.append("; ")
          .append(written.size())
          .append(" journal line(s) written since ")
          .append(basis.sequence().isPresent() ? "seq " + since : "the start");
      if (!written.isEmpty()) {
        out.append(": ").append(listed(written));
      }
    }
    var moved = new LinkedHashSet<String>();
    for (var change : proposal.changes()) {
      for (var input : change.deliberation().inputs()) {
        if (input instanceof Citation.RecordInput cited
            && !current
                .record(cited.recordId())
                .map(MemoryRecord::contentHash)
                .filter(cited.contentHash()::equals)
                .isPresent()) {
          moved.add(cited.recordId());
        }
      }
    }
    if (!moved.isEmpty()) {
      out.append("; cited records changed or gone: ").append(listed(new ArrayList<>(moved)));
    }
    out.append(". Nothing was applied; dream again over the current generation.");
    return new StaleProposalException(proposal.id(), state, out.toString());
  }

  /**
   * The proposal is no longer held: another caller accepted or rejected it first, or it was dropped
   * to stay within the cadence's retention.
   */
  public static StaleProposalException decided(String proposalId, Generation current) {
    Objects.requireNonNull(proposalId, "proposalId");
    var state = current.stateHash();
    return new StaleProposalException(
        proposalId,
        state,
        "proposal "
            + proposalId
            + " is no longer held: another caller accepted or rejected it first (state now "
            + state
            + "). Nothing was applied.");
  }

  /** The id of the proposal whose acceptance was refused. */
  public String proposalId() {
    return proposalId;
  }

  /** The segment's {@link Generation#stateHash()} when acceptance was refused. */
  public String currentState() {
    return currentState;
  }

  private static String describe(AdmissionJournal.Entry entry) {
    return entry.outcome() + " " + entry.recordId() + " (seq " + entry.sequence() + ")";
  }

  private static String listed(java.util.List<String> items) {
    if (items.size() <= LISTED) {
      return String.join(", ", items);
    }
    return String.join(", ", items.subList(0, LISTED))
        + " and "
        + (items.size() - LISTED)
        + " more";
  }
}
