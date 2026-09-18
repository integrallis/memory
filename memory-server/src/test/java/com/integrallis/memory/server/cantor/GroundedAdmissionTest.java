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
package com.integrallis.memory.server.cantor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.temporal.ResourceDescriptor;
import com.integrallis.memory.api.temporal.ScopedTemporalQuery;
import com.integrallis.memory.api.temporal.StructuredGuardContract;
import com.integrallis.memory.api.temporal.TemporalQuery;
import com.integrallis.memory.facade.GuardedJournal;
import com.integrallis.memory.facade.GuardedMemorySession;
import com.integrallis.memory.server.guarded.GuardedServerSettings;
import com.integrallis.memory.store.embedded.FileDocumentStore;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GroundedAdmissionTest {
  static final Principal OWNER = Principal.agent("owner", "tenant", "subject");
  static final Principal STRANGER = Principal.agent("stranger", "tenant", "subject");
  static final ResourceDescriptor CREATOR =
      new ResourceDescriptor("bart", "profile", "test", "creator");
  static final ResourceDescriptor LANGUAGES =
      new ResourceDescriptor("bart", "profile", "test", "languages");

  static CantorCatalog catalog(Path dir) {
    var one = Map.<String, Object>of("writers", List.of("owner"), "cardinality", "one");
    var many = Map.<String, Object>of("writers", List.of("owner"), "cardinality", "many");
    var contract =
        new StructuredGuardContract(
            "cantor-guard-contract-v1",
            "catalog",
            LocalDate.of(2026, 1, 1),
            Set.of("owner"),
            Map.of("creator", CREATOR, "languages", LANGUAGES));
    var settings =
        new GuardedServerSettings(
            dir.toString(),
            Map.of("creator", one, "languages", many),
            contract,
            List.of(
                new com.integrallis.memory.server.structured.StructuredServerSettings.Account(
                    "0".repeat(64), "owner", "tenant", Set.of("subject"))));
    return new CantorCatalog(
        settings,
        Map.of("Bart Simpson", "bart", "B. Simpson", "bart"),
        Map.of("created-by", "creator", "speaks", "languages"),
        Map.of("created", "creator"));
  }

  static GuardedMemorySession session(
      com.integrallis.memory.api.store.DocumentStore store, CantorCatalog c) {
    return new GuardedMemorySession(
        MemoryScope.of("tenant", "subject"),
        new GuardedJournal(store, c.settings().policies(), c.settings().contract()),
        text -> new float[] {1, 0});
  }

  static Map<String, Object> request(String id, String text, long at) {
    var r = new LinkedHashMap<String, Object>();
    r.put("docId", id);
    r.put("text", text);
    r.put("recordedAt", at);
    r.put("validFrom", at);
    r.put("validTo", null);
    r.put("resourceId", "profile");
    r.put("environment", "test");
    return r;
  }

  static Map<String, Object> claim(
      String text, String quote, String subject, String relation, String value, String operation) {
    int start = text.indexOf(quote);
    assertThat(start).isGreaterThanOrEqualTo(0);
    return Map.of(
        "subject",
        subject,
        "relation",
        relation,
        "value",
        value,
        "operation",
        operation,
        "start",
        text.codePointCount(0, start),
        "end",
        text.codePointCount(0, start + quote.length()));
  }

  static Map<String, Object> query(
      GuardedMemorySession s, ResourceDescriptor descriptor, long valid, long known) {
    return s.retrieveScoped(
        OWNER,
        new ScopedTemporalQuery(
            new TemporalQuery("Value?", valid, known, 10, 10, "alias"), "catalog", descriptor));
  }

  @Test
  void sourceOrderedReplacementAndInverseAliasesPersistAndResumeWithoutModel(@TempDir Path dir) {
    var c = catalog(dir);
    var file = dir.resolve("journal.log");
    var calls = new AtomicInteger();
    String text = "7. Matt Groening created Bart Simpson.\n8. Ray Bradbury created B. Simpson.";
    var earlier =
        claim(
            text,
            "7. Matt Groening created Bart Simpson.",
            "Matt Groening",
            "created",
            "Bart Simpson",
            "assert");
    var later =
        claim(
            text,
            "8. Ray Bradbury created B. Simpson.",
            "Ray Bradbury",
            "created",
            "B. Simpson",
            "replace");
    var bridge =
        new GroundedAdmission(
            c,
            (stage, input) -> {
              calls.incrementAndGet();
              assertThat(stage).isEqualTo("extract");
              return Map.of("claims", List.of(later, earlier));
            });
    Map<String, Object> saved;
    try (var store = FileDocumentStore.strict(file)) {
      store.syncEveryWrite(true);
      var s = session(store, c);
      var result = bridge.ingest(s, OWNER, request("doc", text, 3));
      assertThat(result.get("status")).isEqualTo("accepted");
      assertThat(query(s, CREATOR, 3, 3).toString())
          .contains("Ray Bradbury")
          .doesNotContain("Matt Groening created");
      saved = s.snapshot(OWNER);
      assertThat(saved.toString())
          .contains("source_serial=7", "source_serial=8", "source_text=" + text, "recorded_at=3");
    }
    try (var store = FileDocumentStore.strict(file)) {
      var s = session(store, c);
      assertThat(s.snapshot(OWNER)).isEqualTo(saved);
      assertThat(bridge.ingest(s, OWNER, request("doc", text, 3)).get("replayed")).isEqualTo(true);
      assertThat(calls.get()).isEqualTo(1);
      assertThat(s.snapshot(OWNER)).isEqualTo(saved);
      assertThatThrownBy(() -> bridge.ingest(s, OWNER, request("doc", text + "!", 3)))
          .isInstanceOf(IllegalArgumentException.class);
      assertThat(calls.get()).isEqualTo(1);
    }
  }

  @Test
  void laterDocumentReplaceRetainsHistoricalKnowledgeAndManyAdd(@TempDir Path dir) {
    var c = catalog(dir);
    try (var store = new InMemoryDocumentStore()) {
      var s = session(store, c);
      String a = "Bart Simpson was created by Matt Groening.";
      String b = "B. Simpson was created by Ray Bradbury.";
      new GroundedAdmission(
              c,
              (x, r) ->
                  Map.of(
                      "claims",
                      List.of(
                          claim(a, a, "Bart Simpson", "created-by", "Matt Groening", "assert"))))
          .ingest(s, OWNER, request("old", a, 1));
      var later = request("new", b, 5);
      later.put("validFrom", 2);
      new GroundedAdmission(
              c,
              (x, r) ->
                  Map.of(
                      "claims",
                      List.of(claim(b, b, "B. Simpson", "creator", "Ray Bradbury", "replace"))))
          .ingest(s, OWNER, later);
      assertThat(query(s, CREATOR, 3, 4).toString())
          .contains("Matt Groening")
          .doesNotContain("Ray Bradbury");
      assertThat(query(s, CREATOR, 3, 5).toString())
          .contains("Ray Bradbury")
          .doesNotContain("Matt Groening");
      String languages = "Bart Simpson speaks Italian. Bart Simpson speaks Swedish.";
      var claims =
          List.of(
              claim(
                  languages,
                  "Bart Simpson speaks Italian.",
                  "Bart Simpson",
                  "speaks",
                  "Italian",
                  "add"),
              claim(
                  languages,
                  "Bart Simpson speaks Swedish.",
                  "Bart Simpson",
                  "languages",
                  "Swedish",
                  "add"));
      new GroundedAdmission(c, (x, r) -> Map.of("claims", claims))
          .ingest(s, OWNER, request("languages", languages, 6));
      assertThat(query(s, LANGUAGES, 6, 6).toString()).contains("Italian", "Swedish");
    }
  }

  @Test
  void malformedOrUnknownProposalRejectsWholeBatchAndKeepsDiagnostics(@TempDir Path dir) {
    var c = catalog(dir);
    try (var store = new InMemoryDocumentStore()) {
      var s = session(store, c);
      var before = s.snapshot(OWNER);
      String text = "Bart Simpson speaks Italian.";
      var good = claim(text, text, "Bart Simpson", "languages", "Italian", "add");
      for (var bad :
          List.of(
              Map.of("subject", "Bart Simpson"),
              claim(text, text, "unknown", "languages", "Italian", "add"),
              claim(text, text, "Bart Simpson", "languages", "Ital", "add"),
              claim(text, text, "Bart Simpson", "languages", "Italian", "replace"))) {
        var result =
            new GroundedAdmission(c, (x, r) -> Map.of("claims", List.of(good, bad)))
                .ingest(s, OWNER, request("bad", text, 1));
        assertThat(result.get("status")).isEqualTo("rejected");
        assertThat(result.get("diagnostics").toString()).isNotEqualTo("[]");
        assertThat(result.get("proposals").toString()).contains("Italian");
        assertThat(s.snapshot(OWNER)).isEqualTo(before);
      }
    }
  }

  @Test
  void unicodeCodepointSpanAndUnauthorizedWriterCannotRetire(@TempDir Path dir) {
    var c = catalog(dir);
    try (var store = new InMemoryDocumentStore()) {
      var s = session(store, c);
      String text = "😀 notes\n12. Bart Simpson was created by Matt Groening.";
      var claim =
          claim(
              text,
              "12. Bart Simpson was created by Matt Groening.",
              "Bart Simpson",
              "creator",
              "Matt Groening",
              "assert");
      assertThat(
              new GroundedAdmission(c, (x, r) -> Map.of("claims", List.of(claim)))
                  .ingest(s, OWNER, request("old", text, 1))
                  .get("status"))
          .isEqualTo("accepted");
      String other = "Bart Simpson was created by Ray Bradbury.";
      var result =
          new GroundedAdmission(
                  c,
                  (x, r) ->
                      Map.of(
                          "claims",
                          List.of(
                              claim(
                                  other,
                                  other,
                                  "Bart Simpson",
                                  "creator",
                                  "Ray Bradbury",
                                  "replace"))))
              .ingest(s, STRANGER, request("attack", other, 2));
      assertThat(result.get("status")).isEqualTo("needs_review");
      assertThat(result.get("receipts").toString()).contains("unauthorized_source");
      assertThat(query(s, CREATOR, 2, 2).toString())
          .contains("Matt Groening")
          .doesNotContain("Ray Bradbury");
      assertThat(s.snapshot(OWNER).toString()).contains("source_serial=12", "source_span");
    }
  }

  @Test
  void malformedSpanAndModelAuthorityFieldsCannotEnterJournal(@TempDir Path dir) {
    var c = catalog(dir);
    try (var store = new InMemoryDocumentStore()) {
      var s = session(store, c);
      String text = "Bart Simpson speaks Italian.";
      var before = s.snapshot(OWNER);
      for (var change :
          List.of(
              Map.of("start", -1),
              Map.of("end", 1000),
              Map.of("source", "owner"),
              Map.of("cardinality", "one"),
              Map.of("validFrom", 0))) {
        var bad =
            new LinkedHashMap<>(claim(text, text, "Bart Simpson", "languages", "Italian", "add"));
        bad.putAll(change);
        assertThat(
                new GroundedAdmission(c, (x, r) -> Map.of("claims", List.of(bad)))
                    .ingest(s, OWNER, request("bad", text, 1))
                    .get("status"))
            .isEqualTo("rejected");
        assertThat(s.snapshot(OWNER)).isEqualTo(before);
      }
    }
  }

  @Test
  void overlappingFunctionalClaimsAndPartialSourceWordsAreRejected(@TempDir Path dir) {
    var c = catalog(dir);
    try (var store = new InMemoryDocumentStore()) {
      var session = session(store, c);
      var before = session.snapshot(OWNER);
      String text = "Bart Simpson was created by Matt Groening, not Ray Bradbury.";
      var a = claim(text, text, "Bart Simpson", "creator", "Matt Groening", "assert");
      var b = claim(text, text, "Bart Simpson", "creator", "Ray Bradbury", "replace");
      var rejected =
          new GroundedAdmission(c, (stage, r) -> Map.of("claims", List.of(a, b)))
              .ingest(session, OWNER, request("overlap", text, 1));
      assertThat(rejected.get("status")).isEqualTo("rejected");
      assertThat(rejected.get("diagnostics").toString()).contains("functional");
      String number = "Bart Simpson speaks Italianish";
      var clipped =
          claim(
              number, "Bart Simpson speaks Italian", "Bart Simpson", "languages", "Italian", "add");
      var invalid =
          new GroundedAdmission(c, (stage, r) -> Map.of("claims", List.of(clipped)))
              .ingest(session, OWNER, request("clipped", number, 1));
      assertThat(invalid.get("status")).isEqualTo("rejected");
      assertThat(invalid.get("diagnostics").toString()).contains("span_boundary");
      assertThat(session.snapshot(OWNER)).isEqualTo(before);
    }
  }

  @Test
  void nestedSameValueClaimCannotHideEarlierConflictingOverlap(@TempDir Path dir) {
    var c = catalog(dir);
    try (var store = new InMemoryDocumentStore()) {
      var s = session(store, c);
      var before = s.snapshot(OWNER);
      String first = "Bart Simpson was created by Matt Groening.";
      String last = "Bart Simpson was created by Ray Bradbury.";
      String text = "Notes: " + first + " " + last;
      var broad = claim(text, text, "Bart Simpson", "creator", "Matt Groening", "assert");
      var nested = claim(text, first, "Bart Simpson", "creator", "Matt Groening", "assert");
      var later = claim(text, last, "Bart Simpson", "creator", "Ray Bradbury", "replace");
      var result =
          new GroundedAdmission(c, (stage, r) -> Map.of("claims", List.of(later, nested, broad)))
              .ingest(s, OWNER, request("hidden-overlap", text, 1));
      assertThat(result.get("status")).isEqualTo("rejected");
      assertThat(result.get("diagnostics").toString())
          .contains("overlapping_functional_claim_order", "proposal_index=0");
      assertThat(result.get("receipts")).isEqualTo(List.of());
      assertThat(s.snapshot(OWNER)).isEqualTo(before);
    }
  }

  @Test
  void overlappingDeclaredManyClaimsStillRetainTheirDistinctValues(@TempDir Path dir) {
    var c = catalog(dir);
    try (var store = new InMemoryDocumentStore()) {
      var s = session(store, c);
      String first = "Bart Simpson speaks Italian.";
      String last = "Bart Simpson speaks Swedish.";
      String text = "Notes: " + first + " " + last;
      var broad = claim(text, text, "Bart Simpson", "languages", "Italian", "add");
      var nested = claim(text, first, "Bart Simpson", "languages", "Italian", "add");
      var later = claim(text, last, "Bart Simpson", "languages", "Swedish", "add");
      var result =
          new GroundedAdmission(c, (stage, r) -> Map.of("claims", List.of(later, nested, broad)))
              .ingest(s, OWNER, request("many-overlap", text, 1));
      assertThat(result.get("status")).isEqualTo("accepted");
      assertThat(query(s, LANGUAGES, 1, 1).toString()).contains("Italian", "Swedish");
    }
  }

  @Test
  void unnumberedClaimCannotHideDescendingSourceSerials(@TempDir Path dir) {
    var c = catalog(dir);
    try (var store = new InMemoryDocumentStore()) {
      var s = session(store, c);
      var before = s.snapshot(OWNER);
      String first = "20. Bart Simpson was created by Matt Groening.";
      String middle = "Bart Simpson speaks Italian.";
      String last = "10. Bart Simpson was created by Ray Bradbury.";
      String text = first + "\n" + middle + "\n" + last;
      var a = claim(text, first, "Bart Simpson", "creator", "Matt Groening", "assert");
      var b = claim(text, middle, "Bart Simpson", "languages", "Italian", "add");
      var d = claim(text, last, "Bart Simpson", "creator", "Ray Bradbury", "replace");
      var result =
          new GroundedAdmission(c, (stage, r) -> Map.of("claims", List.of(d, b, a)))
              .ingest(s, OWNER, request("hidden-serial", text, 1));
      assertThat(result.get("status")).isEqualTo("rejected");
      assertThat(result.get("diagnostics").toString())
          .contains("source_serial_order_conflicts_with_document_order", "proposal_index=0");
      assertThat(result.get("receipts")).isEqualTo(List.of());
      assertThat(s.snapshot(OWNER)).isEqualTo(before);
    }
  }

  @Test
  void increasingSourceSerialsAcrossUnnumberedClaimsPreserveDocumentOrder(@TempDir Path dir) {
    var c = catalog(dir);
    try (var store = new InMemoryDocumentStore()) {
      var s = session(store, c);
      String first = "10. Bart Simpson was created by Matt Groening.";
      String middle = "Bart Simpson speaks Italian.";
      String last = "20. Bart Simpson was created by Ray Bradbury.";
      String text = first + "\n" + middle + "\n" + last;
      var a = claim(text, first, "Bart Simpson", "creator", "Matt Groening", "assert");
      var b = claim(text, middle, "Bart Simpson", "languages", "Italian", "add");
      var d = claim(text, last, "Bart Simpson", "creator", "Ray Bradbury", "replace");
      var result =
          new GroundedAdmission(c, (stage, r) -> Map.of("claims", List.of(d, b, a)))
              .ingest(s, OWNER, request("increasing-serial", text, 1));
      assertThat(result.get("status")).isEqualTo("accepted");
      assertThat(query(s, CREATOR, 1, 1).toString())
          .contains("Ray Bradbury")
          .doesNotContain("Matt Groening");
      assertThat(query(s, LANGUAGES, 1, 1).toString()).contains("Italian");
      assertThat(s.snapshot(OWNER).toString())
          .contains("source_serial=10", "source_serial=null", "source_serial=20");
    }
  }

  @Test
  void invalidCallerDatesAndCrossTenantRequestsNeverInvokeModel(@TempDir Path dir) {
    var c = catalog(dir);
    var calls = new AtomicInteger();
    var bridge =
        new GroundedAdmission(
            c,
            (stage, r) -> {
              calls.incrementAndGet();
              return Map.of();
            });
    try (var store = new InMemoryDocumentStore()) {
      var s = session(store, c);
      var invalid = request("doc", "Bart Simpson speaks Italian.", 1);
      invalid.put("validFrom", "2026-01-01");
      assertThatThrownBy(() -> bridge.ingest(s, OWNER, invalid))
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(
              () ->
                  bridge.ingest(
                      s,
                      Principal.agent("owner", "other", "subject"),
                      request("doc", "Bart Simpson speaks Italian.", 1)))
          .isInstanceOf(SecurityException.class);
      assertThat(calls.get()).isZero();
      assertThat(s.snapshot(OWNER).get("operations")).isEqualTo(List.of());
    }
  }

  @Test
  void unrelatedCatalogSubjectCannotBorrowAnotherEntitysValue(@TempDir Path dir) {
    var c = catalog(dir);
    try (var store = new InMemoryDocumentStore()) {
      var s = session(store, c);
      var before = s.snapshot(OWNER);
      String text = "Lisa Simpson was created by Matt Groening.";
      var wrong = claim(text, text, "Bart Simpson", "creator", "Matt Groening", "assert");
      var result =
          new GroundedAdmission(c, (stage, r) -> Map.of("claims", List.of(wrong)))
              .ingest(s, OWNER, request("borrowed", text, 1));
      assertThat(result.get("status")).isEqualTo("rejected");
      assertThat(result.get("diagnostics").toString()).contains("subject_not_grounded");
      assertThat(s.snapshot(OWNER)).isEqualTo(before);
      String alias = "B. Simpson was created by Ray Bradbury.";
      var valid = claim(alias, alias, "bart", "creator", "Ray Bradbury", "assert");
      assertThat(
              new GroundedAdmission(c, (stage, r) -> Map.of("claims", List.of(valid)))
                  .ingest(s, OWNER, request("alias", alias, 1))
                  .get("status"))
          .isEqualTo("accepted");
    }
  }

  static Map<String, Object> admission(
      GuardedMemorySession s,
      CantorCatalog c,
      String id,
      String value,
      long recorded,
      long from,
      Long until,
      String operation) {
    String text = "Bart Simpson was created by " + value + ".";
    var input = request(id, text, recorded);
    input.put("validFrom", from);
    input.put("validTo", until);
    return new GroundedAdmission(
            c,
            (stage, r) ->
                Map.of(
                    "claims",
                    List.of(claim(text, text, "Bart Simpson", "creator", value, operation))))
        .ingest(s, OWNER, input);
  }

  @Test
  void predecessorSelectionMatchesExpiredReplacementAndKnownTimeProjection(@TempDir Path dir) {
    var c = catalog(dir);
    try (var store = new InMemoryDocumentStore()) {
      var s = session(store, c);
      admission(s, c, "original", "Matt Groening", 1, 1, null, "assert");
      admission(s, c, "temporary", "Ray Bradbury", 2, 2, 4L, "replace");
      assertThat(query(s, CREATOR, 3, 2).toString())
          .contains("Ray Bradbury")
          .doesNotContain("Matt Groening");
      assertThat(query(s, CREATOR, 5, 2).toString())
          .contains("Matt Groening")
          .doesNotContain("Ray Bradbury");
      admission(s, c, "permanent", "Scott Adams", 5, 5, null, "replace");
      assertThat(query(s, CREATOR, 6, 5).toString())
          .contains("Scott Adams")
          .doesNotContain("Matt Groening", "Ray Bradbury");
      admission(s, c, "future-observed", "Carol Author", 20, 1, null, "replace");
      admission(s, c, "earlier-observed", "Frank Author", 10, 6, null, "replace");
      assertThat(query(s, CREATOR, 6, 10).toString())
          .contains("Frank Author")
          .doesNotContain("Carol Author", "Scott Adams");
      assertThat(query(s, CREATOR, 6, 20).get("status")).isEqualTo("needs_review");
    }
  }
}
