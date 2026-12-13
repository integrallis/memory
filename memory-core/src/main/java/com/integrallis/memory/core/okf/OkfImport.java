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
package com.integrallis.memory.core.okf;

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.provenance.Verification;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.temporal.StaleAfter;
import com.integrallis.memory.api.temporal.TemporalValidity;
import com.integrallis.memory.core.MemoryStore;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * Imports an OKF v0.2 bundle into a scope (#19). Every concept becomes a candidate record admitted
 * through {@link MemoryStore#admit} with the authority {@link WriteAuthority#IMPORT}, so dedup,
 * contradiction detection and the write policy apply to an import exactly as to any other write.
 *
 * <p>Which v0.2 (#367): the normative text, {@code
 * GoogleCloudPlatform/knowledge-catalog/okf/SPEC.md} as last changed at {@code 62432a0}, where it
 * decides; okf-agent-memory's reading at {@code d0139dc} is still read wherever the two differ only
 * in spelling (a {@code YYYY-MM-DD} {@code stale_after}, a nested {@code attestation} block).
 * {@code docs/okf-import.md} lists each rule.
 *
 * <p>The mapping, and what has no home in the record model:
 *
 * <ul>
 *   <li>{@code type} becomes the type id, lower-cased; the body becomes the content (the title, or
 *       the description, when the body is empty);
 *   <li>{@code generated.at} becomes {@code validFrom}: when the concept became true. The record's
 *       {@code recordedAt} is the import, because that is when this store learned it;
 *   <li>{@code verified[]} becomes verification events at {@link Trust#CORROBORATED} (OKF records
 *       that someone checked, not how strongly). Every complete entry is carried, including one
 *       older than {@code generated.at}: the normative text makes the two independent;
 *   <li>the concept id becomes the claim key, subject {@code okf:<id>} and predicate {@code
 *       okf:concept}, so re-importing a changed concept supersedes the old reading rather than
 *       duplicating it; when only its front matter changed, the import closes the old reading
 *       itself, because admission compares claims only when their text differs;
 *   <li>{@code status} and {@code stale_after} become the record's authored lifecycle (#58), under
 *       the same keys ({@link com.integrallis.memory.api.model.AuthoredStatus}, {@link
 *       StaleAfter}), {@code stale_after} as the author wrote it (a datetime with an offset, or a
 *       date); a value OKF does not define is kept as {@code okf.*} and reported instead;
 *   <li>{@code attestation} becomes the record's {@link
 *       com.integrallis.memory.api.provenance.Attestation} (#59), under its {@code attestation.*}
 *       keys, which makes the memory attested rather than asserted; a block that cannot be read is
 *       kept as {@code okf.attestation} and reported instead;
 *   <li>a {@code type: Attested Computation} concept's top-level {@code runtime}, {@code
 *       computation}, {@code parameters}, {@code executor} and {@code attester} become its {@link
 *       com.integrallis.memory.api.provenance.ComputationContract}, under {@code contract.*}: how
 *       to run and check the computation. The memory stays asserted; a contract that cannot be read
 *       is kept key by key as {@code okf.*} and reported instead;
 *   <li>everything else ({@code title}, {@code description}, {@code resource}, {@code tags}, {@code
 *       governance}, {@code code_refs}, {@code sources}, {@code generated.by}, links and unknown
 *       keys) is kept verbatim as {@code okf.*} metadata and listed in the report as homeless:
 *       preserved, but nothing in the store acts on it.
 * </ul>
 *
 * <p>The record id is {@code <concept id>--<12 hex digits of the record's content hash>}, so the
 * same concept imported twice names the same record. A concept whose {@link #fingerprint} equals
 * its current reading's (the same statement, however its timestamps are spelt) is a {@code
 * DUPLICATE} and writes nothing, so a second import of an unchanged bundle is a no-op.
 */
public final class OkfImport {

  /** What happened to one concept. */
  public enum Outcome {
    /** Stored as a new memory. */
    ADMITTED,
    /** Stored, and the previous reading of the same concept was closed. */
    SUPERSEDED,
    /** Already stored with the same content: nothing written. */
    DUPLICATE,
    /**
     * Already stored with the same content, and re-confirmed: new verifications were added to the
     * stored reading (#367; the normative text allows re-confirmation without regeneration).
     */
    REVERIFIED,
    /** Refused by the scope's write policy: nothing written. */
    REFUSED,
    /** Not a usable concept (no front matter, no type, nothing to store): nothing written. */
    SKIPPED,
    /**
     * Could not be read or imported (a malformed file, a failed write); the detail says why. The
     * other concepts of the bundle are imported as usual (#367).
     */
    FAILED
  }

  /**
   * One concept's outcome.
   *
   * @param conceptId the bundle-relative path without {@code .md}
   * @param recordId the record it became or duplicates, or empty when skipped or refused
   * @param detail why, for anything other than a plain admission
   */
  public record Item(String conceptId, String recordId, Outcome outcome, String detail) {}

  /**
   * The outcome of one import.
   *
   * @param declaredVersion the bundle's {@code okf_version}
   * @param items one per concept file, in concept-id order
   * @param homeless per concept, the keys kept only as {@code okf.*} metadata
   * @param timestampWarnings one line per timestamp that was not read ({@code generated.at}, {@code
   *     verified[].at}, {@code stale_after}), with the concept and the reason: a value without a
   *     UTC offset is refused rather than read as UTC (#367), and this is how often that happened
   */
  public record Report(
      String declaredVersion,
      List<Item> items,
      SortedMap<String, List<String>> homeless,
      List<String> timestampWarnings) {

    public Report {
      items = List.copyOf(items);
      timestampWarnings = List.copyOf(timestampWarnings);
      var copy = new TreeMap<String, List<String>>();
      homeless.forEach((k, v) -> copy.put(k, List.copyOf(v)));
      homeless = Collections.unmodifiableSortedMap(copy);
    }

    /** The items with one outcome. */
    public List<Item> of(Outcome outcome) {
      return items.stream().filter(i -> i.outcome() == outcome).toList();
    }

    /**
     * The report as plain fields, in order: {@code declaredVersion}, {@code counts} (one per
     * outcome), {@code items} (each concept's {@code conceptId}, {@code recordId}, {@code outcome},
     * {@code detail}), {@code homeless} and {@code timestampWarnings}. The one shape every surface
     * writes (memory-server's import route, the command line in both modes), so they cannot differ.
     */
    public Map<String, Object> fields() {
      var counts = new java.util.LinkedHashMap<String, Object>();
      for (var outcome : Outcome.values()) {
        counts.put(outcome.name(), of(outcome).size());
      }
      var rows = new ArrayList<Map<String, Object>>();
      for (var item : items) {
        var row = new java.util.LinkedHashMap<String, Object>();
        row.put("conceptId", item.conceptId());
        row.put("recordId", item.recordId());
        row.put("outcome", item.outcome().name());
        row.put("detail", item.detail());
        rows.add(row);
      }
      var fields = new java.util.LinkedHashMap<String, Object>();
      fields.put("declaredVersion", declaredVersion);
      fields.put("counts", counts);
      fields.put("items", rows);
      fields.put("homeless", homeless);
      fields.put("timestampWarnings", timestampWarnings);
      return fields;
    }
  }

  /** The claim predicate every imported concept carries. */
  public static final String PREDICATE = "okf:concept";

  /** The prefix of the claim subject and of every preserved key. */
  public static final String PREFIX = "okf:";

  private static final String META = "okf.";

  /** The namespace this library writes its own keys under, in exports and projections. */
  static final String MEMORY_NAMESPACE = "memory.";

  /** Concept types that are this library's navigation, never imported as memories. */
  static final java.util.Set<String> NAVIGATION_TYPES =
      java.util.Set.of("memory-index", "memory-history", "memory-more");

  private OkfImport() {}

  /**
   * Imports the bundle at {@code bundle} into {@code scope} with no admission check of the
   * caller's. Package-private, for this package's tests: callers import through {@code
   * Memory.importOkf}, as a principal, or pass their own check to the public overload.
   */
  static Report importBundle(
      MemoryStore store,
      MemoryScope scope,
      Path bundle,
      Embedder embedder,
      AdmissionSettings settings,
      Instant now) {
    return importBundle(store, scope, bundle, embedder, settings, now, Access.UNCHECKED);
  }

  /**
   * What an import may do as its caller (#454 review).
   *
   * @param admissible the caller's admission checks on each new record: answers the record to
   *     store, or throws to refuse that concept
   * @param view whose reach the import acts with ({@link
   *     com.integrallis.memory.core.MemoryStore.CandidateAccess}): the concept's earlier readings
   *     are read through it, and every admission, supersession and re-verification the engine makes
   *     for the import is held to it, so an import never supersedes, re-verifies, deduplicates
   *     against or names a record outside the caller's reach
   * @param trust the trust the receiver gives this import: what every carried verification confers,
   *     and the record's own trust, never a level the bundle could declare
   * @param governor receives admission and supersession decisions after each concept releases the
   *     store's write lock; observer failures are logged without changing the committed import
   *     outcome
   */
  public record Access(
      java.util.function.UnaryOperator<MemoryRecord> admissible,
      com.integrallis.memory.core.MemoryStore.CandidateAccess view,
      Trust trust,
      com.integrallis.memory.api.admission.MemoryGovernor governor) {

    /** Import access without a host admission observer. */
    public Access(
        java.util.function.UnaryOperator<MemoryRecord> admissible,
        com.integrallis.memory.core.MemoryStore.CandidateAccess view,
        Trust trust) {
      this(admissible, view, trust, decision -> {});
    }

    /**
     * No checks, everything reachable, verifications conferring CORROBORATED: the package-private
     * store-level import this package's tests of the OKF mapping use (a verification at that level
     * is what makes an authored reading VALIDATED). Every surface imports through {@code
     * Memory.importOkf}, which passes the receiver's trust instead.
     */
    static final Access UNCHECKED =
        new Access(
            java.util.function.UnaryOperator.identity(),
            com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                "an OKF import with no caller: this package's tests of the mapping"),
            Trust.CORROBORATED);

    public Access {
      Objects.requireNonNull(admissible, "admissible");
      Objects.requireNonNull(view, "view");
      Objects.requireNonNull(trust, "trust");
      Objects.requireNonNull(governor, "governor");
    }
  }

  /**
   * Imports the bundle at {@code bundle} into {@code scope}, each concept's record first passed
   * through {@code admissible}: the caller's own admission checks, run before anything of that
   * concept is written (memory-facade passes the secured store's, so an import is held to the
   * access control and the PII policy a {@code remember} is). It answers the record to store or
   * throws to refuse it; a refusal is that concept's {@code REFUSED} outcome, with the exception's
   * message, and the other concepts are imported as usual. It must not change the content: an
   * import keeps a concept's text verbatim so that a second import of the same bundle stays a
   * no-op, so a record answered with other content (a redacting PII policy) is refused instead of
   * stored rewritten.
   */
  public static Report importBundle(
      MemoryStore store,
      MemoryScope scope,
      Path bundle,
      Embedder embedder,
      AdmissionSettings settings,
      Instant now,
      Access access) {
    Objects.requireNonNull(store, "store");
    Objects.requireNonNull(access, "access");
    Objects.requireNonNull(embedder, "embedder");
    Objects.requireNonNull(settings, "settings");
    var loaded = OkfBundle.load(bundle);
    var items = new ArrayList<Item>();
    var homeless = new TreeMap<String, List<String>>();
    loaded
        .unreadable()
        .forEach(
            (path, reason) ->
                items.add(
                    new Item(
                        path.endsWith(".md") ? path.substring(0, path.length() - 3) : path,
                        "",
                        Outcome.FAILED,
                        "unreadable: " + reason)));
    for (var concept : loaded.concepts().values()) {
      var decisions = new ArrayList<AdmissionDecision>();
      // One concept's failure (a malformed value, a failed write) is its own outcome and never
      // stops the others (#367).
      try {
        // Mapped once outside the lock, for what does not depend on the store: whether it is a
        // concept at all, and the embedding of its content.
        var readEpoch = store.erasureEpoch(scope);
        var draft = map(concept, scope, now, Vouched.NONE, access.trust());
        if (draft.skip() != null) {
          items.add(new Item(concept.id(), "", Outcome.SKIPPED, draft.skip()));
          continue;
        }
        // #696: the concept path is the stem of the record id, so a path holding the link
        // separator fails this concept alone; the bundle itself may be valid OKF.
        store.requireMintableId(scope, draft.record().id(), access.view());
        var embedding = embedder.embed(draft.record().content());
        // Read, compare, admit and supersede as one step under the store's write lock (#367), so
        // two imports of one concept cannot each admit a reading without seeing the other's. The
        // typed decision gate, a model call, is asked about the reading before that lock (#456).
        var imported =
            store.atomicallyGated(
                List.of(MemoryStore.GateCandidate.of(draft.record())),
                settings,
                access.view(),
                () -> {
                  store.requireEpoch(scope, readEpoch);
                  return importOne(
                      store, scope, concept, embedding, settings, now, readEpoch, access,
                      decisions);
                });
        if (!imported.homeless().isEmpty()) {
          homeless.put(concept.id(), imported.homeless());
        }
        items.add(imported.item());
      } catch (RuntimeException e) {
        items.add(new Item(concept.id(), "", Outcome.FAILED, OkfBundle.reasonOf(e)));
      } finally {
        // Includes retirements committed before a later operation failed. Never call a host's
        // summarizer under the import's store lock, nor misreport its failure as a failed import.
        for (var decision : decisions) {
          try {
            access.governor().onAdmission(decision);
          } catch (RuntimeException observerFailed) {
            System.getLogger(OkfImport.class.getName())
                .log(System.Logger.Level.WARNING, "OKF admission observer failed", observerFailed);
          }
        }
      }
    }
    items.sort(java.util.Comparator.comparing(Item::conceptId));
    var timestampWarnings = new ArrayList<String>();
    homeless.forEach(
        (concept, keys) ->
            keys.stream()
                .filter(OkfImport::isTimestampWarning)
                .forEach(k -> timestampWarnings.add(concept + ": " + k)));
    return new Report(loaded.declaredVersion(), items, homeless, timestampWarnings);
  }

  /** The detail of an earlier reading that arrived after a later one and was bounded by it. */
  static final String HISTORY = "admitted as history, bounded by ";

  /** One concept's outcome and the keys it left homeless. */
  private record Imported(Item item, List<String> homeless) {}

  /** Imports one concept against every stored reading of it; runs under the store's write lock. */
  private static Imported importOne(
      MemoryStore store,
      MemoryScope scope,
      OkfBundle.Concept concept,
      float[] embedding,
      AdmissionSettings settings,
      Instant now,
      long readEpoch,
      Access access,
      List<AdmissionDecision> decisions) {
    // Only the readings this caller may touch (#454 review): under agent privacy another agent's
    // reading of the same concept is neither superseded, re-verified nor named.
    var all = touchable(store.history(scope, PREFIX + concept.id(), PREDICATE), access);
    // An earlier import of this concept that stopped between its admit and its supersede (a
    // failed write) left its reading marked pending. That supersession is finished first, through
    // the same gated supersedeReading, and only that one: a reading a gate decision left current
    // carries no mark, and no later import reverses the gate (#367).
    var repaired =
        completePending(
            access.view(), store, scope, current(all), settings, now, readEpoch, decisions);
    if (!repaired.isEmpty()) {
      all = touchable(store.history(scope, PREFIX + concept.id(), PREDICATE), access);
    }
    var vouched = Vouched.of(all);
    var mapped = map(concept, scope, now, vouched, access.trust());
    var priors = current(all);
    var content = fingerprint(mapped.record());
    var earlier = all;
    if (!earlier.isEmpty() && earlier.stream().noneMatch(p -> fingerprint(p).equals(content))) {
      // Changed content: no earlier reading of the concept, open or closed, says this. Judged
      // against the whole history, so closing the previous reading first does not skip rule (c)'s
      // date clause (#367).
      mapped =
          map(
              concept,
              scope,
              now,
              vouched.changedFrom(
                  String.join(",", earlier.stream().map(MemoryRecord::id).toList())),
              access.trust());
    }
    MemoryRecord record;
    try {
      record =
          Objects.requireNonNull(access.admissible().apply(mapped.record()), "admissible record");
    } catch (RuntimeException refusedByCaller) {
      return new Imported(
          new Item(
              concept.id(), "", Outcome.REFUSED, repaired + OkfBundle.reasonOf(refusedByCaller)),
          mapped.homeless());
    }
    if (!record.content().equals(mapped.record().content())
        || !record.id().equals(mapped.record().id())) {
      return new Imported(
          new Item(
              concept.id(),
              "",
              Outcome.REFUSED,
              repaired
                  + "the admission checks would store this concept rewritten (a redacting PII"
                  + " policy); an import keeps the text verbatim, so it is refused instead"),
          mapped.homeless());
    }
    // Unchanged once normalised (#367): the same content and keys, however the timestamps are
    // spelt, is no new reading.
    var unchanged = priors.stream().filter(p -> sameReading(p, record)).findFirst();
    if (unchanged.isPresent()) {
      // Re-confirmation without regeneration ("facts can be re-confirmed without regeneration",
      // SPEC.md:392-393): a verification this reading does not hold yet, which rule (c) carried
      // (so it has vouched for no other content), is added to the stored reading.
      var stored = unchanged.get();
      var held = new java.util.HashSet<String>();
      Verification.allOf(stored.metadata()).forEach(v -> held.add(Vouched.key(v)));
      var added =
          Verification.allOf(record.metadata()).stream()
              .filter(v -> !held.contains(Vouched.key(v)))
              .toList();
      if (added.isEmpty()) {
        return new Imported(
            new Item(concept.id(), stored.id(), Outcome.DUPLICATE, repaired + "unchanged"),
            mapped.homeless());
      }
      store.addVerifications(scope, stored.id(), added, readEpoch, access.view());
      return new Imported(
          new Item(
              concept.id(),
              stored.id(),
              Outcome.REVERIFIED,
              repaired + "unchanged; added " + positionsOf(concept, added)),
          mapped.homeless());
    }
    // When a supersession must follow, the reading is admitted marked pending, and the mark is
    // cleared once the supersession is settled, so a failed write between the two is recognisable.
    var decision =
        priors.isEmpty()
            ? store.admit(
                record, embedding, settings, decisions::add, now, readEpoch, access.view())
            : store.admitForSupersession(
                record, embedding, settings, now, readEpoch, access.view());
    // A pending admission is not offered until the supersession decisions below settle it.
    if (!priors.isEmpty() && !(decision instanceof AdmissionDecision.Admitted)) {
      decisions.add(decision);
    }
    switch (decision) {
      case AdmissionDecision.Refused refused -> {
        return new Imported(
            new Item(concept.id(), "", Outcome.REFUSED, repaired + refused.reason()),
            mapped.homeless());
      }
      case AdmissionDecision.ExactDuplicate duplicate -> {
        return new Imported(
            new Item(
                concept.id(), duplicate.existingId(), Outcome.DUPLICATE, repaired + "unchanged"),
            mapped.homeless());
      }
      default -> {}
    }
    // What admission decided about the one incumbent it compared, then every other current
    // reading, which admission did not compare (it compares one incumbent, and only when the text
    // differs): each is superseded by the new reading through the store's gated supersedeReading,
    // so after an import the only readings current beside the new one are those a gate kept.
    var closed = new ArrayList<String>();
    var refused = new ArrayList<String>();
    var bounded = new ArrayList<String>();
    var compared = note(decision, closed, refused, bounded);
    if (bounded.isEmpty()) {
      for (var prior : priors) {
        var open = store.get(scope, prior.id()).map(r -> r.validity().isOpenValidity());
        if (prior.id().equals(record.id()) || prior.id().equals(compared) || !open.orElse(false)) {
          continue;
        }
        var superseded =
            store.supersedeReading(
                scope, prior.id(), record.id(), settings, now, readEpoch, access.view());
        decisions.add(superseded);
        note(superseded, closed, refused, bounded);
        if (!bounded.isEmpty()) {
          break;
        }
      }
    }
    if (!priors.isEmpty()) {
      store.settleSupersession(scope, record.id(), readEpoch);
    }
    Item item;
    if (!bounded.isEmpty()) {
      item =
          new Item(
              concept.id(), record.id(), Outcome.ADMITTED, HISTORY + String.join(",", bounded));
    } else if (!refused.isEmpty()) {
      item = new Item(concept.id(), record.id(), Outcome.ADMITTED, String.join("; ", refused));
    } else if (!closed.isEmpty()) {
      item =
          new Item(
              concept.id(), record.id(), Outcome.SUPERSEDED, "closed " + String.join(",", closed));
    } else {
      item = new Item(concept.id(), record.id(), Outcome.ADMITTED, decisionName(decision));
    }
    return new Imported(
        new Item(item.conceptId(), item.recordId(), item.outcome(), repaired + item.detail()),
        mapped.homeless());
  }

  /**
   * Sorts one supersession decision about the new reading into what it closed, what a gate refused
   * (naming the reading the gate kept), and what bounded the new reading as history.
   *
   * @return the id of the reading the decision compared the new one with, or null
   */
  private static String note(
      AdmissionDecision decision, List<String> closed, List<String> refused, List<String> bounded) {
    switch (decision) {
      case AdmissionDecision.Contradicts c -> {
        if (c.candidate().validity().isOpenValidity()) {
          closed.add(c.invalidatedId());
        } else {
          bounded.add(c.invalidatedId());
        }
        return c.invalidatedId();
      }
      case AdmissionDecision.RoleOutranked held -> {
        refused.add("RoleOutranked: lower-role author may not override " + held.incumbentId());
        return held.incumbentId();
      }
      case AdmissionDecision.SpeakerPrecedenceHeld held -> {
        refused.add(
            "SpeakerPrecedenceHeld: an assistant claim may not override " + held.unseatedId());
        return held.unseatedId();
      }
      case AdmissionDecision.SupersessionDenied denied -> {
        refused.add(
            "SupersessionDenied: "
                + denied.deniedAuthority()
                + " may not supersede "
                + denied.unseatedId());
        return denied.unseatedId();
      }
      case AdmissionDecision.ContradictsUntrusted untrusted -> {
        refused.add(
            "ContradictsUntrusted: "
                + untrusted.candidateTrust()
                + " may not retire "
                + untrusted.unseatedId()
                + " at "
                + untrusted.incumbentTrust());
        return untrusted.unseatedId();
      }
      default -> {
        return null;
      }
    }
  }

  /** The open, current readings among {@code readings}. */
  private static List<MemoryRecord> current(List<MemoryRecord> readings) {
    return readings.stream()
        .filter(r -> r.validity().isOpenValidity() && r.validity().isCurrentRecord())
        .toList();
  }

  /** What superseding a set of readings with one did, as an item's outcome and detail. */
  private record Superseded(Outcome outcome, String detail) {}

  /**
   * Supersedes each of {@code priors} with the stored reading {@code supersedingId}, through the
   * store's gated supersedeReading, and says what happened.
   */
  private static Superseded supersedeAll(
      com.integrallis.memory.core.MemoryStore.CandidateAccess view,
      MemoryStore store,
      MemoryScope scope,
      String supersedingId,
      List<MemoryRecord> priors,
      AdmissionSettings settings,
      Instant now,
      long readEpoch,
      List<AdmissionDecision> decisions) {
    var closed = new ArrayList<String>();
    var refused = new ArrayList<String>();
    var bounded = new ArrayList<String>();
    for (var prior : priors) {
      if (prior.id().equals(supersedingId)) {
        continue;
      }
      var superseded =
          store.supersedeReading(scope, prior.id(), supersedingId, settings, now, readEpoch, view);
      decisions.add(superseded);
      note(superseded, closed, refused, bounded);
    }
    if (!refused.isEmpty()) {
      return new Superseded(Outcome.ADMITTED, String.join("; ", refused));
    }
    if (!bounded.isEmpty()) {
      return new Superseded(Outcome.ADMITTED, HISTORY + String.join(",", bounded));
    }
    return new Superseded(Outcome.SUPERSEDED, "closed " + String.join(",", closed));
  }

  /**
   * Finishes the supersession of every current reading still marked {@link
   * MemoryStore#SUPERSESSION_PENDING_KEY}: an earlier import admitted it and failed before
   * superseding. Each such reading supersedes the other, unmarked current readings through the
   * gated supersedeReading, as that import would have, and its mark is cleared.
   *
   * @return a detail prefix ({@code "repaired: ...; "}), or "" when nothing was pending
   */
  private static String completePending(
      com.integrallis.memory.core.MemoryStore.CandidateAccess view,
      MemoryStore store,
      MemoryScope scope,
      List<MemoryRecord> current,
      AdmissionSettings settings,
      Instant now,
      long readEpoch,
      List<AdmissionDecision> decisions) {
    var notes = new ArrayList<String>();
    for (var pending : current) {
      if (!pending.metadata().containsKey(MemoryStore.SUPERSESSION_PENDING_KEY)) {
        continue;
      }
      var others =
          current.stream()
              .filter(r -> !r.id().equals(pending.id()))
              .filter(r -> !r.metadata().containsKey(MemoryStore.SUPERSESSION_PENDING_KEY))
              .toList();
      var outcome =
          supersedeAll(
              view, store, scope, pending.id(), others, settings, now, readEpoch, decisions);
      var settled = store.settleSupersession(scope, pending.id(), readEpoch);
      // The previous attempt may have closed its last incumbent before failing to clear the mark.
      // There is then no supersession decision above to offer the recovered current reading.
      if (others.isEmpty()) {
        settled.ifPresent(record -> decisions.add(new AdmissionDecision.Admitted(record)));
      }
      notes.add(pending.id() + " " + (others.isEmpty() ? "settled" : outcome.detail()));
    }
    return notes.isEmpty() ? "" : "repaired: " + String.join(", ", notes) + "; ";
  }

  /**
   * What an imported reading says, normalised (#367): its type, its content, and the keys the
   * import writes, with {@code stale_after} as its instant. Two readings with the same fingerprint
   * say the same thing however their timestamps were spelt. Left out: {@code validFrom}, which
   * defaults to the import's own instant when a concept has no {@code generated}, so including it
   * made an unchanged concept differ from itself on a later day; how the content was generated
   * ({@code okf.generated.*}); verifications; and every key the store adds after admission
   * (supersession pointers, trust, access). A verification records this fingerprint as the content
   * it vouched for. A SHA-256, hex.
   */
  private static String sha256(String text) {
    try {
      return java.util.HexFormat.of()
          .formatHex(
              java.security.MessageDigest.getInstance("SHA-256")
                  .digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  static String fingerprint(MemoryRecord record) {
    var out = new StringBuilder();
    out.append(record.typeId()).append('\u0000');
    out.append(record.content()).append('\u0000');
    for (var entry : new TreeMap<>(record.metadata()).entrySet()) {
      var key = entry.getKey();
      if (!isImportOwned(key) || key.startsWith(META + "generated.")) {
        continue;
      }
      var value =
          key.equals(StaleAfter.KEY)
              ? StaleAfter.parse(entry.getValue()).map(Instant::toString).orElse(entry.getValue())
              : entry.getValue();
      out.append(key).append('\u0001').append(value).append('\u0000');
    }
    try {
      return java.util.HexFormat.of()
          .formatHex(
              java.security.MessageDigest.getInstance("SHA-256")
                  .digest(out.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * Whether a stored reading already says what a candidate says: the same {@link #fingerprint} and
   * the same {@code generated.by}. A moved {@code generated.at} alone is not a new reading: the
   * concept was regenerated into the same content (#367).
   */
  static boolean sameReading(MemoryRecord stored, MemoryRecord candidate) {
    return fingerprint(stored).equals(fingerprint(candidate))
        && java.util.Objects.equals(
            stored.metadata().get(META + "generated.by"),
            candidate.metadata().get(META + "generated.by"));
  }

  private static boolean isImportOwned(String key) {
    return key.startsWith(META)
        || key.startsWith(com.integrallis.memory.api.provenance.Attestation.PREFIX)
        || key.startsWith(com.integrallis.memory.api.provenance.ComputationContract.PREFIX)
        || key.equals("subject")
        || key.equals("predicate")
        || key.equals(WriteAuthority.KEY)
        || key.equals(com.integrallis.memory.api.model.AuthoredStatus.KEY)
        || key.equals(StaleAfter.KEY);
  }

  private static String decisionName(AdmissionDecision decision) {
    return decision instanceof AdmissionDecision.Admitted
        ? ""
        : decision.getClass().getSimpleName();
  }

  /** A concept's candidate record and homeless keys, or why it cannot be one. */
  record Mapped(MemoryRecord record, List<String> homeless, String skip) {}

  /**
   * Rule (c)'s memory (#367): for each verification entry ({@code by|at}) already carried on some
   * reading of the concept, the content fingerprints it vouched for.
   */
  record Vouched(java.util.Map<String, Set<String>> byEntry, String changedFrom) {
    /** None: a first import, where every complete verification is carried. */
    static final Vouched NONE = new Vouched(java.util.Map.of(), null);

    /**
     * The same, for a re-import that supersedes the readings {@code ids} with changed content: an
     * entry older than the new {@code generated.at} is then not carried (rule (c)).
     */
    Vouched changedFrom(String ids) {
      return new Vouched(byEntry, ids);
    }

    /**
     * What each {@code by|at} entry has vouched for across every reading of a concept, closed ones
     * included: the fingerprint its note records, or, for an entry stored before notes, the
     * fingerprint of the reading it sits on.
     */
    static Vouched of(List<MemoryRecord> readings) {
      var map = new java.util.HashMap<String, Set<String>>();
      for (var reading : readings) {
        for (var v : Verification.allOf(reading.metadata())) {
          var note = v.note().orElse("");
          var vouched =
              note.startsWith(VERIFIED_CONTENT)
                  ? note.substring(VERIFIED_CONTENT.length())
                  : fingerprint(reading);
          map.computeIfAbsent(key(v), k -> new java.util.HashSet<>()).add(vouched);
        }
      }
      return new Vouched(java.util.Map.copyOf(map), null);
    }

    /** The fingerprints {@code v} has vouched for; empty when it has never been carried. */
    Set<String> of(Verification v) {
      return byEntry.getOrDefault(key(v), Set.of());
    }

    static String key(Verification v) {
      return v.by() + "|" + v.at();
    }
  }

  /** The note a carried verification records: the fingerprint of the content it verified. */
  static final String VERIFIED_CONTENT = "okf: verified content sha256:";

  /** The readings a caller may touch, in their order. */
  private static List<MemoryRecord> touchable(List<MemoryRecord> readings, Access access) {
    return readings.stream().filter(access.view().admits()).toList();
  }

  /** The pure mapping from a concept to a candidate record on its first import. */
  static Mapped map(OkfBundle.Concept concept, MemoryScope scope, Instant now) {
    return map(concept, scope, now, Vouched.NONE, Trust.REPORTED);
  }

  static Mapped map(OkfBundle.Concept concept, MemoryScope scope, Instant now, Vouched vouched) {
    return map(concept, scope, now, vouched, Trust.REPORTED);
  }

  /**
   * The pure mapping from a concept to a candidate record; {@code vouched} is what each
   * verification entry has already vouched for on the concept's earlier readings.
   */
  static Mapped map(
      OkfBundle.Concept concept, MemoryScope scope, Instant now, Vouched vouched, Trust trust) {
    if (!concept.parsed()) {
      return new Mapped(null, List.of(), "no front matter");
    }
    var type = typeId(concept.type());
    if (type.isEmpty()) {
      return new Mapped(null, List.of(), "no type");
    }
    if (NAVIGATION_TYPES.contains(type)) {
      // A memory export's or projection's own index concept: navigation, not a memory.
      return new Mapped(null, List.of(), "navigation concept (" + type + ")");
    }
    var content = concept.body().strip();
    if (content.isEmpty()) {
      content =
          !concept.title().isBlank() ? concept.title().strip() : concept.description().strip();
    }
    if (content.isEmpty()) {
      return new Mapped(null, List.of(), "no body, title or description to store");
    }

    var metadata = new TreeMap<String, String>();
    var homeless = new ArrayList<String>();
    metadata.put(WriteAuthority.KEY, WriteAuthority.IMPORT.name());
    // The receiver decides how far an import is believed (#454 review); REPORTED is the absent key.
    if (trust != Trust.REPORTED) {
      metadata.put(Trust.TRUST_KEY, trust.declared());
    }
    if (trust.compareTo(Trust.REPORTED) > 0) {
      // What raised it (#515 review): the import, whose trust the receiver assigned.
      metadata.put(Trust.RAISED_BY_KEY, "okf-import");
    }
    metadata.put("subject", PREFIX + concept.id());
    metadata.put("predicate", PREDICATE);
    if (!concept.type().strip().equals(type)) {
      // The type id is lower-cased; the original spelling is kept so an export can restore it.
      metadata.put(META + "type", concept.type().strip());
    }
    keep(metadata, homeless, "title", concept.title());
    keep(metadata, homeless, "description", concept.description());
    keep(metadata, homeless, "resource", concept.resource());
    keep(metadata, homeless, "tags", String.join(",", concept.tags()));
    // The authored lifecycle (#58) is first-class under OKF's own names. A value that is not one
    // OKF defines stays homeless, verbatim, with the reason: carrying a misspelt status as if it
    // were read, or guessing a date, would act on something the author did not write.
    var status = com.integrallis.memory.api.model.AuthoredStatus.parse(concept.status());
    if (status.isPresent()) {
      metadata.put(com.integrallis.memory.api.model.AuthoredStatus.KEY, status.get().declared());
    } else if (keep(metadata, homeless, "status", concept.status())) {
      homeless.add("status (not carried as lifecycle: not draft|stable|deprecated)");
    }
    keep(metadata, homeless, "governance", concept.governance());
    // Stored as the author wrote it: the instant is derived on read, so +00:00 is never rewritten
    // to Z and an export writes back what came in (#367).
    var staleAfter = StaleAfter.declared(concept.staleAfter());
    if (staleAfter.isPresent()) {
      metadata.put(StaleAfter.KEY, staleAfter.get());
    } else if (keep(metadata, homeless, "stale_after", concept.staleAfter())) {
      homeless.add(
          "stale_after (not carried as lifecycle: "
              + StaleAfter.problem(concept.staleAfter()).orElse("unreadable")
              + ")");
    }
    keep(metadata, homeless, "code_refs", String.join(",", concept.codeRefs()));
    keep(metadata, homeless, "links", String.join(",", concept.links()));
    if (!concept.sources().isEmpty()) {
      keep(metadata, homeless, "sources", json(concept.sources()));
    }
    var generatedAt = Instant.MIN;
    if (concept.generated() != null) {
      keep(metadata, homeless, "generated.by", concept.generated().getOrDefault("by", ""));
      var at = OkfBundle.parseTimestamp(concept.generated().getOrDefault("at", ""));
      if (at != null) {
        generatedAt = at.toInstant();
      } else if (keep(metadata, homeless, "generated.at", concept.generated().get("at"))) {
        homeless.add(
            "generated.at (not read: "
                + OkfBundle.timestampProblem(concept.generated().get("at"))
                + ")");
      }
    }
    // Every complete verification is carried, whenever it happened relative to generated.at: the
    // normative text says verified "is independent of generated.at: content can change without
    // re-confirmation, and facts can be re-confirmed without regeneration" (SPEC.md:392-393), and
    // its own worked example verifies before it regenerates (SPEC.md:937-938, :987-988). This is
    // not the native rule in MemoryStore.verify, which compares a live check with recordedAt, the
    // moment this store learned the fact; see docs/okf-import.md (#367).
    var verifications = new ArrayList<Verification>();
    var positions = new ArrayList<Integer>();
    for (var i = 0; i < concept.verified().size(); i++) {
      var v = concept.verified().get(i);
      var at = OkfBundle.parseTimestamp(v.getOrDefault("at", ""));
      var by = v.getOrDefault("by", "");
      if (by.isBlank() || v.getOrDefault("at", "").isBlank()) {
        homeless.add("verified[" + i + "] (not carried: incomplete)");
        continue;
      }
      if (at == null) {
        homeless.add(
            "verified[" + i + "] (not carried: " + OkfBundle.timestampProblem(v.get("at")) + ")");
        continue;
      }
      // The trust the receiver gives this import, never a level of the bundle's (#454 review): a
      // `verified:` line is a claim of the sender's, and carrying it at CORROBORATED let any bundle
      // raise a memory's standing by writing one.
      verifications.add(Verification.by(by, at.toInstant(), trust));
      positions.add(i);
    }
    // The normative text's Attested Computation (SPEC.md §10.2) puts its contract at the top level.
    // It describes how to run and check a computation, not a value one produced, so it is carried
    // as a ComputationContract and never as an Attestation (#367). One this reader cannot read
    // stays verbatim, key by key, with the reason.
    var contractKeys = java.util.Set.<String>of();
    if (OkfComputationContract.isContractType(concept.type())) {
      var read = OkfComputationContract.read(concept.extra());
      if (read.contract() != null) {
        read.contract().putInto(metadata);
        contractKeys = OkfComputationContract.KEYS;
      } else {
        homeless.add("attested computation (not carried as contract: " + read.problem() + ")");
      }
    }
    for (var extra : concept.extra().entrySet()) {
      if (contractKeys.contains(extra.getKey())) {
        continue;
      }
      if (extra.getKey().equals("attestation")) {
        // An attested computation (#59) is first-class under Attestation's keys. A block this
        // reader cannot read stays homeless, verbatim, with the reason: a guessed attestation
        // would claim a computation the author did not describe.
        var read = OkfAttestation.read(extra.getValue());
        if (read.attestation() != null) {
          read.attestation().putInto(metadata);
        } else if (keep(metadata, homeless, "attestation", extra.getValue())) {
          homeless.add("attestation (not carried as attestation: " + read.problem() + ")");
        }
        continue;
      }
      if (extra.getKey().startsWith(MEMORY_NAMESPACE)) {
        // This library's own keys in an export or projection (validity, hash, id): read by our
        // own reader, not by the generic import, and said so rather than absorbed as metadata.
        homeless.add(extra.getKey() + " (ignored: memory.* is read only by this library's reader)");
        continue;
      }
      keep(metadata, homeless, extra.getKey(), decodeQuoted(extra.getValue()));
    }
    keep(metadata, homeless, "path", concept.path());
    homeless.remove("path");

    var validFrom = generatedAt.equals(Instant.MIN) ? now : generatedAt;
    var unverified =
        new MemoryRecord(
            "draft",
            scope,
            type,
            content,
            metadata,
            TemporalValidity.startingAt(validFrom, now),
            now,
            0L,
            MemoryRecord.DEFAULT_IMPORTANCE,
            com.integrallis.memory.api.security.AccessPolicy.defaults());
    // Rule (c), the owner's decision on #367. A carried verification records the fingerprint of
    // the content it vouched for, and that note is read back from every reading of the concept,
    // closed ones included (Vouched). On a first import and on an unchanged re-import (a
    // re-confirmation included) an entry is carried whatever its date relative to generated.at:
    // the normative text makes the two independent (SPEC.md:392-393). On a re-import that
    // supersedes the concept with changed content, an entry is not carried when it is older than
    // the new generated.at (it cannot have checked text written after it), or when it already
    // vouched for other content. Otherwise a check of earlier content would make a changed reading
    // VALIDATED (IdentityProfile: an edited statement is unverified until checked), and a check
    // dropped once would come back one import later.
    var fingerprint = fingerprint(unverified);
    var carried = new ArrayList<Verification>();
    for (var k = 0; k < verifications.size(); k++) {
      var v = verifications.get(k);
      if (vouched.changedFrom() != null
          && !generatedAt.equals(Instant.MIN)
          && v.at().isBefore(generatedAt)) {
        homeless.add(
            "verified["
                + positions.get(k)
                + "] (not carried: older than generated.at, and the concept's content changed since"
                + " reading "
                + vouched.changedFrom()
                + ")");
        continue;
      }
      var before = vouched.of(v);
      if (!before.isEmpty() && !before.contains(fingerprint)) {
        homeless.add(
            "verified["
                + positions.get(k)
                + "] (not carried: it vouched for other content of this concept (sha256:"
                + String.join(",", before.stream().sorted().map(f -> f.substring(0, 12)).toList())
                + "), not this content)");
        continue;
      }
      carried.add(
          new Verification(
              v.by(),
              v.at(),
              v.conferred(),
              java.util.Optional.of(VERIFIED_CONTENT + fingerprint)));
    }
    if (!carried.isEmpty()) {
      metadata.put(Verification.VERIFIED_KEY, Verification.encode(carried));
    }
    var draft =
        new MemoryRecord(
            "draft",
            scope,
            type,
            content,
            metadata,
            unverified.validity(),
            now,
            0L,
            MemoryRecord.DEFAULT_IMPORTANCE,
            unverified.access());
    // The content hash covers the segment but not the agent, so two agents importing the same text
    // would name the same record and the second write would replace the first (#454 review). An
    // agent-scoped import mixes the agent into the suffix; a user-scoped one keeps the id it had.
    var suffix =
        scope.agentId().isEmpty()
            ? draft.contentHash()
            : sha256(draft.contentHash() + '\u001F' + scope.agentId().get());
    var id = concept.id() + "--" + suffix.substring(0, 12);
    return new Mapped(
        new MemoryRecord(
            id,
            scope,
            type,
            content,
            metadata,
            draft.validity(),
            now,
            0L,
            MemoryRecord.DEFAULT_IMPORTANCE,
            draft.access()),
        homeless,
        null);
  }

  /** The {@code verified[i]} positions in a concept of the given events. */
  private static String positionsOf(OkfBundle.Concept concept, List<Verification> events) {
    var keys = new java.util.HashSet<String>();
    events.forEach(v -> keys.add(Vouched.key(v)));
    var out = new ArrayList<String>();
    for (var i = 0; i < concept.verified().size(); i++) {
      var v = concept.verified().get(i);
      var at = OkfBundle.parseTimestamp(v.getOrDefault("at", ""));
      if (at != null && keys.contains(v.getOrDefault("by", "") + "|" + at.toInstant())) {
        out.add("verified[" + i + "]");
      }
    }
    return String.join(", ", out);
  }

  /**
   * A kept one-line value as the text it holds when it is a double-quoted YAML scalar that is a
   * valid JSON string (#367): {@code owner: "platform team"} keeps {@code platform team}, as a YAML
   * reader reads it. {@code OkfExport} writes back quoted any value that would otherwise be read
   * this way, so export followed by import is the identity. An invalid quoted string (a bad escape)
   * and every other value is kept verbatim.
   */
  static String decodeQuoted(String value) {
    if (value == null || value.contains("\n")) {
      return value;
    }
    var decoded = OkfBundle.decodeJsonString(value);
    return decoded == null ? value : decoded;
  }

  /** Whether a homeless entry reports a timestamp that was not read. */
  private static boolean isTimestampWarning(String entry) {
    return entry.startsWith("generated.at (not read:")
        || (entry.startsWith("verified[") && entry.contains("(not carried: '"))
        || entry.startsWith("stale_after (not carried as lifecycle:");
  }

  /** OKF's open concept type as a type id: lower-cased, anything else replaced by '-'. */
  static String typeId(String type) {
    return type.strip()
        .toLowerCase(Locale.ROOT)
        .replaceAll("[^a-z0-9_.-]+", "-")
        .replaceAll("^-+|-+$", "");
  }

  /** Keeps a value as {@code okf.<key>} and lists it as homeless; whether there was one. */
  private static boolean keep(
      Map<String, String> metadata, List<String> homeless, String key, String value) {
    if (value == null || value.isBlank()) {
      return false;
    }
    metadata.put(META + key, value);
    homeless.add(key);
    return true;
  }

  private static String json(List<Map<String, String>> list) {
    var out = new StringBuilder("[");
    for (var i = 0; i < list.size(); i++) {
      if (i > 0) {
        out.append(',');
      }
      out.append('{');
      var first = true;
      for (var entry : new TreeMap<>(list.get(i)).entrySet()) {
        if (!first) {
          out.append(',');
        }
        first = false;
        out.append(quote(entry.getKey())).append(':').append(quote(entry.getValue()));
      }
      out.append('}');
    }
    return out.append(']').toString();
  }

  private static String quote(String value) {
    var out = new StringBuilder("\"");
    for (var i = 0; i < value.length(); i++) {
      var c = value.charAt(i);
      switch (c) {
        case '"' -> out.append("\\\"");
        case '\\' -> out.append("\\\\");
        case '\n' -> out.append("\\n");
        case '\r' -> out.append("\\r");
        case '\t' -> out.append("\\t");
        default -> {
          if (c < 0x20) {
            out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
          } else {
            out.append(c);
          }
        }
      }
    }
    return out.append('"').toString();
  }
}
