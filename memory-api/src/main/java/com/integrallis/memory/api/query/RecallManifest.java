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
package com.integrallis.memory.api.query;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;

/**
 * What one recall served and why each other candidate it retrieved was left out (#519): the answer
 * to "what did the model see, and why was X missing?".
 *
 * <p>A candidate is a record one of the recall's retrievers returned. A record the index never
 * returned is not a candidate and is not listed: in particular, a record retired before {@code
 * validAt} (superseded, expired, retracted) is excluded inside the index by the time filter, which
 * {@link #validAt} and {@link #knownAt} record. A record the caller may not read is never named:
 * {@link #unreadable} counts the distinct ones that were candidates, and is reported to users and
 * operators only: for an agent it is empty, so an agent cannot probe whether other agents hold
 * matching memories (owner decision 2026-12-06). A candidate the store no longer holds (erased, or
 * removed between the index and the read) is neither named nor counted.
 *
 * <p>The manifest carries no content, only ids, versions and sizes. Nothing stores it: it is
 * computed per recall and handed to the caller, so it holds nothing an erasure would have to reach.
 *
 * @param requestHash SHA-256 of the canonical request: principal, scope, query, budget and filter
 *     as the caller gave them (not the evaluation time, and not whether the recall touched)
 * @param policyVersion SHA-256 of the recall policy in force: the retrieval settings, the reranker
 *     and its over-fetch, the deepening cap, the intent gate, the review queue, the isolation
 *     policy and the validator's id; {@code /api/v1/config} reports the running one
 * @param budget how many records the recall was asked for
 * @param evaluatedAt the instant the recall ran at
 * @param validAt the valid-time instant it read at (the caller's, or {@code evaluatedAt})
 * @param knownAt the transaction-time instant it read at (the caller's, or {@code evaluatedAt})
 * @param erasureEpoch the segment's erasure epoch when it ran
 * @param admitted what was served, in served order
 * @param excluded each readable candidate not served, with the rule that left it out
 * @param unreadable how many distinct candidates the caller may not read; empty when the caller is
 *     an agent, which is not told
 */
public record RecallManifest(
    String requestHash,
    String policyVersion,
    int budget,
    Instant evaluatedAt,
    Instant validAt,
    Instant knownAt,
    long erasureEpoch,
    List<Admitted> admitted,
    List<Excluded> excluded,
    java.util.OptionalInt unreadable) {

  /** Why a readable candidate was not served. */
  public enum Rule {
    /**
     * Not current as read: held for review, or not valid or not yet recorded at the instants the
     * recall read at. Retirement the index's time filter applies never reaches the candidates.
     */
    LIFECYCLE,
    /** Contradicted on read: the installed validator refuted it against its source of truth. */
    CONFLICT,
    /**
     * Outside what the recall had room for: ranked below the cut to {@link #budget}, over a grant's
     * cap, over the trust quota, or outside the requested page.
     */
    BUDGET,
    /** Removed by a request filter applied after retrieval (topics, entities). */
    FILTER
  }

  /**
   * A served record.
   *
   * @param id the record's id
   * @param typeId its memory type, the tier it was stored in
   * @param owner the agent whose record it is, or empty for one the segment shares
   * @param recordedAt when this version was recorded (transaction time)
   * @param version the content hash of the version served, as the caller was shown it
   * @param tokens its content's estimated token count, four characters to a token as {@code
   *     CharactersPerTokenEstimator} counts them
   */
  public record Admitted(
      String id, String typeId, String owner, Instant recordedAt, String version, int tokens) {
    public Admitted {
      Objects.requireNonNull(id, "id");
      Objects.requireNonNull(typeId, "typeId");
      owner = owner == null ? "" : owner;
      Objects.requireNonNull(recordedAt, "recordedAt");
      Objects.requireNonNull(version, "version");
    }
  }

  /**
   * A readable candidate that was not served.
   *
   * @param id the record's id
   * @param rule the rule that left it out
   * @param reason the stage, in words
   */
  public record Excluded(String id, Rule rule, String reason) {
    public Excluded {
      Objects.requireNonNull(id, "id");
      Objects.requireNonNull(rule, "rule");
      reason = reason == null ? "" : reason;
    }
  }

  public RecallManifest {
    Objects.requireNonNull(requestHash, "requestHash");
    Objects.requireNonNull(policyVersion, "policyVersion");
    Objects.requireNonNull(evaluatedAt, "evaluatedAt");
    Objects.requireNonNull(validAt, "validAt");
    Objects.requireNonNull(knownAt, "knownAt");
    admitted = List.copyOf(Objects.requireNonNull(admitted, "admitted"));
    excluded = List.copyOf(Objects.requireNonNull(excluded, "excluded"));
    unreadable = unreadable == null ? java.util.OptionalInt.empty() : unreadable;
    if (unreadable.isPresent() && unreadable.getAsInt() < 0) {
      throw new IllegalArgumentException("unreadable must not be negative: " + unreadable);
    }
  }

  /**
   * This manifest after a later stage served only {@code served} of what it admitted (a page, a
   * post-retrieval filter): every admitted record not among them moves to {@code excluded} with the
   * rule {@code leftOut} gives it, and the request hash becomes {@code requestHash}, which covers
   * the stage's own parameters.
   *
   * @param served the ids still served, in served order
   * @param leftOut why an admitted record not in {@code served} was left out
   * @param requestHash the hash of the whole request, the stage's parameters included
   */
  public RecallManifest servedOnly(
      List<String> served,
      java.util.function.Function<String, Excluded> leftOut,
      String requestHash) {
    var byId = new LinkedHashMap<String, Admitted>();
    admitted.forEach(each -> byId.put(each.id(), each));
    var kept = new ArrayList<Admitted>(served.size());
    for (var id : served) {
      var each = byId.get(id);
      if (each != null) {
        kept.add(each);
      }
    }
    var out = new ArrayList<Excluded>();
    for (var each : admitted) {
      if (!served.contains(each.id())) {
        out.add(leftOut.apply(each.id()));
      }
    }
    out.addAll(excluded);
    return new RecallManifest(
        requestHash,
        policyVersion,
        budget,
        evaluatedAt,
        validAt,
        knownAt,
        erasureEpoch,
        kept,
        out,
        unreadable);
  }

  /** SHA-256 over {@code parts}, each followed by the ASCII unit separator, as lowercase hex. */
  public static String digest(List<String> parts) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      for (var part : parts) {
        digest.update(String.valueOf(part).getBytes(StandardCharsets.UTF_8));
        digest.update((byte) 0x1F);
      }
      return HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is required of every JVM", e);
    }
  }
}
