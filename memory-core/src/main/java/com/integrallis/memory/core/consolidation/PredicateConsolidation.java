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

import com.integrallis.memory.api.inference.PredicateEquivalence;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.temporal.InvalidationReason;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;

/**
 * Predicate consolidation over history, as a dry run (#54): which relations a signal says are one,
 * which claims would change key if they were merged, and which supersessions that would start or
 * stop — computed from the records alone, writing nothing.
 *
 * <p><b>Why over history.</b> Admission compares claims on {@code (subject, predicate)}, and the
 * declared vocabulary and known-predicate feedback only act on claims arriving after they exist. A
 * scope ingested before either holds the fragmentation E96 measured — three quarters of the keys on
 * {@code mh_32k} never meet a second claim — and nothing forward-only reaches it. This is layer D
 * of {@code docs/proposals/predicate-vocabulary.md}, which deferred it because "a rewrite pass that
 * is wrong is expensive to undo". So the pass is split: this class only proposes, the store's
 * {@code applyPredicateConsolidation} is a separate call guarded by the plan's fingerprint, and
 * {@code revertPredicateConsolidation} undoes it.
 *
 * <p><b>Where merges come from.</b> A {@link PredicateEquivalence}, asked once per predicate the
 * scope holds — all of them, not the top 80 the extractor is fed, because the tail is exactly what
 * forward feedback leaves fragmented. Today the only implementation is a declared vocabulary
 * ({@link PredicateEquivalence#fromVocabulary}); the object-domain signal of #53 plugs in behind
 * the same interface once its gate passes. Equivalence inferred from how alike predicate names
 * embed is <b>not</b> a candidate: it was measured and rejected because {@code founded-by} and
 * {@code founded-in} embed at 0.889, above fourteen of twenty pairs that must merge (proposal §3a).
 *
 * <p><b>Groups are transitive closures</b> of the signal's pairs, and each merge reports the direct
 * pairs so a reviewer can see when a group was chained together through a middle term. A signal
 * whose pairs are not transitive should be judged on those edges, not on the group.
 *
 * <p><b>The supersession model is a replay</b>, not a call into admission. For every subject a
 * merge touches, the single-valued claims under each spelling are ordered by valid time and each
 * claim is taken to bound the previous one when their content differs; the same replay is then run
 * over the merged key. Newly firing is what the merged replay has and the separate replays lack;
 * stopped firing is the reverse. Comparing replay with replay, rather than replay with the pointers
 * stored, means any way the replay simplifies admission (it does not model trust or write authority
 * gates) cancels out of the difference instead of appearing in it as a change the merge caused.
 */
public final class PredicateConsolidation {

  /** On a version written by an application: the record it replaced. */
  public static final String REKEYED_FROM_KEY = "rekeyedFrom";

  /**
   * On a record an application or a revert replaced: the version that now stands for it. A record
   * carrying this is history of a re-key and takes no further part in planning.
   */
  public static final String REKEYED_TO_KEY = "rekeyedTo";

  /** On a version written by an application: the plan that wrote it. */
  public static final String CONSOLIDATION_KEY = "consolidation";

  /** On a version written by an application: the predicate the claim carried before it. */
  public static final String PREDICATE_WAS_KEY = "predicateWas";

  private static final String SUBJECT = "subject";
  private static final String PREDICATE = "predicate";
  private static final String OBJECT = "object";
  private static final String REVIEW_KEY = "review";

  private PredicateConsolidation() {}

