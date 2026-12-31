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
package com.integrallis.memory.bench.dataset;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * Locates a published evaluation dataset without keeping a copy of it.
 *
 * <p>These datasets are other people's work under their own licenses, and several are tens of
 * megabytes, so vendoring them would mean both redistributing them and carrying them in every
 * checkout. Instead each one is described by where it can be found and what its bytes hash to, and
 * is resolved when a benchmark asks for it.
 *
 * <p>Resolution goes: an explicit path, then the reference-repository clones that already hold most
 * of these files, then a download cache, then the network. The checksum is verified whichever route
 * wins, because the point of naming a dataset in a result is that the reader can obtain the same
 * bytes — and a dataset that quietly differs between machines makes every comparison across them
 * meaningless.
 */
public record DatasetSource(String key, String vendoredPath, String url, String sha256) {

  private static final Map<String, DatasetSource> CATALOGUE =
      Map.of(
          "musique",
          new DatasetSource(
              "musique",
              "HippoRAG/reproduce/dataset/musique.json",
              null,
              "98ed4e21d3076532f6388d42320fb809599c63a0d8dffca8ece5e41922be6b46"),
          "hotpotqa",
          new DatasetSource(
              "hotpotqa",
              "HippoRAG/reproduce/dataset/hotpotqa.json",
              null,
              "3ad9c0bcbf93f41d7004ca6007049c904d2605046b314a2f7ecfb379c64cba6d"),
          "2wikimultihop",
          new DatasetSource(
              "2wikimultihop",
              "HippoRAG/reproduce/dataset/2wikimultihopqa.json",
              null,
              "895cba294064df0c3302c76847b1fc08d99b5619f7663dfaa3b65cd780f1cac4"),
          "longmemeval-oracle",
          new DatasetSource(
              "longmemeval-oracle",
              "graphiti/tests/evals/data/longmemeval_data/longmemeval_oracle.json",
              null,
              "821a2034d219ab45846873dd14c14f12cfe7776e73527a483f9dac095d38620c"),
          "longmemeval-s",
          new DatasetSource(
              "longmemeval-s",
              null,
              "https://huggingface.co/datasets/xiaowu0162/longmemeval-cleaned/resolve/main/longmemeval_s_cleaned.json",
              "d6f21ea9d60a0d56f34a05b609c79c88a451d2ae03597821ea3d5a9678c3a442"),
          "locomo",
          new DatasetSource(
              "locomo",
              null,
              "https://raw.githubusercontent.com/snap-research/locomo/main/data/locomo10.json",
              null),
          // Derived, not downloaded: memory-bench/harness/beam_turns.py writes it from BEAM's 100K
          // parquet (Mohammadta/BEAM @ 3205395e, sha c0519be2...); BEAM as raw messages (#842).
          "beam-turns",
          new DatasetSource(
              "beam-turns",
              null,
              null,
              "2dedcb7ef50b39ce6353d9192b447b335d95a607e01eb9f7beb3b0fd3eb62a0a"),
          // Derived, not downloaded: memory-bench/harness/derivative_keys.py prepare writes it from
          // locomo10.json (sha 79fa87e9...) for the C3/C5 record; LoCoMo as raw turns (#723).
          "locomo-turns",
          new DatasetSource(
              "locomo-turns",
              null,
              null,
              "6733e0e36b81b1c67a16a7d746b71e58b929fc2bffdd025d9328795f9803dc7b"),
          // Derived, not downloaded: memory-bench/harness/admission_dataset.py build writes it from
          // pinned published inputs (#35); see memory-bench/harness/ADMISSION-DATASET.md.
          "admission-v1",
          new DatasetSource(
              "admission-v1",
              null,
              null,
              "a8fd062e56a31a4d3343e4a636f153ee67c071e2bec61f980412d1fd293196b0"),
          "admission-v2",
          new DatasetSource(
              "admission-v2",
              null,
              null,
              "dd1392392e1dba6420c59fd738f8c24b27ba6e87b523d1d934ecd1b9a85e6dee"));

  public static DatasetSource named(String key) {
    var source = CATALOGUE.get(key);
    if (source == null) {
      throw new IllegalArgumentException(
          "unknown dataset '" + key + "'; known: " + String.join(", ", CATALOGUE.keySet()));
    }
    return source;
  }

