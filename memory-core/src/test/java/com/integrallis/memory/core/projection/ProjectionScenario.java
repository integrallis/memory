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
package com.integrallis.memory.core.projection;

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.provenance.Verification;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import com.integrallis.memory.api.temporal.TemporalValidity;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * The store history the projection fixture ({@code projection/v1}) is a rendering of (#13).
 *
 * <p>Built through {@link MemoryStore}'s own operations at fixed instants, so every value the
 * fixture states — content hashes, validity bounds, journal sequences — is what the store actually
 * produces, never a hand-typed number. Covers each shape the format has to carry: a verified record
 * superseded by a successor, a record retracted with no successor, an agent- and session-scoped
 * record still current, an imported record whose transaction window was already closed, and an
 * attested computation (#59) beside the asserted records.
 */
final class ProjectionScenario {

  static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");

  static final Instant T_IMPORT = Instant.parse("2026-02-25T14:00:00Z");
  static final Instant T_EMAIL = Instant.parse("2026-03-01T09:00:00Z");
  static final Instant T_VERIFY = Instant.parse("2026-03-02T10:30:00Z");
  static final Instant T_FREEZE = Instant.parse("2026-03-05T16:45:00Z");
  static final Instant T_BUILD = Instant.parse("2026-03-09T08:15:00Z");
  static final Instant T_INVOICE = Instant.parse("2026-03-20T10:00:00Z");
  static final Instant T_PHONE = Instant.parse("2026-04-01T09:00:00Z");
  static final Instant T_LIFTED = Instant.parse("2026-04-15T12:00:00Z");

  /** Every record in the scope, current and closed, by id. */
  final Map<String, MemoryRecord> records;

  /** Every journal line the scenario wrote, in sequence order. */
  final List<AdmissionJournal.Entry> journal;

  private ProjectionScenario(
      Map<String, MemoryRecord> records, List<AdmissionJournal.Entry> journal) {
    this.records = records;
    this.journal = journal;
  }

  static ProjectionScenario run() {
    var lines = new ArrayList<AdmissionJournal.Entry>();
    try (var store = seed(lines)) {
      var byId = new java.util.TreeMap<String, MemoryRecord>();
      for (var record : store.records(SCOPE)) {
        byId.put(record.id(), record);
      }
      var ordered = new ArrayList<>(lines);
      ordered.sort(Comparator.comparingLong(AdmissionJournal.Entry::sequence));
      return new ProjectionScenario(Map.copyOf(byId), List.copyOf(ordered));
    }
  }

  /**
   * A store holding the scenario's history, journalling into {@code lines}; the caller closes it.
   */
  static MemoryStore seed(List<AdmissionJournal.Entry> lines) {
    var store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            null,
            RetrievalSettings.defaults().semanticOnly());
    store.admissionJournal(AdmissionJournal.inMemory(lines));

    // An import carrying a bitemporal history from elsewhere: the source system had already
    // closed this record's transaction window, which no local operation does.
    store.admit(
        new MemoryRecord(
            "office-address",
            SCOPE,
            MemoryType.SEMANTIC.id(),
            "The Austin office is at 500 Congress Avenue.",
            Map.of("authority", "IMPORT"),
            new TemporalValidity(
                Instant.parse("2025-06-01T00:00:00Z"),
                java.util.Set.of(),
                Instant.parse("2026-01-10T00:00:00Z"),
                Instant.parse("2026-02-20T00:00:00Z")),
            Instant.parse("2026-01-10T00:00:00Z"),
            0L,
            MemoryRecord.DEFAULT_IMPORTANCE,
            com.integrallis.memory.api.security.AccessPolicy.defaults()),
        new float[] {1, 0, 1},
        AdmissionSettings.defaults(),
        d -> {},
        T_IMPORT,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));

    var email =
        MemoryRecord.create(
            "contact-preference-1",
            SCOPE,
            MemoryType.SEMANTIC,
            "Jordan prefers email for project updates.",
            Map.of("authority", "HUMAN", "subject", "jordan", "predicate", "prefers_channel"),
            T_EMAIL);
    store.admit(
        email,
        new float[] {1, 0, 0},
        AdmissionSettings.defaults(),
        d -> {},
        T_EMAIL,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
    store.verify(SCOPE, email.id(), Verification.by("riley", T_VERIFY, Trust.CORROBORATED));

    store.admit(
        MemoryRecord.create(
            "billing-deploy-freeze",
            SCOPE,
            MemoryType.EPISODIC,
            "Deploys to the billing service are frozen on Fridays.",
            Map.of("authority", "AGENT"),
            T_FREEZE),
        new float[] {0, 1, 0},
        AdmissionSettings.defaults(),
        d -> {},
        T_FREEZE,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));

    store.admit(
        MemoryRecord.create(
            "build-before-pr",
            SCOPE.withAgent("planner").withSession("session-0309"),
            MemoryType.PROCEDURAL,
            "Run ./gradlew build before opening a pull request.",
            Map.of("authority", "AGENT_TOOL"),
            T_BUILD),
        new float[] {0, 0, 1},
        AdmissionSettings.defaults(),
        d -> {},
        T_BUILD,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));

    // An attested computation (#59): the value comes from a built-in computation, run here, and
    // carries its attestation; every other record in the scenario is asserted.
    var invoiceInputs = new java.util.LinkedHashMap<String, String>();
    invoiceInputs.put("net", "40.00");
    invoiceInputs.put("tax", "2.50");
    var invoiceMetadata = new java.util.HashMap<String, String>(Map.of("authority", "PIPELINE"));
    com.integrallis.memory.core.validation.AttestedComputationValidator.attest(
            "sum", invoiceInputs, "billing-batch", "pipeline:invoices")
        .putInto(invoiceMetadata);
    store.admit(
        MemoryRecord.create(
            "invoice-total",
            SCOPE,
            MemoryType.SEMANTIC,
            "The March invoice total is 42.50.",
            invoiceMetadata,
            T_INVOICE),
        new float[] {0, 1, 1},
        AdmissionSettings.defaults(),
        d -> {},
        T_INVOICE,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));

    var verified = store.get(SCOPE, email.id()).orElseThrow();
    store.supersede(
        SCOPE,
        email.id(),
        verified.contentHash(),
        MemoryRecord.create(
            "contact-preference-2",
            SCOPE,
            MemoryType.SEMANTIC,
            "Jordan prefers phone calls for project updates.",
            Map.of("authority", "HUMAN", "subject", "jordan", "predicate", "prefers_channel"),
            T_PHONE),
        new float[] {1, 1, 0},
        AdmissionSettings.defaults(),
        d -> {},
        T_PHONE,
        "riley",
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));

    store.invalidate(
        SCOPE,
        "billing-deploy-freeze",
        InvalidationClaim.of(T_LIFTED, InvalidationReason.RETRACTED, "riley", T_LIFTED));

    return store;
  }
}
