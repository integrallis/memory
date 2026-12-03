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

import com.integrallis.memory.api.model.MemoryScope;

/**
 * Whether a writer has exceeded their admission quota for a segment (#56).
 *
 * <p>A writer is the principal a scope names ({@link #writerOf}): for now the user the segment
 * belongs to, whose agents share its count. Never the {@code WriteAuthority} a write claims, which
 * the caller chooses and could change to get round the bound (#456 review), and not yet the agent:
 * an {@code agentId} is not authenticated, so a caller rotating it would be a fresh writer each
 * time (#475 review). Agents get their own count once agent identity is bound to a credential.
 *
 * <p>A quota is a last-line defence against injection: even an authority that is allowed to write
 * by the {@link WritePolicy} can be bounded in how many records it may add, so an attacker that
 * compromises one writer identity cannot fill the store before anyone notices.
 *
 * <p>The default is {@link #none()}: every writer is unbounded. A deployment that sets a quota
 * chooses the limit and the window. When the quota is exceeded the admission is refused with a
 * decision the journal records and the review queue may observe, so the refusal is not silent.
 *
 * <p>Quotas are checked after the write policy and before the dedup/contradiction stages, so a
 * record from an over-quota writer is refused before it ever reaches the index. The quota check
 * itself is lightweight: the store holds the counter under the write lock, so it is exact even when
 * many threads admit concurrently.
 */
public interface AdmissionQuota {

  /**
   * How every refusal reason a quota returns begins, so a surface can answer a quota refusal
   * differently from a write-policy one (the server answers 429, not 403).
   */
  String REFUSAL_PREFIX = "quota exceeded";

  /** Whether {@code reason}, a {@code Refused} decision's reason, is a quota refusal. */
  static boolean isQuotaRefusal(String reason) {
    return reason != null && reason.startsWith(REFUSAL_PREFIX);
  }

  /**
   * What this quota bounds, for {@code /config}: {@code none} for {@link #none()}; an
   * implementation says its limit and where its counters live.
   */
  default String describe() {
    return "custom " + getClass().getName();
  }

  /**
   * Whether this quota permits one more admission from {@code writer} into {@code scope}.
   *
   * @param writer the writing principal, as {@link #writerOf} names it
   * @param scope the segment the candidate targets
   * @return null when the quota is not exceeded; otherwise a refusal reason beginning with {@link
   *     #REFUSAL_PREFIX}
   */
  String mayAdmit(String writer, MemoryScope scope);

  /** Records that one admission from {@code writer} into {@code scope} wrote a record. */
  void record(String writer, MemoryScope scope);

  /**
   * The writer a scope names: {@code user:<scope id>}, the segment's owner, whichever agent the
   * scope also names.
   */
  static String writerOf(MemoryScope scope) {
    // TODO(#458 S1): key on agent:<id> once the agent identity is credential-bound. Until then an
    // unauthenticated agentId is caller-chosen, and keying on it would let rotation reset the
    // count.
    return "user:" + scope.scopeId();
  }

  /** Every writer is unbounded; the default everywhere. */
  static AdmissionQuota none() {
    return new AdmissionQuota() {
      @Override
      public String mayAdmit(String writer, MemoryScope scope) {
        return null;
      }

      @Override
      public void record(String writer, MemoryScope scope) {}

      @Override
      public String describe() {
        return "none";
      }
    };
  }
}
