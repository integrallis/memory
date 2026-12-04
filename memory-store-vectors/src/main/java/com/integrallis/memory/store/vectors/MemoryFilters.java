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
package com.integrallis.memory.store.vectors;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.query.MemoryFilter;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.vectors.core.MetadataValue;
import com.integrallis.vectors.core.filter.Filter;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Translates a {@link MemoryFilter} into the vectors library's filter algebra, and a {@link
 * MemoryRecord} into the metadata that algebra reads.
 *
 * <p><b>Why this class is the whole point of the binding.</b> Memory copies a record's attributes
 * into its index so a point-in-time query prunes <em>at the storage layer</em> rather than
 * over-fetching and filtering in Java. Riding the vectors library must preserve that, which means
 * both temporal axes have to survive the trip into a filter algebra that knows nothing about
 * bi-temporality. They do: {@code Filter} offers {@code NumericRange}, and both axes are interval
 * containment over epoch-millis.
 *
 * <p>The two halves here must agree exactly — {@link #metadataOf} writes the fields {@link
 * #toFilter} reads — and the SPI conformance suite is what proves the pair agrees with {@link
 * MemoryFilter#matches(MemoryRecord)}. A translation that is subtly wrong does not fail; it returns
 * slightly incorrect results forever, which is why the contract tests matter more here than
 * anywhere else in the binding.
 */
final class MemoryFilters {

  /** The segment a record belongs to — the tenant isolation boundary. */
  static final String SEGMENT = "_segment";

  static final String AGENT = "_agent";
  static final String SESSION = "_session";
  static final String TYPE_ID = "_typeId";
  static final String IMPORTANCE = "_importance";

  /** Real-world validity, inclusive lower bound. */
  static final String VALID_FROM = "_validFrom";

  /** Real-world validity, exclusive upper bound; open windows sit at {@link #OPEN}. */
  static final String VALID_TO = "_validTo";

  /** Transaction time, inclusive lower bound. */
  static final String RECORDED_AT = "_recordedAt";

  /** Transaction time, exclusive upper bound; current records sit at {@link #OPEN}. */
  static final String EXPIRED_AT = "_expiredAt";

  /**
   * The record's invalidation claims, {@link #CLAIMS_VERSION} then each {@code <at>@<recordedAt>}
   * in epoch millis, joined by {@code ;}: what reading validity as known at an instant needs (#293
   * re-review), since {@link #VALID_TO} counts every claim, including ones recorded later. Empty
   * for an open record; absent on a document written before it existed.
   *
   * <p>Both instants are rounded <em>up</em> (#494). {@code at} for the reason {@link #VALID_TO}
   * is. {@code recordedAt} because a claim counts as known when it was recorded no later than the
   * known-time, which is truncated: floored, a claim recorded later within the known-time's own
   * millisecond counted as known and closed a window {@link MemoryFilter#matches} leaves open, so
   * the index dropped a record it keeps. Rounded up, the index can only miss a claim recorded
   * earlier in that millisecond, keeping a record hydration's exact re-check then removes.
   *
   * <p>Only claims that change some known-time's answer are stored; see {@link #claims}.
   */
  static final String CLAIMS = "_claims";

  /**
   * Leads every non-empty {@link #CLAIMS} value written with recordedAt rounded up (#494). A value
   * without it was written by d18fb7b2, which floored recordedAt; nothing rewrites those documents
   * when a collection is reopened, so {@link #validToKnownAt} reads such a recordedAt as one
   * millisecond later, which is never earlier than its ceiling: the old encoding then errs the same
   * safe way the new one does (review of #495).
   */
  static final String CLAIMS_VERSION = "2:";

  /**
   * Prefix for the record's own metadata.
   *
   * <p>Namespaced because a caller's metadata key is arbitrary and could otherwise collide with a
   * reserved field — a memory tagged {@code _validTo=soon} would silently corrupt every temporal
   * query in its segment. The reserved names lead with an underscore for the same reason, so the
   * two spaces cannot meet even if the prefix were dropped.
   */
  static final String METADATA_PREFIX = "md.";

  /**
   * Where an open-ended interval sits, since {@code Instant.MAX} cannot be a number.
   *
   * <p>{@code TemporalValidity} represents "still true" and "still current" as {@link Instant#MAX},
   * and {@code Instant.MAX.toEpochMilli()} throws — the value does not fit in a long, let alone the
   * double that {@code MetadataValue.Num} carries. So open ends are clamped to a sentinel far above
   * any real timestamp but exactly representable as a double, which keeps {@code t < validTo} true
   * for every {@code t} a caller can express.
   */
  static final double OPEN = 4e15;

  private MemoryFilters() {}

  /**
   * Epoch millis, with {@code Instant.MAX} and anything else out of range clamped to {@link #OPEN}.
   */
  static double epochMillis(Instant instant) {
    try {
      var millis = instant.toEpochMilli();
      return millis >= (long) OPEN ? OPEN : millis;
    } catch (ArithmeticException tooLarge) {
      // Instant.MAX and its neighbours land here. An open interval, not an error.
      return instant.isBefore(Instant.EPOCH) ? -OPEN : OPEN;
    }
  }

  /**
   * Epoch millis rounded <em>up</em>, for the exclusive upper bounds ({@code validTo}, {@code
   * expiredAt}) (#218). The query instant is truncated to the millisecond by {@link #epochMillis},
   * so a bound truncated the same way turns {@code bound > t} into {@code ms > ms} for any instant
   * in the bound's own millisecond, and the index dropped a memory {@link MemoryFilter#matches}
   * keeps. Rounded up, the pushed-down filter can only over-include within one millisecond, and
   * hydration's exact re-check removes that.
   */
  static double epochMillisCeiling(Instant instant) {
    var floor = epochMillis(instant);
    if (floor >= OPEN || floor <= -OPEN || instant.getNano() % 1_000_000 == 0) {
      return floor;
    }
    return floor + 1;
  }

  /** The metadata a record contributes to the collection, reserved fields and its own. */
  static Map<String, MetadataValue> metadataOf(MemoryRecord record) {
    var out = new LinkedHashMap<String, MetadataValue>();
    var scope = record.scope();
    out.put(SEGMENT, MetadataValue.of(scope.segmentKey()));
    // Absent narrowing is stored as empty rather than omitted: an Eq against a missing field and an
    // Eq against an empty one are not the same question, and MemoryFilter's own rule is that a
    // required agent must equal the record's — including when the record has none.
    out.put(AGENT, MetadataValue.of(scope.agentId().orElse("")));
    out.put(SESSION, MetadataValue.of(scope.sessionId().orElse("")));
    out.put(TYPE_ID, MetadataValue.of(record.typeId()));
    out.put(IMPORTANCE, MetadataValue.of(record.importance()));

    var validity = record.validity();
    out.put(VALID_FROM, MetadataValue.of(epochMillis(validity.validFrom())));
    out.put(VALID_TO, MetadataValue.of(epochMillisCeiling(validity.validTo())));
    out.put(RECORDED_AT, MetadataValue.of(epochMillis(validity.recordedAt())));
    out.put(EXPIRED_AT, MetadataValue.of(epochMillisCeiling(validity.expiredAt())));
    out.put(CLAIMS, MetadataValue.of(claims(validity.invalidations())));

    record.metadata().forEach((k, v) -> out.put(METADATA_PREFIX + k, MetadataValue.of(v)));
    return out;
  }

  /**
   * The {@link #CLAIMS} encoding of {@code invalidations} (#494).
   *
   * <p>The column answers one question: as known at {@code K}, the earliest {@code at} among claims
   * recorded by {@code K}. A claim recorded no earlier and closing no earlier than another never
   * changes that answer, so only the claims that close earlier than every claim recorded before
   * them are kept: in recording order, each strictly lowers the end. That is lossless, and a record
   * whose claims arrive in time order, the usual case, keeps one.
   *
   * <p>Nothing beyond that is dropped, so the column is unbounded only for a record whose every
   * claim was recorded after, and closes before, all the claims recorded earlier: each such claim
   * changes the answer for some known-time. A cap was tried and removed (review of #495): a dropped
   * claim made the index keep a record that did not hold, which took a slot before the cut to k,
   * and hydration then left the recall short.
   */
  static String claims(java.util.Collection<InvalidationClaim> invalidations) {
    var rounded = new ArrayList<long[]>(invalidations.size());
    for (var claim : invalidations) {
      rounded.add(
          new long[] {
            (long) epochMillisCeiling(claim.recordedAt()), (long) epochMillisCeiling(claim.at())
          });
    }
    rounded.sort(
        java.util.Comparator.<long[]>comparingLong(c -> c[0]).thenComparingLong(c -> c[1]));
    var frontier = new ArrayList<long[]>();
    var end = Long.MAX_VALUE;
    for (var claim : rounded) {
      if (claim[1] < end) {
        frontier.add(claim);
        end = claim[1];
      }
    }
    if (frontier.isEmpty()) {
      return "";
    }
    var out = new StringBuilder(CLAIMS_VERSION);
    for (var i = 0; i < frontier.size(); i++) {
      if (i > 0) {
        out.append(';');
      }
      out.append(frontier.get(i)[1]).append('@').append(frontier.get(i)[0]);
    }
    return out.toString();
  }

  /**
   * The pushed-down equivalent of {@link MemoryFilter#matches(MemoryRecord)}.
   *
   * <p>Every clause mirrors one branch of {@code matches}, in the same order, so the two can be
   * read side by side when one of them changes.
   */
  static Filter toFilter(MemoryFilter filter) {
    var clauses = new ArrayList<Filter>();

    filter
        .scope()
        .ifPresent(
            required -> {
              clauses.add(new Filter.Eq(SEGMENT, required.segmentKey()));
              // An unset agent or session in the constraint means "any", so no clause at all.
              required.agentId().ifPresent(agent -> clauses.add(new Filter.Eq(AGENT, agent)));
              required
                  .sessionId()
                  .ifPresent(session -> clauses.add(new Filter.Eq(SESSION, session)));
            });

    // #478: the agent components a secured recall may be served, "" for no agent, matching the
    // AGENT column written above.
    if (!filter.ownerAgents().isEmpty()) {
      clauses.add(new Filter.In(AGENT, List.copyOf(filter.ownerAgents())));
    }

    if (!filter.typeIds().isEmpty()) {
      clauses.add(new Filter.In(TYPE_ID, List.copyOf(filter.typeIds())));
    }
    // #266: a type hidden by default (the source layer) is excluded in the engine, not after the
    // hits come back, so an exclusion costs no hit budget and the pushdown agrees with
    // MemoryFilter.matches exactly.
    if (!filter.excludedTypeIds().isEmpty()) {
      clauses.add(new Filter.Not(new Filter.In(TYPE_ID, List.copyOf(filter.excludedTypeIds()))));
    }

    // validFrom <= t < validTo, as two half-open ranges. The inclusivity flags are not decoration:
    // an instant exactly at validFrom is inside the window and one exactly at validTo is outside,
    // and getting either backwards produces an off-by-one nobody would see until an audit.
    filter
        .validAt()
        .ifPresent(
            at -> {
              var t = epochMillis(at);
              clauses.add(new Filter.NumericRange(VALID_FROM, null, false, t, true));
              // The validTo column is the earliest claim of all, including claims recorded after
              // a knownAt. With knownAt, validity is read as known then, which a range clause
              // cannot express, so the pushdown leaves the upper bound out and the engine returns
              // a superset. matches (below) reads it exactly from CLAIMS, and the index applies it
              // to every candidate before cutting to k, deepening until k hold: recall gets the k
              // records that held as known then, as the brute-force index returns them.
              if (filter.knownAt().isEmpty()) {
                clauses.add(new Filter.NumericRange(VALID_TO, t, false, null, false));
              }
            });

    filter
        .knownAt()
        .ifPresent(
            at -> {
              var t = epochMillis(at);
              clauses.add(new Filter.NumericRange(RECORDED_AT, null, false, t, true));
              clauses.add(new Filter.NumericRange(EXPIRED_AT, t, false, null, false));
            });

    if (filter.minImportance() > 0.0) {
      clauses.add(new Filter.NumericRange(IMPORTANCE, filter.minImportance(), true, null, false));
    }

    filter.metadataEquals().forEach((k, v) -> clauses.add(new Filter.Eq(METADATA_PREFIX + k, v)));

    if (clauses.isEmpty()) {
      return new Filter.All();
    }
    return clauses.size() == 1 ? clauses.getFirst() : new Filter.And(List.copyOf(clauses));
  }

  /**
   * {@link #toFilter} evaluated in Java against one document's metadata, clause for clause: what
   * the binding's exact scan of a selective filter's candidates uses (re-review of #487), so it
   * answers exactly as the pushed-down filter, and so as {@link MemoryFilter#matches}.
   */
  static boolean matches(MemoryFilter filter, Map<String, MetadataValue> metadata) {
    return matches(filter, metadata, () -> {});
  }

  /**
   * {@link #matches(MemoryFilter, Map)}, calling {@code malformed} when the document's {@link
   * #CLAIMS} value cannot be read in full (#502), so the index can count the corruption.
   */
  static boolean matches(
      MemoryFilter filter, Map<String, MetadataValue> metadata, Runnable malformed) {
    if (filter.scope().isPresent()) {
      var required = filter.scope().get();
      if (!required.segmentKey().equals(text(metadata, SEGMENT))) {
        return false;
      }
      if (required.agentId().isPresent()
          && !required.agentId().get().equals(text(metadata, AGENT))) {
        return false;
      }
      if (required.sessionId().isPresent()
          && !required.sessionId().get().equals(text(metadata, SESSION))) {
        return false;
      }
    }
    if (!filter.ownerAgents().isEmpty() && !filter.ownerAgents().contains(text(metadata, AGENT))) {
      return false;
    }
    if (!filter.typeIds().isEmpty() && !filter.typeIds().contains(text(metadata, TYPE_ID))) {
      return false;
    }
    if (filter.excludedTypeIds().contains(text(metadata, TYPE_ID))) {
      return false;
    }
    if (filter.validAt().isPresent()) {
      var t = epochMillis(filter.validAt().get());
      var validTo =
          filter.knownAt().isPresent()
              ? validToKnownAt(metadata, epochMillis(filter.knownAt().get()), malformed)
              : number(metadata, VALID_TO);
      if (!(number(metadata, VALID_FROM) <= t && validTo > t)) {
        return false;
      }
    }
    if (filter.knownAt().isPresent()) {
      var t = epochMillis(filter.knownAt().get());
      if (!(number(metadata, RECORDED_AT) <= t && number(metadata, EXPIRED_AT) > t)) {
        return false;
      }
    }
    if (filter.minImportance() > 0.0 && !(number(metadata, IMPORTANCE) >= filter.minImportance())) {
      return false;
    }
    for (var required : filter.metadataEquals().entrySet()) {
      if (!required.getValue().equals(text(metadata, METADATA_PREFIX + required.getKey()))) {
        return false;
      }
    }
    return true;
  }

  /**
   * The end of the valid window as known at {@code knownAt}: the earliest claim recorded by then
   * ({@link MemoryFilter#matches}'s reading). A document without {@link #CLAIMS}, written before it
   * existed, answers open, so it is kept and the caller's exact check on the record decides. A
   * value without {@link #CLAIMS_VERSION} is the old encoding, read as that field describes.
   */
  static double validToKnownAt(Map<String, MetadataValue> metadata, double knownAt) {
    return validToKnownAt(metadata, knownAt, () -> {});
  }

  /**
   * {@link #validToKnownAt(Map, double)}, reading a value it cannot parse as holding fewer claims
   * (#502): the bare {@link #CLAIMS_VERSION}, or a segment that is not {@code <at>@<recordedAt>} in
   * numbers. No writer produces one, but one such value used to throw on every known-time search
   * over its document. Fewer claims means a later end, so the document is over-included, the
   * direction hydration's exact check on the record corrects; {@code malformed} is called once for
   * the value so the corruption is counted rather than silent.
   */
  static double validToKnownAt(
      Map<String, MetadataValue> metadata, double knownAt, Runnable malformed) {
    var encoded = text(metadata, CLAIMS);
    if (encoded == null || encoded.isEmpty()) {
      return OPEN;
    }
    // d18fb7b2 floored recordedAt; a millisecond later is never before the instant it floored.
    var legacyLag = 0.0;
    if (encoded.startsWith(CLAIMS_VERSION)) {
      encoded = encoded.substring(CLAIMS_VERSION.length());
    } else {
      legacyLag = 1.0;
    }
    var end = OPEN;
    var unreadable = encoded.isEmpty();
    for (var claim : encoded.split(";", -1)) {
      var parsed = parseClaim(claim);
      if (parsed == null) {
        unreadable = true;
        continue;
      }
      if (parsed[1] + legacyLag <= knownAt) {
        end = Math.min(end, parsed[0]);
      }
    }
    if (unreadable) {
      malformed.run();
    }
    return end;
  }

  /**
   * Whether a stored {@link #CLAIMS} value is in the current encoding and reads in full: present,
   * and either empty or {@link #CLAIMS_VERSION} followed by parseable claims. What the store's
   * reindex rewrites otherwise (#501, #502).
   */
  static boolean claimsCurrent(Map<String, MetadataValue> metadata) {
    var encoded = text(metadata, CLAIMS);
    if (encoded == null) {
      return false;
    }
    if (encoded.isEmpty()) {
      return true;
    }
    if (!encoded.startsWith(CLAIMS_VERSION) || encoded.length() == CLAIMS_VERSION.length()) {
      return false;
    }
    for (var claim : encoded.substring(CLAIMS_VERSION.length()).split(";", -1)) {
      if (parseClaim(claim) == null) {
        return false;
      }
    }
    return true;
  }

  /** {@code <at>@<recordedAt>} as two finite numbers, or null when it is not that. */
  private static double[] parseClaim(String claim) {
    var at = claim.indexOf('@');
    if (at <= 0 || at == claim.length() - 1) {
      return null;
    }
    try {
      var end = Double.parseDouble(claim.substring(0, at));
      var recorded = Double.parseDouble(claim.substring(at + 1));
      return Double.isFinite(end) && Double.isFinite(recorded)
          ? new double[] {end, recorded}
          : null;
    } catch (NumberFormatException notANumber) {
      return null;
    }
  }

  private static String text(Map<String, MetadataValue> metadata, String key) {
    return metadata.get(key) instanceof MetadataValue.Str str ? str.value() : null;
  }

  private static double number(Map<String, MetadataValue> metadata, String key) {
    return metadata.get(key) instanceof MetadataValue.Num num ? num.value() : Double.NaN;
  }
}
