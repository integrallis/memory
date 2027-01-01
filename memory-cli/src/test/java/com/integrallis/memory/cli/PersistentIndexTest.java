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
package com.integrallis.memory.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.inference.EmbedderIdentity;
import com.integrallis.memory.api.provenance.WriteAuthority;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The embedded store keeps its vector index on disk (#199).
 *
 * <p>Before this, every command that searched or admitted re-embedded the caller's whole segment on
 * open: about two minutes per {@code recall} at 1,000 memories with the real model. These tests
 * count embedder calls and embedder construction, so "nothing was re-embedded" and "the model was
 * never loaded" are measured effects rather than readings of the code.
 */
class PersistentIndexTest {

  @TempDir Path home;

  private Path store() {
    return home.resolve("store");
  }

  /**
   * Words hashed to fixed random directions in 64 dimensions and summed: deterministic, model-free,
   * and spread out enough that distinct texts are not near-duplicates of each other.
   */
  static final class Counting implements Embedder {
    final AtomicInteger embeds = new AtomicInteger();
    private final EmbedderIdentity identity;

    Counting(String coordinate) {
      this.identity = EmbedderIdentity.ofCoordinate(coordinate);
    }

    @Override
    public float[] embed(String text) {
      embeds.incrementAndGet();
      var vector = new float[64];
      for (var word : text.toLowerCase(Locale.ROOT).split("\\W+")) {
        if (word.isEmpty()) {
          continue;
        }
        var random = new Random(word.hashCode());
        for (var d = 0; d < vector.length; d++) {
          vector[d] += (float) random.nextGaussian();
        }
      }
      return vector;
    }

    @Override
    public int dimension() {
      return 64;
    }

    @Override
    public Optional<EmbedderIdentity> identity() {
      return Optional.of(identity);
    }
  }

  /** A source that counts how often it constructs the embedder, and declares its identity. */
  private static EmbedderSource source(Counting embedder, AtomicInteger opens) {
    return new EmbedderSource(
        "counting " + embedder.identity.model(),
        () -> {
          opens.incrementAndGet();
          return embedder;
        },
        false,
        embedder.identity());
  }

  private CliEnvironment env(EmbedderSource source, PrintStream err) {
    var out = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
    return new CliEnvironment(
        Map.of("MEMORY_HOME", home.toString()), home, "jordan", out, err, source);
  }

  private EmbeddedBackend backend(EmbedderSource source, PrintStream err) {
    var settings =
        new Settings(
            Map.of(
                "mode", "embedded",
                "store", store().toString(),
                "tenant", "default",
                "user", "jordan"),
            Map.of());
    return new EmbeddedBackend(settings, env(source, err));
  }

  private static PrintStream sink(ByteArrayOutputStream bytes) {
    return new PrintStream(bytes, true, StandardCharsets.UTF_8);
  }

  private static Backend.Remember remember(String text) {
    return new Backend.Remember(
        text,
        "semantic",
        WriteAuthority.HUMAN,
        Optional.empty(),
        Optional.empty(),
        Optional.empty());
  }

  private static Backend.Recall recall(String query) {
    return new Backend.Recall(
        query, 10, Optional.empty(), Optional.empty(), Optional.empty(), false);
  }

  private static String text(int i) {
    return "note " + i + " about topic" + (i % 37) + " and item" + i;
  }

  /** The embedded store the CLI opens ranks without recency, the library default since #842. */
  @Test
  void theEmbeddedStoreRanksWithoutRecency() throws IOException {
    var embedder = new Counting("test:recency-default:1");
    try (var backend =
        backend(source(embedder, new AtomicInteger()), sink(new ByteArrayOutputStream()))) {
      assertThat(backend.openForServing().engine().settings().describe()).contains(" recency=off ");
    }
  }

  @Test
  void deferredNewIndexStillPurgesItsBytesAfterTheFirstWrite() throws IOException {
    var embedder = new Counting("test:deferred:1");
    var opens = new AtomicInteger();
    var scope = com.integrallis.memory.api.model.MemoryScope.of("default", "jordan");
    try (var backend = backend(source(embedder, opens), sink(new ByteArrayOutputStream()))) {
      var memory = backend.openForServing();
      assertThat(opens).hasValue(0);
      assertThat(store().resolve(EmbeddedBackend.VECTORS_DIR)).doesNotExist();
      var record = backend.remember(remember("Copperbirch74 private erasure marker")).record();
      assertThat(opens).hasValue(1);
      assertThat(memory.engine().get(scope, record.id())).isPresent();
      memory.erase(
          com.integrallis.memory.api.security.Principal.user("jordan", "default"),
          scope,
          "deferred-index-erasure");
      memory.purgePending();
      assertThat(
              memory.erasureStatus("default", "deferred-index-erasure").orElseThrow().purgeStatus())
          .isEqualTo(com.integrallis.memory.api.erasure.PurgeStatus.PURGED);
    }
    if (Files.exists(store().resolve(EmbeddedBackend.VECTORS_DIR))) {
      try (var files = Files.walk(store().resolve(EmbeddedBackend.VECTORS_DIR))) {
        for (var file : files.filter(Files::isRegularFile).toList())
          assertThat(new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1))
              .doesNotContain("Copperbirch74");
      }
    }
    var reopened = new Counting("test:deferred:1");
    try (var backend =
        backend(source(reopened, new AtomicInteger()), sink(new ByteArrayOutputStream()))) {
      assertThat(backend.openForServing().engine().records(scope)).isEmpty();
      assertThat(reopened.embeds).hasValue(0);
    }
  }

  /** Seeds {@code n} memories through one backend, so one store open serves every write. */
  private List<String> seed(int n, Counting embedder) {
    var ids = new ArrayList<String>(n);
    try (var backend =
        backend(source(embedder, new AtomicInteger()), sink(new ByteArrayOutputStream()))) {
      for (var i = 0; i < n; i++) {
        ids.add(backend.remember(remember(text(i))).record().id());
      }
    }
    return ids;
  }

  private CliRun cli(EmbedderSource source, String... args) {
    var out = new ByteArrayOutputStream();
    var err = new ByteArrayOutputStream();
    var command = new ArrayList<String>(List.of("--store", store().toString()));
    command.addAll(List.of(args));
    int exit;
    try (var outStream = sink(out);
        var errStream = sink(err)) {
      exit =
          MemoryCli.run(
              new CliEnvironment(
                  Map.of("MEMORY_HOME", home.toString()),
                  home,
                  "jordan",
                  outStream,
                  errStream,
                  source),
              command.toArray(String[]::new));
    }
    return new CliRun(
        exit, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
  }

  @Test
  @DisplayName(
      "reopening a 1,000-memory store embeds the query and nothing else; recall is unchanged")
  void reopeningAThousandMemoriesEmbedsOnlyTheQuery() {
    var embedder = new Counting("test.memory:counting:1");
    // Written and recalled in one backend, as one process would; then recalled from a fresh one.
    List<CliRecord> before;
    try (var writer =
        backend(source(embedder, new AtomicInteger()), sink(new ByteArrayOutputStream()))) {
      for (var i = 0; i < 1000; i++) {
        writer.remember(remember(text(i)));
      }
      assertThat(embedder.embeds).as("one embedding per remembered memory").hasValue(1000);
      before = writer.recall(recall("item500 topic19"));
    }
    embedder.embeds.set(0);
    var opens = new AtomicInteger();
    var err = new ByteArrayOutputStream();
    List<CliRecord> after;
    try (var reopened = backend(source(embedder, opens), sink(err))) {
      after = reopened.recall(recall("item500 topic19"));
    }

    assertThat(embedder.embeds).as("the query, and not one of the 1,000 records").hasValue(1);
    assertThat(after).isEqualTo(before);
    assertThat(after.getFirst().content()).isEqualTo(text(500));
    assertThat(err.toString(StandardCharsets.UTF_8))
        .as("nothing to migrate, nothing said")
        .isEmpty();
  }

  @Test
  @DisplayName("an embedder with another identity is refused before its model is loaded")
  void aDifferentEmbedderIsRefused() {
    seed(3, new Counting("test.memory:model-a:1"));
    var other = new Counting("test.memory:model-b:1");
    var opens = new AtomicInteger();

    try (var backend = backend(source(other, opens), sink(new ByteArrayOutputStream()))) {
      assertThatThrownBy(() -> backend.recall(recall("note")))
          .isInstanceOfSatisfying(
              CliException.class,
              refused -> {
                assertThat(refused.exitCode()).isEqualTo(ExitCode.ERROR);
                assertThat(refused.getMessage())
                    .contains("test.memory:model-a")
                    .contains("test.memory:model-b")
                    .contains(store().resolve(EmbeddedBackend.VECTORS_DIR).toString());
              });
    }
    assertThat(opens).as("the refusal needs no model").hasValue(0);
    assertThat(other.embeds).hasValue(0);
  }

  @Test
  @DisplayName("get, list, history, log and blame never construct the embedder")
  void commandsThatNeverEmbedConstructNoEmbedder() {
    var embedder = new Counting("test.memory:counting:1");
    var ids = seed(5, embedder);
    var opens = new AtomicInteger();
    var source = source(embedder, opens);
    embedder.embeds.set(0);

    for (var args :
        List.of(
            new String[] {"get", ids.get(2)},
            new String[] {"list"},
            new String[] {"list", "--all"},
            new String[] {"history", ids.get(2)},
            new String[] {"log"},
            new String[] {"blame", ids.get(2)},
            new String[] {"retract", ids.get(4)})) {
      var run = cli(source, args);
      assertThat(run.exit()).as(String.join(" ", args) + ": " + run.err()).isZero();
    }

    assertThat(opens).as("the model was never loaded").hasValue(0);
    assertThat(embedder.embeds).hasValue(0);
  }

  @Test
  @DisplayName(
      "a store from before the persistent index rebuilds once, says so, and writes the recipe")
  void anOldStoreMigratesOnceAndSaysSo() throws IOException {
    var embedder = new Counting("test.memory:counting:1");
    seed(20, embedder);
    // What a store written before #199 looks like: the records, the sessions and the journal, and
    // no vector index.
    deleteRecursively(store().resolve(EmbeddedBackend.VECTORS_DIR));
    embedder.embeds.set(0);
    var source = source(embedder, new AtomicInteger());

    var first = cli(source, "recall", "item7");
    assertThat(first.exit()).as(first.err()).isZero();
    assertThat(first.err())
        .contains("20 memories")
        .contains(store().resolve(EmbeddedBackend.VECTORS_DIR).toString());
    assertThat(embedder.embeds).as("every record once, and the query").hasValue(21);
    assertThat(store().resolve(EmbeddedBackend.VECTORS_DIR).resolve("recipe.json")).exists();

    embedder.embeds.set(0);
    var second = cli(source, "recall", "item7");
    assertThat(second.exit()).as(second.err()).isZero();
    assertThat(second.err()).as("the rebuild happened once").isEmpty();
    assertThat(embedder.embeds).hasValue(1);
    assertThat(second.out()).isEqualTo(first.out());
  }

  @Test
  @DisplayName("a second writer is refused while the first holds the store")
  void aSecondWriterIsRefused() {
    var embedder = new Counting("test.memory:counting:1");
    try (var first =
        backend(source(embedder, new AtomicInteger()), sink(new ByteArrayOutputStream()))) {
      first.remember(remember("the first writer holds the store"));

      var run = cli(source(embedder, new AtomicInteger()), "remember", "a second writer");
      assertThat(run.exit()).isEqualTo(ExitCode.BUSY.code());
      assertThat(run.err()).contains("another memory process").contains(store().toString());

      // A read also opens the facade's restart maintenance, so it needs exclusive ownership.
      assertThat(cli(source(embedder, new AtomicInteger()), "list").exit())
          .isEqualTo(ExitCode.BUSY.code());
    }
    // Released with the first writer.
    assertThat(cli(source(embedder, new AtomicInteger()), "remember", "now it may").exit())
        .isZero();
  }

  private static void deleteRecursively(Path root) throws IOException {
    try (var paths = Files.walk(root)) {
      for (var path : paths.sorted(Comparator.reverseOrder()).toList()) {
        Files.delete(path);
      }
    }
  }
}
