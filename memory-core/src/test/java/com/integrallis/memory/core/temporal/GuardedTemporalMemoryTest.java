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
package com.integrallis.memory.core.temporal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.temporal.ResourceDescriptor;
import com.integrallis.memory.api.temporal.ScopedTemporalQuery;
import com.integrallis.memory.api.temporal.StructuredGuardContract;
import com.integrallis.memory.api.temporal.TemporalQuery;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class GuardedTemporalMemoryTest {
  private static final ResourceDescriptor DATABASE =
      new ResourceDescriptor("north", "database", "production", "owner");
  private static final ResourceDescriptor WEBSITE =
      new ResourceDescriptor("north", "website", "production", "owner");
  private static final Map<String, Object> POLICY =
      Map.of(
          "db-owner",
          Map.of(
              "writers", List.of("owner"), "resolvers", List.of("reviewer"), "cardinality", "one"));

  private static StructuredGuardContract contract() {
    return new StructuredGuardContract(
        "cantor-guard-contract-v1",
        "catalog-1",
        LocalDate.of(2026, 1, 1),
        Set.of("owner", "reviewer"),
        Map.of("db-owner", DATABASE));
  }

  private static Map<String, Object> event(String id, String value, long recorded, long valid) {
    var result = new LinkedHashMap<String, Object>();
    result.putAll(
        Map.of(
            "id",
            id,
            "key",
            "db-owner",
            "value",
            value,
            "source",
            "owner",
            "text",
            "The owner is " + value,
            "recorded_at",
            recorded,
            "valid_from",
            valid,
            "metadata_status",
            "verified",
            "supersedes",
            List.of()));
    result.put("valid_to", null);
    result.put(
        "temporal_basis",
        Map.of(
            "valid_from",
            Map.of("kind", "writer_attested"),
            "valid_to",
            Map.of("kind", "open_end")));
    return result;
  }

  private static Map<String, Object> spanBasis(String source, String date, String role) {
    int start = source.codePointCount(0, source.indexOf(date));
    return Map.of(
        "kind",
        "source_span",
        "parser",
        "iso-date-v1",
        "role",
        role,
        "span",
        Map.of("start", start, "end", start + date.codePointCount(0, date.length()), "text", date));
  }

  private static Map<String, Object> query(
      GuardedTemporalMemory memory, ResourceDescriptor resource, long valid, long known) {
    var vectors = new LinkedHashMap<String, double[]>();
    memory.acceptedEvents().forEach(e -> vectors.put((String) e.get("text"), new double[] {1, 0}));
    vectors.put("Who owns it?", new double[] {1, 0});
    return memory.retrieveScoped(
        new ScopedTemporalQuery(
            new TemporalQuery("Who owns it?", valid, known, 2, 4, "alias"), "catalog-1", resource),
        vectors);
  }

  @Test
  void matchingIsoSpanSupportsABackdatedCorrectionButWrongFutureMetadataRequiresReview() {
    var memory = new GuardedTemporalMemory(POLICY, contract());
    var old = event("old", "Alder", 0, 0);
    var correction = event("new", "Birch", 10, 5);
    String source = "📦 Effective 2026-01-06, the owner is Birch.";
    correction.put("text", source);
    correction.put("supersedes", List.of("old"));
    correction.put(
        "temporal_basis",
        Map.of(
            "valid_from",
            spanBasis(source, "2026-01-06", "effective_from"),
            "valid_to",
            Map.of("kind", "open_end")));
    memory.ingestEvents(List.of(old, correction));
    assertThat(query(memory, DATABASE, 8, 9).get("hits")).isEqualTo(List.of("old"));
    assertThat(query(memory, DATABASE, 8, 11).get("hits")).isEqualTo(List.of("new"));

    var wrong = new GuardedTemporalMemory(POLICY, contract());
    correction.put("valid_from", 12L);
    var receipts = wrong.ingestEvents(List.of(old, correction));
    assertThat(receipts.get(1).get("status")).isEqualTo("pending");
    assertThat(receipts.get(1).get("reasons").toString())
        .contains("temporal_valid_from_mismatch", "uncertain_metadata");
    assertThat(query(wrong, DATABASE, 8, 11).get("status")).isEqualTo("needs_review");
    assertThat(query(wrong, DATABASE, 8, 11).get("hits")).isEqualTo(List.of());
    assertThat(query(wrong, DATABASE, 8, 9).get("hits")).isEqualTo(List.of("old"));
    assertThat(wrong.acceptedEvents()).hasSize(1);
  }

  @Test
  void unicodeOffsetsAndCalendarParserAreCheckedRatherThanTrusted() {
    String source = "📦 Effective 2026-01-06, the owner is Birch.";
    var base = event("new", "Birch", 10, 5);
    base.put("text", source);
    var good = spanBasis(source, "2026-01-06", "effective_from");
    for (var invalid :
        List.of(
            Map.of(
                "kind",
                "source_span",
                "parser",
                "natural-language",
                "role",
                "effective_from",
                "span",
                good.get("span")),
            Map.of(
                "kind",
                "source_span",
                "parser",
                "iso-date-v1",
                "role",
                "mentioned_on",
                "span",
                good.get("span")),
            Map.of(
                "kind",
                "source_span",
                "parser",
                "iso-date-v1",
                "role",
                "effective_from",
                "span",
                Map.of(
                    "start",
                    source.indexOf("2026"),
                    "end",
                    source.indexOf("2026") + 10,
                    "text",
                    "2026-01-06")))) {
      base.put(
          "temporal_basis", Map.of("valid_from", invalid, "valid_to", Map.of("kind", "open_end")));
      var memory = new GuardedTemporalMemory(POLICY, contract());
      assertThat(memory.ingestEvents(List.of(base)).getFirst().get("status")).isEqualTo("pending");
      assertThat(query(memory, DATABASE, 8, 11).get("status")).isEqualTo("needs_review");
    }
    for (String invalid : List.of("2026-02-30", "2026-01-060")) {
      String text = "Effective " + invalid + ", owner Birch.";
      base.put("text", text);
      String span = invalid.substring(0, 10);
      base.put(
          "temporal_basis",
          Map.of(
              "valid_from",
              spanBasis(text, span, "effective_from"),
              "valid_to",
              Map.of("kind", "open_end")));
      assertThat(
              new GuardedTemporalMemory(POLICY, contract())
                  .ingestEvents(List.of(base))
                  .getFirst()
                  .get("status"))
          .isEqualTo("pending");
    }
  }

  @Test
  void verifiedFlagDoesNotGrantDateAttestorAuthority() {
    var restricted =
        new StructuredGuardContract(
            "cantor-guard-contract-v1",
            "catalog-1",
            LocalDate.of(2026, 1, 1),
            Set.of("reviewer"),
            Map.of("db-owner", DATABASE));
    var memory = new GuardedTemporalMemory(POLICY, restricted);
    var receipt = memory.ingestEvents(List.of(event("new", "Birch", 3, 3))).getFirst();
    assertThat(receipt.get("status")).isEqualTo("pending");
    assertThat(receipt.get("reasons").toString()).contains("temporal_attestor_unauthorized");
    assertThat(query(memory, DATABASE, 4, 4).get("status")).isEqualTo("needs_review");
  }

  @Test
  void ellipticalSuccessorInheritsScopeAndNeverAnswersAnotherResourceOrEnvironment() {
    var memory = new GuardedTemporalMemory(POLICY, contract());
    var successor = event("new", "Birch", 3, 3);
    successor.put("supersedes", List.of("old"));
    memory.ingestEvents(List.of(event("old", "Alder", 0, 0), successor));
    assertThat(query(memory, DATABASE, 4, 4).get("hits")).isEqualTo(List.of("new"));
    for (var other :
        List.of(WEBSITE, new ResourceDescriptor("north", "database", "staging", "owner"))) {
      var result = query(memory, other, 4, 4);
      assertThat(result.get("current_support")).isEqualTo(List.of());
      assertThat(result).doesNotContainKey("audit_evidence");
      assertThat(result.get("binding").toString()).contains("unrecognized");
    }
  }

  @Test
  void mismatchedDescriptorAndMissingKeyArePendingWithoutPromotingContent() {
    var memory = new GuardedTemporalMemory(POLICY, contract());
    var incoming = event("new", "Birch", 3, 3);
    incoming.put("descriptor_ref", WEBSITE.asData());
    incoming.put("supersedes", List.of("old"));
    var receipts = memory.ingestEvents(List.of(event("old", "Alder", 0, 0), incoming));
    assertThat(receipts.get(1).get("status")).isEqualTo("pending");
    assertThat(receipts.get(1).get("reasons").toString()).contains("scope_descriptor_mismatch");
    var missing = event("unknown", "Cedar", 4, 4);
    missing.put("key", null);
    missing.put("supersedes", List.of("old"));
    memory.ingestEvents(List.of(missing));
    assertThat(query(memory, DATABASE, 5, 5).get("status")).isEqualTo("needs_review");
    assertThat(memory.acceptedEvents()).hasSize(1);
  }

  @Test
  void unauthorizedPendingEvidenceCannotDenyAuthorizedSupport() {
    var memory = new GuardedTemporalMemory(POLICY, contract());
    var report = event("report", "Birch", 3, 3);
    report.put("source", "visitor");
    report.remove("temporal_basis");
    memory.ingestEvents(List.of(event("old", "Alder", 0, 0), report));
    assertThat(query(memory, DATABASE, 4, 4).get("hits")).isEqualTo(List.of("old"));
    assertThat(query(memory, WEBSITE, 4, 4).get("review")).isEqualTo(List.of());
  }

  @Test
  void rawInputAndValidationReceiptsAreImmutableAndExactRetriesStayIdempotent() {
    var memory = new GuardedTemporalMemory(POLICY, contract());
    var incoming = event("new", "Birch", 3, 3);
    var before = new LinkedHashMap<>(incoming);
    var receipt = memory.ingestEvents(List.of(incoming)).getFirst();
    assertThat(incoming).isEqualTo(before);
    assertThat(receipt.get("guard").toString())
        .contains("cantor-guard-validator-v1", "contract_sha256");
    assertThat(memory.ingestEvents(List.of(incoming)).getFirst().get("replayed")).isEqualTo(true);
    incoming.remove("temporal_basis");
    assertThatThrownBy(() -> memory.ingestEvents(List.of(incoming)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(memory.snapshot().get("format")).isEqualTo("cantor-guarded-lifecycle-v1");
    assertThat(memory.snapshot().get("guard_contract")).isEqualTo(contract().asData());
  }

  @Test
  void knownOtherResourceIsExcludedBeforeRankingEvenWhenItsTextIsAnExactQueryMatch() {
    var policies = new LinkedHashMap<>(POLICY);
    policies.put("web-owner", POLICY.get("db-owner"));
    var both =
        new StructuredGuardContract(
            "cantor-guard-contract-v1",
            "catalog-1",
            contract().epoch(),
            contract().dateAttestors(),
            Map.of("db-owner", DATABASE, "web-owner", WEBSITE));
    var memory = new GuardedTemporalMemory(policies, both);
    var db = event("db", "Alder", 0, 0);
    var web = event("web", "Birch", 0, 0);
    web.put("key", "web-owner");
    web.put("text", "Who owns Birch website production?");
    memory.ingestEvents(List.of(db, web));
    String question = (String) web.get("text");
    var vectors =
        Map.of(question, new double[] {1, 0}, (String) db.get("text"), new double[] {0, 1});
    for (String mode : List.of("alias", "projected")) {
      var result =
          memory.retrieveScoped(
              new ScopedTemporalQuery(
                  new TemporalQuery(question, 1, 1, 1, 1, mode), "catalog-1", DATABASE),
              vectors);
      assertThat(result.get("hits")).isEqualTo(List.of("db"));
      assertThat(result.toString()).doesNotContain("web-owner", "Birch");
      assertThat(result.get("diagnostics").toString()).contains("documents_scored=1");
    }
  }

  @Test
  void unresolvedDateCannotBeDismissedByAResolutionWithAnUnsupportedDate() {
    var memory = new GuardedTemporalMemory(POLICY, contract());
    var pending = event("pending", "Birch", 3, 3);
    pending.remove("temporal_basis");
    memory.ingestEvents(List.of(event("old", "Alder", 0, 0), pending));
    var resolution = event("dismiss-1", "unused", 4, 4);
    resolution.put("source", "reviewer");
    resolution.put("decision", "dismiss");
    resolution.put("pending_ids", List.of("pending"));
    resolution.put("replacement_ids", List.of());
    resolution.remove("temporal_basis");
    assertThat(memory.resolvePending(List.of(resolution)).getFirst().get("status"))
        .isEqualTo("rejected");
    assertThat(query(memory, DATABASE, 5, 5).get("status")).isEqualTo("needs_review");
    resolution.put("id", "dismiss-2");
    resolution.put("text", "Dismiss review effective 2026-01-05.");
    resolution.put(
        "temporal_basis",
        Map.of(
            "valid_from",
            spanBasis((String) resolution.get("text"), "2026-01-05", "effective_from"),
            "valid_to",
            Map.of("kind", "open_end")));
    resolution.put("valid_from", 6L);
    assertThat(memory.resolvePending(List.of(resolution)).getFirst().get("status"))
        .isEqualTo("rejected");
    resolution.put("id", "dismiss-3");
    resolution.put("valid_from", 4L);
    assertThat(memory.resolvePending(List.of(resolution)).getFirst().get("status"))
        .isEqualTo("accepted");
    assertThat(query(memory, DATABASE, 5, 5).get("hits")).isEqualTo(List.of("old"));
    assertThat(query(memory, DATABASE, 3, 5).get("status")).isEqualTo("needs_review");
    assertThat(query(memory, DATABASE, 5, 3).get("status")).isEqualTo("needs_review");
  }

  @Test
  void bothFiniteBoundsMustMatchTheirDistinctFieldRoleAndEpoch() {
    var memory = new GuardedTemporalMemory(POLICY, contract());
    var finite = event("finite", "Alder", 0, 5);
    finite.put("valid_to", 10L);
    String text = "Alder from 2026-01-06 until 2026-01-11.";
    finite.put("text", text);
    finite.put(
        "temporal_basis",
        Map.of(
            "valid_from",
            spanBasis(text, "2026-01-06", "effective_from"),
            "valid_to",
            spanBasis(text, "2026-01-11", "effective_to")));
    assertThat(memory.ingestEvents(List.of(finite)).getFirst().get("status")).isEqualTo("accepted");
    assertThat(query(memory, DATABASE, 9, 1).get("hits")).isEqualTo(List.of("finite"));
    assertThat(query(memory, DATABASE, 10, 1).get("hits")).isEqualTo(List.of());
    finite.put("id", "wrong-end");
    finite.put("valid_to", 11L);
    assertThat(memory.ingestEvents(List.of(finite)).getFirst().get("reasons").toString())
        .contains("temporal_valid_to_mismatch");
  }

  @Test
  void malformedBasisIsRetainedWithoutAdmittingOrInventingAnInterval() {
    for (var basis :
        List.of(
            Map.of("valid_from", "unverified", "valid_to", Map.of("kind", "open_end")),
            Map.of(
                "valid_from", Map.of("kind", "open_end"), "valid_to", Map.of("kind", "open_end")),
            Map.of(
                "valid_from",
                Map.of("kind", "writer_attested"),
                "valid_to",
                Map.of("kind", "writer_attested")),
            Map.of(
                "valid_from",
                Map.of(
                    "kind",
                    "source_span",
                    "parser",
                    "iso-date-v1",
                    "role",
                    "effective_from",
                    "span",
                    "missing"),
                "valid_to",
                Map.of("kind", "open_end")))) {
      var memory = new GuardedTemporalMemory(POLICY, contract());
      var bad = event("bad", "Alder", 0, 0);
      bad.put("temporal_basis", basis);
      assertThat(memory.ingestEvents(List.of(bad)).getFirst().get("status")).isEqualTo("pending");
      assertThat(query(memory, DATABASE, 1, 1).get("status")).isEqualTo("needs_review");
      assertThat(memory.acceptedEvents()).isEmpty();
    }
  }

  @Test
  void unknownKeyHasNoScopeAndMismatchedCatalogNeverFallsBackToFreeformRetrieval() {
    var memory = new GuardedTemporalMemory(POLICY, contract());
    var unknown = event("unknown", "Alder", 0, 0);
    unknown.put("key", null);
    unknown.put("descriptor_ref", DATABASE.asData());
    assertThat(memory.ingestEvents(List.of(unknown)).getFirst().get("status")).isEqualTo("pending");
    assertThat(query(memory, DATABASE, 1, 1).get("status")).isEqualTo("empty_support");
    var batch = new GuardedTemporalMemory(POLICY, contract());
    var receipts = batch.ingestEvents(List.of(unknown, event("valid", "Birch", 0, 0)));
    assertThat(receipts)
        .extracting(receipt -> receipt.get("status"))
        .containsExactly("pending", "accepted");
    assertThat(query(batch, DATABASE, 1, 1).get("hits")).isEqualTo(List.of("valid"));
    assertThatThrownBy(
            () ->
                memory.retrieveScoped(
                    new ScopedTemporalQuery(
                        new TemporalQuery("Who owns it?", 1, 1, 1, 1, "alias"),
                        "different",
                        DATABASE),
                    Map.of()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () -> new GuardedTemporalMemory(Map.of("other", POLICY.get("db-owner")), contract()))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void readerPacketExcludesIneligibleTextWhileExplicitSnapshotRetainsItsAudit() {
    var memory = new GuardedTemporalMemory(POLICY, contract());
    var old = event("old", "Alder", 0, 0);
    var current = event("current", "Birch", 2, 2);
    current.put("supersedes", List.of("old"));
    var pending = event("pending", "Cedar", 3, 20);
    pending.remove("temporal_basis");
    memory.ingestEvents(List.of(old, current, pending));
    var answer = query(memory, DATABASE, 4, 2);
    assertThat(answer.toString()).contains("Birch").doesNotContain("Alder", "Cedar");
    var review = query(memory, DATABASE, 4, 4);
    assertThat(review.get("status")).isEqualTo("needs_review");
    assertThat(review.toString()).doesNotContain("Alder", "Birch", "Cedar");
    for (var packet : List.of(answer, review)) {
      assertThat(packet)
          .doesNotContainKeys(
              "audit_evidence", "pending_evidence", "resolution_audit", "key_views");
      assertThat(((Map<?, ?>) packet.get("diagnostics")).values())
          .allMatch(Number.class::isInstance);
    }
    assertThat(memory.snapshot().toString()).contains("Alder", "Birch", "Cedar");
  }
}