  /**
   * Proposes merges over {@code records} and reports their consequences. Pure: reads its arguments
   * and nothing else.
   *
   * @param scope the segment the records were read from
   * @param records every record in the segment; non-claims are ignored
   * @param signal which predicates may stand for one another
   * @param signalLabel how the signal is recorded in the plan
   * @param multiValuedRelation whether a predicate holds several values at once, as the store
   *     decides it — a multi-valued relation never supersedes, merged or not
   * @param erasureEpoch the segment's erasure epoch, captured before {@code records} were read
   *     (#317, #340); applying the plan refuses it once the segment has been erased since
   */
  public static PredicateConsolidationPlan plan(
      MemoryScope scope,
      List<MemoryRecord> records,
      PredicateEquivalence signal,
      String signalLabel,
      Predicate<String> multiValuedRelation,
      long erasureEpoch) {
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(records, "records");
    Objects.requireNonNull(signal, "signal");
    Objects.requireNonNull(signalLabel, "signalLabel");
    Objects.requireNonNull(multiValuedRelation, "multiValuedRelation");

    var live = records.stream().filter(PredicateConsolidation::isLiveClaim).toList();
    var considered = live.stream().filter(r -> !isUnderReview(r)).toList();
    var skippedUnderReview = live.size() - considered.size();

    var claimCounts = new HashMap<String, Integer>();
    var subjectsOf = new HashMap<String, Set<String>>();
    for (var claim : considered) {
      claimCounts.merge(predicateOf(claim), 1, Integer::sum);
      subjectsOf.computeIfAbsent(predicateOf(claim), k -> new HashSet<>()).add(subjectOf(claim));
    }
    var known =
        claimCounts.keySet().stream()
            .sorted(
                Comparator.comparing((String p) -> claimCounts.get(p))
                    .reversed()
                    .thenComparing(Comparator.naturalOrder()))
            .toList();

    var parent = new HashMap<String, String>();
    var edges = new TreeSet<String>();
    for (var predicate : known) {
      for (var alternative : signal.alternativesFor(predicate, known)) {
        if (!alternative.equals(predicate) && claimCounts.containsKey(alternative)) {
          union(parent, predicate, alternative);
          edges.add(predicate + " -> " + alternative);
        }
      }
    }
    var groups = new TreeMap<String, TreeSet<String>>();
    for (var predicate : known) {
      groups.computeIfAbsent(find(parent, predicate), k -> new TreeSet<>()).add(predicate);
    }
    groups.values().removeIf(group -> group.size() < 2);

    var targetOf = new HashMap<String, String>();
    for (var group : groups.values()) {
      var target = group.stream().min(byWeight(claimCounts)).orElseThrow();
      group.forEach(member -> targetOf.put(member, target));
    }

    var merges = new ArrayList<PredicateConsolidationPlan.Merge>();
    var newlyFiring = new ArrayList<PredicateConsolidationPlan.Supersession>();
    var stoppedFiring = new ArrayList<PredicateConsolidationPlan.Supersession>();
    for (var group : groups.values()) {
      var target = targetOf.get(group.first());
      var bySubject = new TreeMap<String, List<MemoryRecord>>();
      for (var claim : considered) {
        if (group.contains(predicateOf(claim))) {
          bySubject.computeIfAbsent(subjectOf(claim), k -> new ArrayList<>()).add(claim);
        }
      }
      var keysBefore = 0;
      var shared = 0;
      for (var claims : bySubject.values()) {
        var spellings = claims.stream().map(PredicateConsolidation::predicateOf).distinct().count();
        keysBefore += (int) spellings;
        shared += spellings > 1 ? 1 : 0;
        var separate = new LinkedHashSet<PredicateConsolidationPlan.Supersession>();
        for (var member : group) {
          separate.addAll(
              replay(
                  claims.stream().filter(c -> predicateOf(c).equals(member)).toList(),
                  multiValuedRelation.test(member)));
        }
        var merged = new LinkedHashSet<>(replay(claims, multiValuedRelation.test(target)));
        merged.stream().filter(s -> !separate.contains(s)).forEach(newlyFiring::add);
        separate.stream().filter(s -> !merged.contains(s)).forEach(stoppedFiring::add);
      }
      var members =
          group.stream()
              .sorted(byWeight(claimCounts))
              .map(
                  p ->
                      new PredicateConsolidationPlan.Member(
                          p, claimCounts.get(p), subjectsOf.get(p).size()))
              .toList();
      var direct =
          edges.stream()
              .filter(
                  e -> {
                    var ends = e.split(" -> ", 2);
                    return group.contains(ends[0]) && group.contains(ends[1]);
                  })
              .toList();
      merges.add(
          new PredicateConsolidationPlan.Merge(
              target, members, direct, shared, keysBefore, bySubject.size()));
    }
    merges.sort(Comparator.comparing(PredicateConsolidationPlan.Merge::target));

    var moves = new ArrayList<PredicateConsolidationPlan.KeyMove>();
    var keysBefore = new HashSet<String>();
    var keysAfter = new HashSet<String>();
    for (var claim : considered) {
      var predicate = predicateOf(claim);
      var target = targetOf.getOrDefault(predicate, predicate);
      keysBefore.add(subjectOf(claim) + '\u001F' + predicate);
      keysAfter.add(subjectOf(claim) + '\u001F' + target);
      if (!target.equals(predicate)) {
        moves.add(
            new PredicateConsolidationPlan.KeyMove(
                claim.id(), subjectOf(claim), predicate, target));
      }
    }
    moves.sort(
        Comparator.comparing(PredicateConsolidationPlan.KeyMove::subject)
            .thenComparing(PredicateConsolidationPlan.KeyMove::from)
            .thenComparing(PredicateConsolidationPlan.KeyMove::recordId));

    var predicatesAfter = new HashSet<String>();
    known.forEach(p -> predicatesAfter.add(targetOf.getOrDefault(p, p)));
    var fingerprint = fingerprint(records);
    return new PredicateConsolidationPlan(
        "pc-" + sha256(fingerprint + '\u001F' + signalLabel).substring(0, 16),
        scope.segment(),
        signalLabel,
        fingerprint,
        merges,
        moves,
        newlyFiring,
        stoppedFiring,
        new PredicateConsolidationPlan.Totals(
            considered.size(),
            known.size(),
            predicatesAfter.size(),
            keysBefore.size(),
            keysAfter.size(),
            skippedUnderReview),
        erasureEpoch);
  }

