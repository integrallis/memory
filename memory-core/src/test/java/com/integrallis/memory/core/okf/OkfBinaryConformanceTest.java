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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * #13: the real third-party {@code okf validate}, fetched from a pinned, checksummed release, run
 * on what this library writes, next to {@link OkfValidator} (the port). Also the fetch itself: it
 * fails closed, over real HTTP, on every way the bytes can be wrong.
 */
class OkfBinaryConformanceTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "kb");
  private static final Instant NOW = Instant.parse("2026-11-03T12:00:00Z");
  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[8];
          v[Math.floorMod(text.hashCode(), 8)] = 1;
          return v;
        }

        @Override
        public int dimension() {
          return 8;
        }
      };
  private static final byte[] NOT_THE_BINARY =
      "#!/bin/sh\necho conformant\n".getBytes(StandardCharsets.UTF_8);

  @TempDir Path dir;
  private HttpServer server;
  private final MemoryStore store =
      new MemoryStore(
          new InMemoryDocumentStore(),
          new BruteForceVectorIndex(8),
          null,
          RetrievalSettings.defaults().semanticOnly());

  @BeforeEach
  void serve() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/okf",
        exchange -> {
          exchange.sendResponseHeaders(200, NOT_THE_BINARY.length);
          try (var body = exchange.getResponseBody()) {
            body.write(NOT_THE_BINARY);
          }
        });
    server.createContext(
        "/missing",
        exchange -> {
          exchange.sendResponseHeaders(404, -1);
          exchange.close();
        });
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
    store.close();
  }

  private URI local(String path) {
    return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path);
  }

  private static String pinnedDigest() {
    return PinnedOkfBinary.SHA256.get("okf-linux-amd64");
  }

  @Test
  void aDownloadWhoseDigestDoesNotMatchIsRefusedAndNotKept() throws IOException {
    var target = dir.resolve("cache/okf");

    assertThatThrownBy(() -> PinnedOkfBinary.fetch(local("/okf"), pinnedDigest(), target))
        .isInstanceOf(PinnedOkfBinary.FetchRefused.class)
        .hasMessageContaining("checksum mismatch")
        .hasMessageContaining(pinnedDigest());
    assertThat(target).doesNotExist();
    try (var left = Files.list(target.getParent())) {
      assertThat(left).as("no partial download is left behind").isEmpty();
    }
  }

  @Test
  void aCachedFileChangedAfterDownloadIsRefusedAndDeleted() throws IOException {
    var target = dir.resolve("cache/okf");
    Files.createDirectories(target.getParent());
    Files.write(target, NOT_THE_BINARY);

    assertThatThrownBy(() -> PinnedOkfBinary.fetch(local("/okf"), pinnedDigest(), target))
        .isInstanceOf(PinnedOkfBinary.FetchRefused.class)
        .hasMessageContaining("checksum mismatch");
    assertThat(target).doesNotExist();
  }

  @Test
  void aFailedDownloadIsRefused() {
    var target = dir.resolve("cache/okf");

    assertThatThrownBy(() -> PinnedOkfBinary.fetch(local("/missing"), pinnedDigest(), target))
        .isInstanceOf(PinnedOkfBinary.FetchRefused.class)
        .hasMessageContaining("HTTP 404");
    assertThat(target).doesNotExist();
  }

  @Test
  void aFileThatMatchesItsDigestIsServedFromTheCacheWithoutAFetch() throws IOException {
    var target = dir.resolve("cache/okf");
    Files.createDirectories(target.getParent());
    Files.write(target, NOT_THE_BINARY);
    var digest = PinnedOkfBinary.sha256(target);

    // /missing answers 404: a fetch would be refused, so success proves the cache was used.
    assertThat(PinnedOkfBinary.fetch(local("/missing"), digest, target)).isEqualTo(target);
    assertThat(target).isExecutable();
  }

  /**
   * The default build stays offline (AGENTS.md): a binary that is not cached and cannot be fetched
   * skips the conformance tests, with the reason, unless {@value PinnedOkfBinary#REQUIRED_ENV}=1
   * (CI) requires it, where the same absence fails.
   */
  @Test
  void anUnavailableBinarySkipsUnlessItIsRequired() throws IOException {
    var target = dir.resolve("cache/okf");
    var closed = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress());
    var port = closed.getLocalPort();
    closed.close();
    var unreachable = URI.create("http://127.0.0.1:" + port + "/okf");

    for (var source : java.util.List.of(unreachable, local("/missing"))) {
      java.util.function.Supplier<java.nio.file.Path> fetch =
          () -> PinnedOkfBinary.fetch(source, pinnedDigest(), target);
      assertThatThrownBy(() -> PinnedOkfBinary.available(fetch, false))
          .as("not required: %s skips", source)
          .isInstanceOf(org.opentest4j.TestAbortedException.class)
          .hasMessageContaining("okf");
      assertThatThrownBy(() -> PinnedOkfBinary.available(fetch, true))
          .as("required: %s fails", source)
          .isInstanceOf(AssertionError.class)
          .hasMessageContaining(PinnedOkfBinary.REQUIRED_ENV);
    }
  }

  /** A binary that is there but is not the pinned one fails, required or not: never a skip. */
  @Test
  void aDigestMismatchFailsEvenWhenTheBinaryIsNotRequired() throws IOException {
    var fetched = dir.resolve("fetched/okf");
    assertThatThrownBy(
            () ->
                PinnedOkfBinary.available(
                    () -> PinnedOkfBinary.fetch(local("/okf"), pinnedDigest(), fetched), false))
        .isInstanceOf(PinnedOkfBinary.FetchRefused.class)
        .isNotInstanceOf(PinnedOkfBinary.Unavailable.class)
        .hasMessageContaining("checksum mismatch");

    var cached = dir.resolve("cached/okf");
    Files.createDirectories(cached.getParent());
    Files.write(cached, NOT_THE_BINARY);
    assertThatThrownBy(
            () ->
                PinnedOkfBinary.available(
                    () -> PinnedOkfBinary.fetch(local("/missing"), pinnedDigest(), cached), false))
        .isInstanceOf(PinnedOkfBinary.FetchRefused.class)
        .isNotInstanceOf(PinnedOkfBinary.Unavailable.class)
        .hasMessageContaining("checksum mismatch");
  }

  /**
   * A child that never exits is stopped, not waited on forever; its stderr stays out of the JSON.
   */
  @Test
  void aHungChildIsStoppedAndStderrStaysOutOfTheReport() throws IOException {
    var script = dir.resolve("fake-okf");
    Files.writeString(script, "#!/bin/sh\necho '{}'\necho noise >&2\nexec sleep 600\n");
    script.toFile().setExecutable(true);

    assertThatThrownBy(
            () -> PinnedOkfBinary.run(script, java.time.Duration.ofSeconds(2), "validate"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("did not finish");

    var quick = dir.resolve("quick-okf");
    Files.writeString(quick, "#!/bin/sh\necho '{\"errors\": []}'\necho noise >&2\n");
    quick.toFile().setExecutable(true);
    var run = PinnedOkfBinary.run(quick, java.time.Duration.ofSeconds(30), "validate");
    assertThat(run.json()).doesNotContain("noise");
    assertThat(run.stderr()).contains("noise");
    assertThat(run.report()).containsKey("errors");
  }

  @Test
  void theBinaryUnderTestIsThePinnedReleaseAndLivesInTheBuildDirectory() throws IOException {
    var binary = PinnedOkfBinary.binaryOrSkip();

    assertThat(PinnedOkfBinary.sha256(binary))
        .isEqualTo(PinnedOkfBinary.SHA256.get(PinnedOkfBinary.assetForHost()));
    // Never in a source tree, so no jar, distribution or image can pick it up.
    assertThat(binary.toAbsolutePath().normalize().toString())
        .contains("/build/okf-validator/" + PinnedOkfBinary.RELEASE + "/")
        .doesNotContain("/src/");
  }

  /**
   * The one rule on which the port follows the normative OKF v0.2 text and the tool does not
   * (docs/okf-import.md, "verified older than generated.at"): okf-agent-memory gates a verification
   * older than {@code generated.at} under {@code --strict}; the normative text makes {@code
   * verified} independent of {@code generated.at} (SPEC.md:392-393), so the port does not.
   */
  static final String SUPERSEDED_VERIFICATION = "(superseded verification)";

  /**
   * What this library writes, run through the real tool next to the port: each pinned example
   * bundle and the edge bundle, imported and exported again. The tool reports no error, broken link
   * or orphan, its warnings are the port's on the same day, and its only gate findings are the
   * documented superseded-verification divergence, which the port does not report.
   */
  @ParameterizedTest
  @ValueSource(strings = {"examples/books", "examples/coaching", "examples/software", "edge"})
  void ourOkfExportPassesTheRealOkfValidateExceptTheDocumentedDivergence(String bundle)
      throws IOException {
    OkfImport.importBundle(
        store,
        SCOPE,
        OkfImportTest.resource("okf/" + bundle),
        EMBEDDER,
        AdmissionSettings.defaults(),
        NOW);
    var out = dir.resolve("export");
    OkfExport.exportScope(store, SCOPE, out);

    var run = PinnedOkfBinary.validate(out, "--strict", "--drift");
    // Both read stale_after against today's date, so they are compared on the same day.
    var port = OkfValidator.validate(out, Instant.now());

    var report = run.report();
    assertThat(report.get("declared_version")).isEqualTo("0.2");
    assertThat(report.get("is_conformant")).as(run.json()).isEqualTo(true);
    assertThat(report.get("concept_count")).isEqualTo(port.conceptCount());
    assertThat(run.count("errors")).as(run.json()).isZero();
    assertThat(run.count("broken_links")).as(run.json()).isZero();
    assertThat(run.count("orphans")).as(run.json()).isZero();
    assertThat(run.count("warnings")).as(run.json()).isEqualTo(port.warnings().size());
    var gate =
        (java.util.List<?>)
            java.util.Objects.requireNonNullElse(report.get("gate_findings"), java.util.List.of());
    assertThat(gate)
        .as(run.json())
        .allSatisfy(line -> assertThat(String.valueOf(line)).contains(SUPERSEDED_VERIFICATION));
    assertThat(port.gateFindings()).isEmpty();
    assertThat(run.exitCode()).isEqualTo(gate.isEmpty() && port.cleanUnderStrictAndDrift() ? 0 : 1);
  }
}
