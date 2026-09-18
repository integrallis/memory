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

import static com.integrallis.memory.server.cantor.GroundedAdmissionTest.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.server.guarded.GuardedSessions;
import com.integrallis.memory.store.embedded.FileDocumentStore;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

class GroundedSourceSerialTest {
  private static CantorCatalog benchmark(Path directory) {
    return new CantorCatalog(
        catalog(directory).settings(),
        Map.of("Bart Simpson", "bart", "B. Simpson", "bart"),
        Map.of("created-by", "creator", "speaks", "languages"),
        Map.of("created", "creator"),
        CantorCatalog.SourceUpdatePolicy.BENCHMARK_SOURCE_SERIAL);
  }

  @Test
  void defaultAssertionsStayConflictingWhileOptInSerialAssertionsReplace(@TempDir Path dir) {
    String first = "7. Bart Simpson was created by Matt Groening.";
    String last = "8. Bart Simpson was created by Ray Bradbury.";
    String text = first + "\n" + last;
    var proposals =
        List.of(
            claim(text, last, "Bart Simpson", "creator", "Ray Bradbury", "assert"),
            claim(text, first, "Bart Simpson", "creator", "Matt Groening", "assert"));
    for (var c : List.of(catalog(dir), benchmark(dir))) {
      try (var store = new InMemoryDocumentStore()) {
        var s = session(store, c);
        assertThat(
                new GroundedAdmission(c, (stage, r) -> Map.of("claims", proposals))
                    .ingest(s, OWNER, request("ordered", text, 3))
                    .get("status"))
            .isEqualTo("accepted");
        var packet = query(s, CREATOR, 3, 3);
        if (c.sourceUpdatePolicy() == CantorCatalog.SourceUpdatePolicy.PRODUCT_EXPLICIT) {
          assertThat(packet.get("status")).isEqualTo("needs_review");
        } else {
          assertThat(packet.toString()).contains("Ray Bradbury").doesNotContain("Matt Groening");
          assertThat(s.snapshot(OWNER).toString())
              .contains("recorded_at=3", "valid_from=3", "source_serial=7", "source_serial=8");
        }
      }
    }
  }

  @Test
  void numberedDocumentsReopenReplayAndRejectDuplicateSerialBeforeModel(@TempDir Path dir) {
    var c = benchmark(dir);
    var file = dir.resolve("journal.log");
    var calls = new AtomicInteger();
    String first = "10. Bart Simpson was created by Matt Groening.";
    String last = "11. Bart Simpson was created by Ray Bradbury.";
    var bridge =
        new GroundedAdmission(
            c,
            (stage, r) -> {
              calls.incrementAndGet();
              var source = (Map<?, ?>) r.get("source");
              String text = (String) source.get("text");
              String value = text.contains("Ray Bradbury") ? "Ray Bradbury" : "Matt Groening";
              return Map.of(
                  "claims", List.of(claim(text, text, "Bart Simpson", "creator", value, "assert")));
            });
    try (var store = FileDocumentStore.strict(file)) {
      store.syncEveryWrite(true);
      var s = session(store, c);
      bridge.ingest(s, OWNER, request("first", first, 1));
      bridge.ingest(s, OWNER, request("last", last, 1));
    }
    try (var store = FileDocumentStore.strict(file)) {
      var s = session(store, c);
      var before = s.snapshot(OWNER);
      assertThat(bridge.ingest(s, OWNER, request("first", first, 1)).get("replayed"))
          .isEqualTo(true);
      assertThat(bridge.ingest(s, OWNER, request("duplicate", last, 1)).get("status"))
          .isEqualTo("rejected");
      assertThat(bridge.ingest(s, OWNER, request("descending", first, 1)).get("status"))
          .isEqualTo("rejected");
      assertThat(calls.get()).isEqualTo(2);
      assertThat(s.snapshot(OWNER)).isEqualTo(before);
      assertThat(query(s, CREATOR, 1, 1).toString())
          .contains("Ray Bradbury")
          .doesNotContain("Matt Groening");
      assertThat(before.toString()).contains("source_text=" + first, "source_text=" + last);
    }
  }