  /**
   * SHA-256 over every claim in {@code records} as it stands: identity, content hash (which covers
   * metadata) and both timelines. Two reads of an unchanged scope agree; any admission,
   * supersession or retraction of a claim in between changes it. This is what an application
   * compares against.
   */
  public static String fingerprint(List<MemoryRecord> records) {
    var lines = new TreeSet<String>();
    for (var record : records) {
      if (!isClaim(record)) {
        continue;
      }
      var validity = record.validity();
      lines.add(
          record.id()
              + '\u001F'
              + record.contentHash()
              + '\u001F'
              + validity.validFrom()
              + '\u001F'
              + validity.validTo()
              + '\u001F'
              + validity.recordedAt()
              + '\u001F'
              + validity.expiredAt()
              + '\u001F'
              + validity.invalidations().size());
    }
    return sha256(String.join("\n", lines));
  }

  /**
   * The supersessions a single-valued key would produce if its claims were admitted in valid-time
   * order: each claim bounds the one before it when their content differs.
   *
   * <p>Only claims still in the supersession game take part — open ones, and ones closed by a
   * supersession or contradiction. A claim retracted, expired, corrected or erased left for another
   * reason, and replaying it would invent a correction nobody made.
   */
  static List<PredicateConsolidationPlan.Supersession> replay(
      List<MemoryRecord> claims, boolean multiValued) {
    if (multiValued) {
      return List.of();
    }
    var ordered =
        claims.stream()
            .filter(PredicateConsolidation::inSupersessionGame)
            .sorted(
                Comparator.comparing((MemoryRecord r) -> r.validity().validFrom())
                    .thenComparing(r -> r.validity().recordedAt())
                    .thenComparing(MemoryRecord::id))
            .toList();
    var pairs = new ArrayList<PredicateConsolidationPlan.Supersession>();
    for (var i = 1; i < ordered.size(); i++) {
      var earlier = ordered.get(i - 1);
      var later = ordered.get(i);
      if (!earlier.content().equals(later.content())) {
        pairs.add(
            new PredicateConsolidationPlan.Supersession(
                subjectOf(later),
                earlier.id(),
                predicateOf(earlier),
                later.id(),
                predicateOf(later)));
      }
    }
    return pairs;
  }

  private static boolean inSupersessionGame(MemoryRecord record) {
    return record.validity().invalidations().stream()
        .allMatch(
            c ->
                c.reason() == InvalidationReason.SUPERSEDED
                    || c.reason() == InvalidationReason.CONTRADICTED);
  }

  /** Whether a record is a claim — it names a subject and a predicate. */
  public static boolean isClaim(MemoryRecord record) {
    var subject = record.metadata().get(SUBJECT);
    var predicate = record.metadata().get(PREDICATE);
    return subject != null && !subject.isBlank() && predicate != null && !predicate.isBlank();
  }

  /**
   * Each relation's object domain over the claims of {@code records} a plan considers (#53): the
   * objects its claims assert, trimmed and lower-cased. This is what {@link
   * PredicateEquivalence#fromDomainAgreement} compares; a claim stating no object contributes
   * nothing, so a relation whose claims carry none has an empty domain and widens to nothing.
   */
  public static Map<String, Set<String>> objectDomains(List<MemoryRecord> records) {
    Objects.requireNonNull(records, "records");
    var domains = new TreeMap<String, Set<String>>();
    for (var record : records) {
      if (!isLiveClaim(record) || isUnderReview(record)) {
        continue;
      }
      var object = record.metadata().get(OBJECT);
      if (object == null || object.isBlank()) {
        continue;
      }
      domains
          .computeIfAbsent(predicateOf(record), k -> new TreeSet<>())
          .add(object.strip().toLowerCase(java.util.Locale.ROOT));
    }
    return domains;
  }

