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
package com.integrallis.memory.api.erasure;

import com.integrallis.memory.api.model.MemoryRecord;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Objects;
import java.util.Optional;

/**
 * Which memories a scoped forget selects (#85): by type, by predicate, by the window in which they
 * were recorded, by query, by author (#460: the {@code author} the engine stamped on the record,
 * {@link com.integrallis.memory.api.provenance.Authorship}), or any combination (all given
 * conditions must hold). A dry run lists at most {@link #CAP} of the matches; an apply retires only
 * ids a dry run listed.
 *
 * <p>A query (owner decision on #85, "all three") selects what recall answers for it: the first
 * {@code queryLimit} memories the deployment's own retrieval ranks for the text, read without
 * recording an access. It is not a per-record predicate, so {@link #matches} checks only the other
 * conditions and the forget's dry run intersects them with the recall's answer. The dry run stays
 * mandatory, which is what makes a ranked, not exact, selection safe to apply. A type narrows the
 * recall itself; a predicate or a recorded-at window is applied after it, to the first {@code
 * queryLimit} answers, so the dry run can list fewer than {@code queryLimit}. A query's quotes,
 * backslashes and line breaks are escaped in {@link #describe()}, so a certificate's selector is
 * one line.
 */
public record ForgetSelector(
    Optional<String> typeId,
    Optional<String> predicate,
    Optional<Instant> recordedFrom,
    Optional<Instant> recordedTo,
    Optional<String> query,
    int queryLimit,
    Optional<String> author) {

  /** The most ids one dry run lists, and so the most one apply can retire. */
  public static final int CAP = 100;

  /** How many recall answers a query selects when no limit is given: recall's own default page. */
  public static final int DEFAULT_QUERY_LIMIT = 10;

  public ForgetSelector {
    Objects.requireNonNull(typeId, "typeId");
    Objects.requireNonNull(predicate, "predicate");
    Objects.requireNonNull(recordedFrom, "recordedFrom");
    Objects.requireNonNull(recordedTo, "recordedTo");
    Objects.requireNonNull(query, "query");
    Objects.requireNonNull(author, "author");
    if (author.isPresent() && author.get().isBlank()) {
      throw new IllegalArgumentException("a forget author must not be blank");
    }
    query = query.map(String::strip);
    if (query.isPresent() && query.get().isEmpty()) {
      throw new IllegalArgumentException("a forget query must not be blank");
    }
    if (queryLimit < 1 || queryLimit > CAP) {
      throw new IllegalArgumentException(
          "a forget query's limit must be between 1 and " + CAP + ": " + queryLimit);
    }
    if (typeId.isEmpty()
        && predicate.isEmpty()
        && recordedFrom.isEmpty()
        && recordedTo.isEmpty()
        && query.isEmpty()
        && author.isEmpty()) {
      throw new IllegalArgumentException(
          "a forget selector needs at least one condition; forgetting a whole segment is erasure");
    }
  }

  /** A selector with no author condition: the shape every selector had before #460. */
  public ForgetSelector(
      Optional<String> typeId,
      Optional<String> predicate,
      Optional<Instant> recordedFrom,
      Optional<Instant> recordedTo,
      Optional<String> query,
      int queryLimit) {
    this(typeId, predicate, recordedFrom, recordedTo, query, queryLimit, Optional.empty());
  }

  public static ForgetSelector ofType(String typeId) {
    return new ForgetSelector(
        Optional.of(typeId),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        DEFAULT_QUERY_LIMIT);
  }

  public static ForgetSelector ofPredicate(String predicate) {
    return new ForgetSelector(
        Optional.empty(),
        Optional.of(predicate),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        DEFAULT_QUERY_LIMIT);
  }

  public static ForgetSelector recordedBetween(Instant from, Instant to) {
    return new ForgetSelector(
        Optional.empty(),
        Optional.empty(),
        Optional.of(from),
        Optional.of(to),
        Optional.empty(),
        DEFAULT_QUERY_LIMIT);
  }

  /** What recall answers for {@code query}, at most {@link #DEFAULT_QUERY_LIMIT} memories. */
  public static ForgetSelector ofQuery(String query) {
    return new ForgetSelector(
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.of(query),
        DEFAULT_QUERY_LIMIT);
  }

  /**
   * Whether a memory meets the selector's per-record conditions. The window is inclusive at both
   * ends. A query is not checked here: it is applied by the forget's dry run, through recall.
   */
  public boolean matches(MemoryRecord record) {
    var recorded = record.validity().recordedAt();
    return typeId.map(record.typeId()::equals).orElse(true)
        && predicate.map(p -> p.equals(record.metadata().get("predicate"))).orElse(true)
        && recordedFrom.map(from -> !recorded.isBefore(from)).orElse(true)
        && recordedTo.map(to -> !recorded.isAfter(to)).orElse(true)
        && author
            .map(
                a ->
                    a.equals(
                        record
                            .metadata()
                            .get(com.integrallis.memory.api.provenance.Authorship.AUTHOR)))
            .orElse(true);
  }

  /**
   * {@code type=episodic predicate=employer from=... to=... author=... query="..." limit=10}, the
   * terms a certificate names; {@code limit} appears with a query only.
   */
  public String describe() {
    var parts = new ArrayList<String>();
    typeId.ifPresent(t -> parts.add("type=" + t));
    predicate.ifPresent(p -> parts.add("predicate=" + p));
    recordedFrom.ifPresent(f -> parts.add("from=" + f));
    recordedTo.ifPresent(t -> parts.add("to=" + t));
    author.ifPresent(a -> parts.add("author=" + a));
    query.ifPresent(
        q -> {
          parts.add(
              "query=\""
                  + q.replace("\\", "\\\\")
                      .replace("\"", "\\\"")
                      .replace("\n", "\\n")
                      .replace("\r", "\\r")
                  + "\"");
          if (queryLimit != DEFAULT_QUERY_LIMIT) {
            parts.add("limit=" + queryLimit);
          }
        });
    return String.join(" ", parts);
  }
}
