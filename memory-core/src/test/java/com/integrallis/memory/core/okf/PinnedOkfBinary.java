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

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * #13: the third-party {@code okf} validator, fetched for tests only from a pinned, checksummed
 * release of {@code github.com/okf-memory/okf-agent-memory} (MIT). Test source set only: it is
 * downloaded into this module's build directory and never enters a jar, a distribution or an image.
 *
 * <p>The release is {@code v0.7.2}, whose tag is commit {@code d0139dc} — the same commit {@link
 * OkfValidator} ports, so the binary and the port read the same rules. Each digest below is the
 * release's {@code checksums.txt} line for that asset, and GitHub's own asset digest agrees (both
 * read 2026-12-05).
 *
 * <p>The fetch fails closed on identity: a digest mismatch, of a download or of a cached file,
 * throws {@link FetchRefused} and the file is deleted; a cached binary is re-hashed before every
 * use. Absence is different: with no release asset for the platform, no network or a non-200 answer
 * ({@link Unavailable}), the tests skip with the reason, because the default build stays offline
 * (AGENTS.md), unless {@value #REQUIRED_ENV}=1 requires the binary, as CI does.
 */
public final class PinnedOkfBinary {

  public static final String RELEASE = "v0.7.2";
  static final String COMMIT = "d0139dc658ce0c12e6142aeb3cfe661c494211b7";
  static final String BASE_URL =
      "https://github.com/okf-memory/okf-agent-memory/releases/download/" + RELEASE + "/";

  /** Asset name to SHA-256, from the release's {@code checksums.txt}. */
  static final Map<String, String> SHA256 =
      Map.of(
          "okf-linux-amd64", "e3a37b3af7a99d53f8ef0b685af7c2207c5ccc6b3d5ad87738005d6768861709",
          "okf-linux-arm64", "dc0bed0ff1f8ab74a4c8527f68c5dddfcbace6a1adeffcbb530cd3f3c7a7931b",
          "okf-darwin-amd64", "40c40703ae7a248aa3341b42b3bb69e1653d4a4c6645c2e7cc25f5778213c33a",
          "okf-darwin-arm64", "5d9e3be844c47b978dfcbc3430d4c1bc8d606705d8817a6c7d695fa06f476318");

  /**
   * The environment variable that makes the binary required: set to {@code 1} (CI), an unavailable
   * binary fails the tests instead of skipping them, so a skip cannot hide a regression there.
   */
  public static final String REQUIRED_ENV = "MEMORY_REQUIRE_OKF_BINARY";

  /** Thrown when the binary cannot be proven to be the pinned one: a digest mismatch. Fails. */
  static class FetchRefused extends IllegalStateException {
    @java.io.Serial private static final long serialVersionUID = 1L;

    FetchRefused(String message) {
      super(message);
    }

    FetchRefused(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /**
   * Thrown when no binary could be had at all: no release asset for this platform, no network, a
   * non-200 answer. Skips the tests unless {@link #REQUIRED_ENV} requires the binary.
   */
  static final class Unavailable extends FetchRefused {
    @java.io.Serial private static final long serialVersionUID = 1L;

    Unavailable(String message) {
      super(message);
    }

    Unavailable(String message, Throwable cause) {
      super(message, cause);
    }
  }

  private PinnedOkfBinary() {}

  /** The asset this host runs, or a refusal when the release has none for it. */
  static String assetForHost() {
    var os = System.getProperty("os.name").toLowerCase(Locale.ROOT);
    var arch = System.getProperty("os.arch").toLowerCase(Locale.ROOT);
    var goos = os.contains("mac") ? "darwin" : os.contains("linux") ? "linux" : null;
    var goarch =
        switch (arch) {
          case "amd64", "x86_64" -> "amd64";
          case "aarch64", "arm64" -> "arm64";
          default -> null;
        };
    var asset = "okf-" + goos + "-" + goarch;
    if (goos == null || goarch == null || !SHA256.containsKey(asset)) {
      throw new Unavailable(
          "no pinned okf " + RELEASE + " binary for os.name=" + os + " os.arch=" + arch);
    }
    return asset;
  }

  /** Where tests cache the binary: the build directory Gradle names, never a source tree. */
  static Path cacheDir() {
    var configured = System.getProperty("okf.validator.cache");
    return Path.of(configured != null ? configured : "build/okf-validator").resolve(RELEASE);
  }

  /**
   * The pinned binary, or the test skipped (offline, the repo's default build) or failed (under
   * {@link #REQUIRED_ENV}=1) when it cannot be had. A digest mismatch always fails.
   */
  public static Path binaryOrSkip() {
    return available(PinnedOkfBinary::binary, "1".equals(System.getenv(REQUIRED_ENV)));
  }

  /**
   * {@code fetch}'s binary; an {@link Unavailable} becomes a skip, or a failure when {@code
   * required}. Any other refusal (a digest mismatch) propagates and fails.
   */
  static Path available(java.util.function.Supplier<Path> fetch, boolean required) {
    try {
      return fetch.get();
    } catch (Unavailable e) {
      if (required) {
        throw new AssertionError(
            "the pinned okf "
                + RELEASE
                + " binary is required ("
                + REQUIRED_ENV
                + "=1) and is"
                + " unavailable: "
                + e.getMessage(),
            e);
      }
      org.junit.jupiter.api.Assumptions.abort(
          "the pinned okf "
              + RELEASE
              + " binary is not cached and could not be fetched (offline?);"
              + " skipping. "
              + e.getMessage());
      throw e;
    }
  }

  /** The pinned binary for this host, downloaded and verified on first use. */
  public static Path binary() {
    var asset = assetForHost();
    return fetch(URI.create(BASE_URL + asset), SHA256.get(asset), cacheDir().resolve(asset));
  }

  /**
   * Fetches {@code from} into {@code target} unless a file already there hashes to {@code sha256}.
   * Fails closed: anything that does not hash to {@code sha256} is deleted and refused.
   */
  static Path fetch(URI from, String sha256, Path target) {
    try {
      if (Files.exists(target)) {
        var cached = sha256(target);
        if (cached.equals(sha256)) {
          target.toFile().setExecutable(true);
          return target;
        }
        // A cached file that is not the pinned binary was changed after download: refused and
        // deleted, never silently replaced, so the change is seen (the next run fetches afresh).
        Files.delete(target);
        throw new FetchRefused(
            "checksum mismatch for cached "
                + target
                + ": expected sha256 "
                + sha256
                + ", got "
                + cached
                + "; deleted");
      }
      Files.createDirectories(target.getParent());
      var partial =
          Files.createTempFile(target.getParent(), target.getFileName().toString(), ".part");
      try {
        var client =
            HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(30))
                .build();
        var response =
            client.send(
                HttpRequest.newBuilder(from).timeout(Duration.ofMinutes(5)).GET().build(),
                HttpResponse.BodyHandlers.ofFile(partial));
        if (response.statusCode() != 200) {
          throw new Unavailable("GET " + from + " answered HTTP " + response.statusCode());
        }
        var actual = sha256(partial);
        if (!actual.equals(sha256)) {
          throw new FetchRefused(
              "checksum mismatch for " + from + ": expected sha256 " + sha256 + ", got " + actual);
        }
        Files.move(
            partial, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      } finally {
        Files.deleteIfExists(partial);
      }
      if (!target.toFile().setExecutable(true)) {
        throw new FetchRefused("cannot mark " + target + " executable");
      }
      return target;
    } catch (IOException e) {
      throw new Unavailable("cannot fetch " + from + ": " + e, e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new Unavailable("interrupted fetching " + from, e);
    }
  }

  static String sha256(Path file) throws IOException {
    try (InputStream in = Files.newInputStream(file)) {
      var digest = MessageDigest.getInstance("SHA-256");
      var buf = new byte[1 << 16];
      for (int n; (n = in.read(buf)) > 0; ) {
        digest.update(buf, 0, n);
      }
      return HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** What {@code okf validate --json} printed and the exit status it ended with. */
  public record Run(int exitCode, String json, String stderr) {

    /** The parsed {@code --json} report. */
    public Map<String, Object> report() {
      try {
        return new com.fasterxml.jackson.databind.ObjectMapper()
            .readValue(
                json, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
      } catch (IOException e) {
        throw new IllegalStateException("okf validate printed no JSON report: " + json, e);
      }
    }

    /**
     * Every line the report carries, in the order errors, warnings, gate findings, broken links,
     * orphans; a broken link (an object in the JSON) reads as its three fields joined by spaces.
     */
    public List<String> findings() {
      var report = report();
      var out = new ArrayList<String>();
      for (var key : List.of("errors", "warnings", "gate_findings", "broken_links", "orphans")) {
        if (report.get(key) instanceof List<?> items) {
          for (var item : items) {
            out.add(
                item instanceof Map<?, ?> link
                    ? link.get("source_concept")
                        + " "
                        + link.get("target_href")
                        + " "
                        + link.get("reason")
                    : String.valueOf(item));
          }
        }
      }
      return out;
    }

    /** How many entries the report lists under {@code key}; {@code null} (Go's nil slice) is 0. */
    public int count(String key) {
      return report().get(key) instanceof List<?> items ? items.size() : 0;
    }
  }

  /** Runs {@code okf validate <bundle> <flags...> --json} with the pinned binary. */
  public static Run validate(Path bundle, String... flags) {
    var args = new ArrayList<String>(List.of("validate", bundle.toString()));
    args.addAll(List.of(flags));
    args.add("--json");
    return run(binaryOrSkip(), Duration.ofMinutes(2), args.toArray(String[]::new));
  }

  /**
   * Runs {@code binary args...}: stdout is read on its own thread while this one waits at most
   * {@code timeout} for the exit, so a child that hangs with stdout open is stopped rather than
   * waited on; stderr goes to a file of its own and never into the JSON.
   */
  static Run run(Path binary, Duration timeout, String... args) {
    var command = new ArrayList<String>(List.of(binary.toString()));
    command.addAll(List.of(args));
    Path errFile = null;
    Process process = null;
    try {
      errFile = Files.createTempFile("okf-stderr", ".txt");
      process =
          new ProcessBuilder(command)
              .redirectError(ProcessBuilder.Redirect.to(errFile.toFile()))
              .start();
      var stdout = process.getInputStream();
      var out =
          java.util.concurrent.CompletableFuture.supplyAsync(
              () -> {
                try {
                  return new String(stdout.readAllBytes(), StandardCharsets.UTF_8);
                } catch (IOException e) {
                  throw new java.io.UncheckedIOException(e);
                }
              });
      if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
        throw new IllegalStateException("okf did not finish within " + timeout + ": " + command);
      }
      var json = out.get(30, TimeUnit.SECONDS);
      return new Run(process.exitValue(), json, Files.readString(errFile));
    } catch (IOException
        | java.util.concurrent.ExecutionException
        | java.util.concurrent.TimeoutException e) {
      throw new IllegalStateException("cannot run " + command + ": " + e, e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted running " + command, e);
    } finally {
      if (process != null && process.isAlive()) {
        process.destroyForcibly();
      }
      if (errFile != null) {
        try {
          Files.deleteIfExists(errFile);
        } catch (IOException ignored) {
          // a temp file; the OS reclaims it
        }
      }
    }
  }
}