  /**
   * The evidence a merge was decided on, as a journal line carries it (#53): the signal that
   * proposed it, each member with its counts, and the object overlap of every pair the signal
   * linked directly, over {@code domains} (what {@link #objectDomains} read from the segment the
   * plan covers). The overlap is reported whatever the signal was, so a declared vocabulary's merge
   * shows how far its members' objects agree too.
   *
   * @return each member predicate of each merge, mapped to its merge's evidence
   */
  public static Map<String, String> mergeEvidence(
      PredicateConsolidationPlan plan, Map<String, Set<String>> domains) {
    Objects.requireNonNull(plan, "plan");
    Objects.requireNonNull(domains, "domains");
    var evidence = new TreeMap<String, String>();
    for (var merge : plan.merges()) {
      var members = new StringBuilder();
      for (var member : merge.members()) {
        if (!members.isEmpty()) {
          members.append(", ");
        }
        members
            .append(member.predicate())
            .append(" (")
            .append(member.claims())
            .append(" claims, ")
            .append(member.subjects())
            .append(" subjects)");
      }
      var pairs = new TreeSet<String>();
      for (var edge : merge.signalEdges()) {
        var ends = edge.split(" -> ", 2);
        if (ends.length == 2) {
          pairs.add(overlap(ends[0], ends[1], domains));
        }
      }
      var line =
          "signal "
              + plan.signal()
              + "; merge "
              + merge.target()
              + " <- "
              + members
              + "; objects "
              + String.join(", ", pairs);
      merge.members().forEach(member -> evidence.put(member.predicate(), line));
    }
    return evidence;
  }

  private static String overlap(String a, String b, Map<String, Set<String>> domains) {
    var left = a.compareTo(b) <= 0 ? a : b;
    var right = left.equals(a) ? b : a;
    var leftObjects = domains.getOrDefault(left, Set.of());
    var rightObjects = domains.getOrDefault(right, Set.of());
    var shared = new TreeSet<>(leftObjects);
    shared.retainAll(rightObjects);
    var union = new TreeSet<>(leftObjects);
    union.addAll(rightObjects);
    var jaccard = union.isEmpty() ? 0.0 : (double) shared.size() / union.size();
    return left
        + " ~ "
        + right
        + " "
        + shared.size()
        + "/"
        + union.size()
        + " shared (Jaccard "
        + String.format(java.util.Locale.ROOT, "%.3f", jaccard)
        + ")";
  }

  /** A claim that has not been re-keyed away: the version planning and application act on. */
  public static boolean isLiveClaim(MemoryRecord record) {
    return isClaim(record) && !record.metadata().containsKey(REKEYED_TO_KEY);
  }

  /** Whether an open review item (#84) holds this record. */
  public static boolean isUnderReview(MemoryRecord record) {
    return "pending".equals(record.metadata().get(REVIEW_KEY));
  }

  private static String subjectOf(MemoryRecord record) {
    return record.metadata().get(SUBJECT);
  }

  private static String predicateOf(MemoryRecord record) {
    return record.metadata().get(PREDICATE);
  }

  /** Most claims first, then alphabetical: the order members are listed and targets chosen in. */
  private static Comparator<String> byWeight(Map<String, Integer> claimCounts) {
    return Comparator.comparing((String p) -> claimCounts.get(p))
        .reversed()
        .thenComparing(Comparator.naturalOrder());
  }

  private static String find(Map<String, String> parent, String x) {
    var root = x;
    while (parent.containsKey(root) && !parent.get(root).equals(root)) {
      root = parent.get(root);
    }
    return root;
  }

  private static void union(Map<String, String> parent, String a, String b) {
    var ra = find(parent, a);
    var rb = find(parent, b);
    if (!ra.equals(rb)) {
      // The alphabetically smaller root wins, so the grouping does not depend on visiting order.
      if (ra.compareTo(rb) < 0) {
        parent.put(rb, ra);
      } else {
        parent.put(ra, rb);
      }
    }
  }

  private static String sha256(String value) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      return java.util.HexFormat.of()
          .formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is required of every Java platform", e);
    }
  }
}
