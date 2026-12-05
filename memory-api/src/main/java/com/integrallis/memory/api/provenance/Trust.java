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
package com.integrallis.memory.api.provenance;

import java.util.Locale;
import java.util.Map;

/**
 * How much weight a memory's origin earns it, ordered from least to most.
 *
 * <p>Distinct from {@code Sensitivity}, which asks who may read a memory. This asks whether we
 * should believe it, and the two are independent: a leaked document can be highly sensitive and
 * entirely untrustworthy.
 *
 * <p><b>Why this exists.</b> Admission resolves a contradiction by recency — the later claim
 * supersedes the earlier one. That is correct when updates are honest and is an attacker's winning
 * move when they are not: MINJA-class attacks need no write access at all, only the ability to
 * induce the agent to write the poison itself, and they win by writing last. Every shipping system
 * shares this. Worse, the predicate canonicalisation added on 2026-09-05 made supersession
 * <em>more</em> effective — 109 distinct predicates became 63, so claims that previously failed to
 * collide now do — which widened the same hole in the course of fixing a different one.
 *
 * <p><b>What this deliberately is not.</b> Additive trust weighting on the retrieval score, which
 * was measured and rejected: at a shipped weight it was statistically indistinguishable from no
 * defence (p=0.80), and at a weight strong enough to matter it became a denial of service against
 * the system's own memory, taking recall of untrusted-but-correct evidence from 99.2% to 0.0%.
 * Trust here is a <em>gate on supersession</em> and a ceiling on derivation, not a term in a
 * ranking function.
 *
 * <p>Ordering is by ordinal, so comparisons are {@code compareTo}. Levels are deliberately few: a
 * scale with more rungs than a deployment can actually justify invites false precision.
 */
public enum Trust {

  /**
   * Origin unknown or known-hostile: retrieved from the open web, pasted by an anonymous caller.
   */
  UNTRUSTED,

  /** Asserted once by an identified but unverified source. The default for ordinary ingestion. */
  REPORTED,

  /**
   * Asserted independently by more than one source, or by a source with a record of being right.
   */
  CORROBORATED,

  /** From a system of record: an org chart, a payroll system, a signed document. */
  AUTHORITATIVE;

  /** Metadata key carrying a memory's trust. Absent means {@link #REPORTED}. */
  public static final String TRUST_KEY = "trust";

  /**
   * Metadata key naming what raised a memory above {@link #REPORTED} (#515 review): the
   * credentialed source that wrote it, the verifier whose verification raised it, or {@code
   * okf-import}. A memory above REPORTED without it was raised before raised trust was bound to a
   * credential, or by code that set trust directly.
   */
  public static final String RAISED_BY_KEY = "trustRaisedBy";

  /**
   * The trust a memory's metadata declares.
   *
   * @return the declared level, or {@link #REPORTED} when absent or unrecognised — an unreadable
   *     declaration must not silently become {@link #AUTHORITATIVE}, and equally must not become
   *     {@link #UNTRUSTED} and quarantine ordinary memories written before this existed
   */
  public static Trust of(Map<String, String> metadata) {
    if (metadata == null) {
      return REPORTED;
    }
    var declared = metadata.get(TRUST_KEY);
    if (declared == null || declared.isBlank()) {
      return REPORTED;
    }
    try {
      return valueOf(declared.trim().toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException unknown) {
      return REPORTED;
    }
  }

  /** Whether this level is at least {@code floor}. */
  public boolean atLeast(Trust floor) {
    return compareTo(floor) >= 0;
  }

  /**
   * The weaker of two levels.
   *
   * <p>The operation derivation needs. A summary of five trusted chunks and one untrusted chunk is
   * as trustworthy as its weakest source, because the untrusted sentence is now inside it and no
   * longer separable. Taking the maximum, or taking no view at all, is what makes a summariser a
   * laundering path: untrusted text goes in, an unmarked memory comes out, and the taint is gone
   * without anyone deciding it should be.
   */
  public Trust and(Trust other) {
    return compareTo(other) <= 0 ? this : other;
  }

  /** The level as it is written into metadata. */
  public String declared() {
    return name();
  }
}