  /** Every dataset that can be resolved without the network on this machine. */
  public static List<String> availableOffline() {
    return CATALOGUE.values().stream()
        .filter(source -> source.vendoredCopy().isPresent())
        .map(DatasetSource::key)
        .sorted()
        .toList();
  }

  /**
   * Returns a path to the dataset, fetching it only if it is not already somewhere on disk.
   *
   * @throws IllegalStateException if it cannot be obtained, naming where it was looked for
   */
  public Path resolve() {
    var override = System.getProperty("memory.bench.dataset." + key);
    if (override != null) {
      return verified(Path.of(override));
    }
    var vendored = vendoredCopy();
    if (vendored.isPresent()) {
      return verified(vendored.get());
    }
    var cached = cacheDirectory().resolve(key + ".json");
    if (Files.isRegularFile(cached)) {
      return verified(cached);
    }
    if (url == null && vendoredPath == null) {
      var instruction =
          key.equals("admission-v1") || key.equals("admission-v2")
              ? "Derive it with: python3 -I memory-bench/harness/admission_dataset.py build"
                  + " --version "
                  + key
                  + " --sources <dir> --fetch --out "
                  + cached
              : "Supply the derived file with -Dmemory.bench.dataset." + key + "=<path>.";
      throw new IllegalStateException(
          "dataset '%s' is derived, not downloaded, and is not at %s. %s"
              .formatted(key, cached, instruction));
    }
    if (url == null) {
      throw new IllegalStateException(
          "dataset '%s' is not on disk and has no download URL. Expected it at %s, or set -Dmemory.bench.dataset.%s=<path>."
              .formatted(key, referenceRepos().resolve(vendoredPath), key));
    }
    return verified(download(cached));
  }

  /** The copy inside the reference-repository clones, if those are checked out here. */
  java.util.Optional<Path> vendoredCopy() {
    if (vendoredPath == null) {
      return java.util.Optional.empty();
    }
    var candidate = referenceRepos().resolve(vendoredPath);
    return Files.isRegularFile(candidate)
        ? java.util.Optional.of(candidate)
        : java.util.Optional.empty();
  }

  private static Path referenceRepos() {
    return Path.of(
            System.getProperty("memory.bench.referenceRepos", "../memory-research/reference_repos"))
        .toAbsolutePath()
        .normalize();
  }

  private static Path cacheDirectory() {
    return Path.of(System.getProperty("memory.bench.datasetCache", "../memory-datasets/cache"))
        .toAbsolutePath()
        .normalize();
  }

  private Path download(Path target) {
    System.out.printf("Fetching %s from %s%n", key, url);
    try {
      Files.createDirectories(target.getParent());
      try (var client =
          HttpClient.newBuilder()
              .connectTimeout(Duration.ofSeconds(30))
              .followRedirects(HttpClient.Redirect.NORMAL)
              .build()) {
        var partial = target.resolveSibling(target.getFileName() + ".partial");
        var response =
            client.send(
                HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofMinutes(10)).build(),
                HttpResponse.BodyHandlers.ofFile(partial));
        if (response.statusCode() != 200) {
          Files.deleteIfExists(partial);
          throw new IllegalStateException(
              "fetching " + key + " from " + url + " returned HTTP " + response.statusCode());
        }
        // Only named once complete, so an interrupted download cannot be mistaken for a dataset.
        Files.move(partial, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
      }
      return target;
    } catch (IOException e) {
      throw new UncheckedIOException("cannot fetch " + key + " from " + url, e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted fetching " + key, e);
    }
  }

  /** Checks the bytes are the ones this source describes, where a digest is recorded. */
  private Path verified(Path file) {
    if (!Files.isRegularFile(file)) {
      throw new IllegalStateException("dataset '" + key + "' is not a file: " + file);
    }
    if (sha256 == null) {
      return file;
    }
    var actual = digestOf(file);
    if (!actual.equals(sha256)) {
      throw new IllegalStateException(
          """
          dataset '%s' at %s does not have the expected contents.
            expected sha256 %s
            actual   sha256 %s
          Results from these bytes are not comparable with results from the recorded ones."""
              .formatted(key, file, sha256, actual));
    }
    return file;
  }

  private static String digestOf(Path file) {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      try (var stream = Files.newInputStream(file)) {
        var buffer = new byte[1 << 16];
        for (var read = stream.read(buffer); read > 0; read = stream.read(buffer)) {
          digest.update(buffer, 0, read);
        }
      }
      return HexFormat.of().formatHex(digest.digest());
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read " + file, e);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }
}