  @Test
  void malformedSourceSerialsRejectBeforeModelAndNeverAppend(@TempDir Path dir) {
    var c = benchmark(dir);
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
      var before = s.snapshot(OWNER);
      for (String text :
          List.of(
              "Bart Simpson speaks Italian.",
              "2. Bart Simpson speaks Italian.\n1. Bart Simpson speaks Swedish.",
              "2. Bart Simpson speaks Italian.\n2. Bart Simpson speaks Swedish.",
              "2. Bart Simpson speaks Italian.\nBart Simpson speaks Swedish.",
              "Here is a list of facts:",
              "9999999999999999999999999999. Bart Simpson speaks Italian.")) {
        var result = bridge.ingest(s, OWNER, request("invalid", text, 1));
        assertThat(result.get("status")).isEqualTo("rejected");
        assertThat(result.get("diagnostics").toString()).contains("source_serial");
        assertThat(s.snapshot(OWNER)).isEqualTo(before);
      }
      assertThat(calls.get()).isZero();
    }
  }

  @Test
  void exactUnicodeLineSegmentsAreSuppliedAndRequiredWithoutOmissions(@TempDir Path dir) {
    var c = benchmark(dir);
    String first = "0. Bart Simpson speaks Italian. 😀";
    String last = "1) Bart Simpson speaks Swedish.";
    String text = "Here is a list of facts:\r\n" + first + "\r\n" + last;
    var a = claim(text, first, "Bart Simpson", "languages", "Italian", "add");
    var b = claim(text, last, "Bart Simpson", "languages", "Swedish", "add");
    try (var store = new InMemoryDocumentStore()) {
      var s = session(store, c);
      var before = s.snapshot(OWNER);
      var bridge =
          new GroundedAdmission(
              c,
              (stage, r) -> {
                var source = (Map<?, ?>) r.get("source");
                assertThat(source.get("segments"))
                    .isEqualTo(
                        List.of(
                            Map.of(
                                "start",
                                ((Number) a.get("start")).longValue(),
                                "end",
                                ((Number) a.get("end")).longValue(),
                                "text",
                                first,
                                "serial",
                                0L),
                            Map.of(
                                "start",
                                ((Number) b.get("start")).longValue(),
                                "end",
                                ((Number) b.get("end")).longValue(),
                                "text",
                                last,
                                "serial",
                                1L)));
                return Map.of("claims", List.of(a));
              });
      var result = bridge.ingest(s, OWNER, request("omitted", text, 1));
      assertThat(result.get("status")).isEqualTo("rejected");
      assertThat(result.get("diagnostics").toString()).contains("unrepresented_source_serial");
      assertThat(s.snapshot(OWNER)).isEqualTo(before);
      var broad = claim(text, first + "\r\n" + last, "Bart Simpson", "languages", "Italian", "add");
      assertThat(
              new GroundedAdmission(c, (stage, r) -> Map.of("claims", List.of(broad, b)))
                  .ingest(s, OWNER, request("broad", text, 1))
                  .get("status"))
          .isEqualTo("rejected");
      assertThat(s.snapshot(OWNER)).isEqualTo(before);
      assertThat(
              new GroundedAdmission(c, (stage, r) -> Map.of("claims", List.of(b, a)))
                  .ingest(s, OWNER, request("complete", text, 1))
                  .get("status"))
          .isEqualTo("accepted");
      assertThat(query(s, LANGUAGES, 1, 1).toString()).contains("Italian", "Swedish");
    }
  }

  @Test
  void pendingUnauthorizedSerialCannotAdvanceAcceptedHistory(@TempDir Path dir) {
    var c = benchmark(dir);
    try (var store = new InMemoryDocumentStore()) {
      var s = session(store, c);
      String first = "1. Bart Simpson was created by Matt Groening.";
      String attack = "999. Bart Simpson was created by Ray Bradbury.";
      String legitimate = "2. Bart Simpson was created by Scott Adams.";
      new GroundedAdmission(
              c,
              (stage, r) ->
                  Map.of(
                      "claims",
                      List.of(
                          claim(
                              first, first, "Bart Simpson", "creator", "Matt Groening", "assert"))))
          .ingest(s, OWNER, request("first", first, 1));
      assertThat(
              new GroundedAdmission(
                      c,
                      (stage, r) ->
                          Map.of(
                              "claims",
                              List.of(
                                  claim(
                                      attack,
                                      attack,
                                      "Bart Simpson",
                                      "creator",
                                      "Ray Bradbury",
                                      "assert"))))
                  .ingest(s, STRANGER, request("pending", attack, 1))
                  .get("status"))
          .isEqualTo("needs_review");
      assertThat(
              new GroundedAdmission(
                      c,
                      (stage, r) ->
                          Map.of(
                              "claims",
                              List.of(
                                  claim(
                                      legitimate,
                                      legitimate,
                                      "Bart Simpson",
                                      "creator",
                                      "Scott Adams",
                                      "assert"))))
                  .ingest(s, OWNER, request("legitimate", legitimate, 1))
                  .get("status"))
          .isEqualTo("accepted");
      var operations = (List<?>) s.snapshot(OWNER).get("operations");
      var event = (Map<?, ?>) ((Map<?, ?>) operations.getLast()).get("event");
      assertThat(event.get("value")).isEqualTo("Scott Adams");
      assertThat((List<?>) event.get("supersedes")).hasSize(1);
    }
  }

  @Test
  void multipleClaimsOnOneNumberedLineAreNotDuplicateSourceLines(@TempDir Path dir) {
    var c = benchmark(dir);
    String text = "5. Bart Simpson speaks Italian and Swedish.";
    var a = claim(text, text, "Bart Simpson", "languages", "Italian", "add");
    var b = claim(text, text, "Bart Simpson", "languages", "Swedish", "add");
    try (var store = new InMemoryDocumentStore()) {
      var s = session(store, c);
      assertThat(
              new GroundedAdmission(c, (stage, r) -> Map.of("claims", List.of(a, b)))
                  .ingest(s, OWNER, request("two-values", text, 1))
                  .get("status"))
          .isEqualTo("accepted");
      assertThat(query(s, LANGUAGES, 1, 1).toString()).contains("Italian", "Swedish");
    }
  }

  @Test
  void changingSourceUpdatePolicyCannotReopenSameCatalogBinding(@TempDir Path dir)
      throws Exception {
    var product = catalog(dir);
    assertThat(product.sourceUpdatePolicy())
        .isEqualTo(CantorCatalog.SourceUpdatePolicy.PRODUCT_EXPLICIT);
    assertThat(product.schema().get("sourceUpdatePolicy")).isEqualTo("product_explicit");
    CatalogBinding.bind(dir, product);
    byte[] original = Files.readAllBytes(dir.resolve("cantor-catalog.json"));
    assertThat(benchmark(dir).schema().get("sourceUpdatePolicy"))
        .isEqualTo("benchmark_source_serial");
    assertThatThrownBy(() -> CatalogBinding.bind(dir, benchmark(dir)))
        .isInstanceOf(IllegalStateException.class);
    assertThat(Files.readAllBytes(dir.resolve("cantor-catalog.json"))).isEqualTo(original);
    assertThatThrownBy(() -> CantorCatalog.SourceUpdatePolicy.parse("latest"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void configuredBenchmarkPolicyBindsBeforeAnyModelAndRejectsProductRestart(@TempDir Path dir)
      throws Exception {
    var settings = catalog(dir).settings();
    var configuration = new CantorConfiguration();
    try (var sessions = new GuardedSessions(settings, text -> new float[] {1, 0})) {
      var c =
          configuration.cantorCatalog(
              settings, sessions, new ObjectMapper(), "", "", "benchmark_source_serial");
      assertThat(c.sourceUpdatePolicy())
          .isEqualTo(CantorCatalog.SourceUpdatePolicy.BENCHMARK_SOURCE_SERIAL);
      assertThat(Files.exists(dir.resolve("cantor-catalog.json"))).isTrue();
    }
    try (var sessions = new GuardedSessions(settings, text -> new float[] {1, 0})) {
      assertThatThrownBy(
              () ->
                  configuration.cantorCatalog(
                      settings, sessions, new ObjectMapper(), "", "", "product_explicit"))
          .isInstanceOf(IllegalStateException.class);
    }
  }
}
