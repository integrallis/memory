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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.SimpleFileServer;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #404: install.sh, the POSIX shell installer, run by {@code /bin/sh} as a user runs it.
 *
 * <p>No GitHub Release is needed: each test serves a release from a temporary directory over HTTP
 * on the loopback interface (the JDK's {@link SimpleFileServer}) and points the script at it with
 * {@code MEMORY_INSTALL_BASE_URL}. The artifact is a small shell script standing in for the native
 * image, so the installed {@code memory --version} really runs. The platform is fixed with a {@code
 * uname} placed first on {@code PATH}, so every host sees the same artifact names. Nothing here
 * runs sudo: the {@code --sudo} plans are checked with {@code --dry-run}.
 */
class InstallScriptTest {

  private static final String VERSION = "v9.9.9-test";

  private static final String ARTIFACT = "memory-" + VERSION + "-linux-x86_64";

  private static final String FAKE_CLI = "#!/bin/sh\necho \"memory 9.9.9-test\"\n";

  @TempDir Path home;

  @TempDir Path work;

  private Path release;

  private HttpServer server;

  /** A file name the server answers 500 for, as a failing server would; null for none. */
  private volatile String failing;

  @BeforeEach
  void serveRelease() throws IOException {
    release = Files.createDirectories(work.resolve("release"));
    Files.createDirectories(release.resolve(VERSION));
    var files = SimpleFileServer.createFileHandler(release);
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext(
        "/",
        exchange -> {
          var name = failing;
          if (name != null && exchange.getRequestURI().getPath().endsWith("/" + name)) {
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
            return;
          }
          files.handle(exchange);
        });
    server.start();
  }

  @AfterEach
  void stopServing() {
    server.stop(0);
  }

  private String baseUrl() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  private record Exited(int status, String out, String err) {}

  /** Writes an asset into the served release. */
  private Path asset(String name, String content) throws IOException {
    return Files.writeString(release.resolve(VERSION).resolve(name), content);
  }

  private static String sha256(String content) throws Exception {
    return HexFormat.of()
        .formatHex(
            MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8)));
  }

  /** The release a good build publishes: the artifact and a checksums.txt listing it. */
  private void goodRelease() throws Exception {
    asset(ARTIFACT, FAKE_CLI);
    asset("checksums.txt", sha256(FAKE_CLI) + "  " + ARTIFACT + "\n");
  }

  /** A directory holding a {@code uname} that reports {@code system} and {@code machine}. */
  private Path unameReporting(String system, String machine) throws IOException {
    var dir = Files.createDirectories(work.resolve("uname-" + system + "-" + machine));
    var uname = dir.resolve("uname");
    Files.writeString(
        uname,
        "#!/bin/sh\ncase \"$1\" in\n  -s) echo "
            + system
            + " ;;\n  -m) echo "
            + machine
            + " ;;\n  *) echo "
            + system
            + " ;;\nesac\n");
    Files.setPosixFilePermissions(uname, PosixFilePermissions.fromString("rwxr-xr-x"));
    return dir;
  }

  private Path linuxX8664() throws IOException {
    return unameReporting("Linux", "x86_64");
  }

  private static String script() {
    var scriptProp = System.getProperty("memory.install.script");
    var script =
        scriptProp != null ? scriptProp : Path.of("install.sh").toAbsolutePath().toString();
    assertThat(Path.of(script)).as("install.sh must exist at " + script).exists();
    return script;
  }

  /**
   * Runs install.sh with {@code /bin/sh}, HOME at the test's home, PREFIX unset, the given
   * directories first on PATH (or PATH replaced when {@code pathOnly}), and the release URL set.
   */
  private Exited run(
      List<Path> pathFirst, boolean pathOnly, Map<String, String> extra, String... args)
      throws Exception {
    var command = new ArrayList<String>();
    command.add("/bin/sh");
    command.add(script());
    command.addAll(List.of(args));
    var builder = new ProcessBuilder(command);
    var environment = builder.environment();
    environment.remove("PREFIX");
    environment.remove("VERSION");
    environment.put("HOME", home.toString());
    environment.put("MEMORY_INSTALL_BASE_URL", baseUrl());
    var path = new ArrayList<String>();
    pathFirst.forEach(dir -> path.add(dir.toString()));
    if (!pathOnly) {
      path.add(System.getenv("PATH"));
    }
    environment.put("PATH", String.join(File.pathSeparator, path));
    environment.putAll(extra);
    var out = work.resolve("stdout-" + System.nanoTime());
    var err = work.resolve("stderr-" + System.nanoTime());
    builder.redirectOutput(out.toFile()).redirectError(err.toFile());
    var process = builder.start();
    assertThat(process.waitFor(2, TimeUnit.MINUTES)).as("install.sh finished").isTrue();
    return new Exited(process.exitValue(), Files.readString(out), Files.readString(err));
  }

  private Exited run(Path unameDir, String... args) throws Exception {
    return run(List.of(unameDir), false, Map.of(), args);
  }

  private Path installed() {
    return home.resolve(".local/bin/memory");
  }

  private static boolean root() {
    return "root".equals(System.getProperty("user.name"));
  }

  // ------------------------------------------------------------------ dry runs and options

  @Test
  void dryRunPrintsWhatItWouldDo() throws Exception {
    var exited = run(linuxX8664(), "--dry-run", "--version", "v0.0.1");
    assertThat(exited.status()).isZero();
    assertThat(exited.out()).contains("Would install");
    assertThat(home.resolve(".local")).doesNotExist();
  }

  @Test
  void dryRunWithPrefixHonoursIt() throws Exception {
    var exited =
        run(
            linuxX8664(),
            "--dry-run",
            "--prefix",
            home.resolve("apps").toString(),
            "--version",
            "v0.0.1");
    assertThat(exited.status()).isZero();
    assertThat(exited.out()).contains(home.resolve("apps/bin/memory").toString());
  }

  @Test
  void unknownOptionExitsTwo() throws Exception {
    var exited = run(linuxX8664(), "--bogus");
    assertThat(exited.status()).isEqualTo(2);
    assertThat(exited.err()).contains("Unknown option");
  }

  // ------------------------------------------------------------------ a verified install

  @Test
  void installsTheVerifiedArtifactAndItsVersionRuns() throws Exception {
    goodRelease();

    var exited = run(linuxX8664(), "--version", VERSION);

    assertThat(exited.status()).as(exited.err()).isZero();
    assertThat(installed()).isRegularFile().isExecutable();
    // The installer's own smoke test printed the installed binary's version...
    assertThat(exited.out()).contains("Installed memory " + VERSION).contains("memory 9.9.9-test");
    // ...and the installed command answers --version when run directly.
    var version = new ProcessBuilder(installed().toString(), "--version").start();
    assertThat(version.waitFor(1, TimeUnit.MINUTES)).isTrue();
    assertThat(version.exitValue()).isZero();
    assertThat(new String(version.getInputStream().readAllBytes(), StandardCharsets.UTF_8))
        .isEqualTo("memory 9.9.9-test\n");
  }

  // ------------------------------------------------------------------ verification fails closed

  @Test
  void checksumMismatchExitsOneAndInstallsNothing() throws Exception {
    asset(ARTIFACT, FAKE_CLI);
    asset("checksums.txt", sha256("a different build\n") + "  " + ARTIFACT + "\n");

    var exited = run(linuxX8664(), "--version", VERSION);

    assertThat(exited.status()).isEqualTo(1);
    assertThat(exited.err()).contains("checksum mismatch").contains(ARTIFACT);
    assertThat(installed()).doesNotExist();
    assertThat(home.resolve(".local")).doesNotExist();
  }

  @Test
  void aReleaseWithoutChecksumsExitsOneAndInstallsNothing() throws Exception {
    asset(ARTIFACT, FAKE_CLI);

    var exited = run(linuxX8664(), "--version", VERSION);

    assertThat(exited.status()).isEqualTo(1);
    assertThat(exited.err()).contains("no checksums.txt");
    assertThat(installed()).doesNotExist();
  }

  @Test
  void aServerErrorFetchingChecksumsIsADownloadFailureExitingThree() throws Exception {
    goodRelease();
    failing = "checksums.txt";

    var exited = run(linuxX8664(), "--version", VERSION);

    assertThat(exited.status()).as(exited.err()).isEqualTo(3);
    assertThat(exited.err()).contains("download failed").contains("checksums.txt");
    assertThat(installed()).doesNotExist();
  }

  @Test
  void anUnreachableReleaseIsADownloadFailureExitingThree() throws Exception {
    int closedPort;
    try (var socket = new java.net.ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      closedPort = socket.getLocalPort();
    }

    var exited =
        run(
            List.of(linuxX8664()),
            false,
            Map.of("MEMORY_INSTALL_BASE_URL", "http://127.0.0.1:" + closedPort),
            "--version",
            VERSION);

    assertThat(exited.status()).as(exited.err()).isEqualTo(3);
    assertThat(exited.err()).contains("download failed");
    assertThat(installed()).doesNotExist();
  }

  @Test
  void aLocalReleaseWithoutChecksumsExitsOneAndAnUnreadableOneExitsThree() throws Exception {
    asset(ARTIFACT, FAKE_CLI);
    var local = Map.of("MEMORY_INSTALL_BASE_URL", release.toUri().toString());

    var missing = run(List.of(linuxX8664()), false, local, "--version", VERSION);

    assertThat(missing.status()).as(missing.err()).isEqualTo(1);
    assertThat(missing.err()).contains("no checksums.txt");

    assumeTrue(!root(), "root reads any file");
    var checksums = asset("checksums.txt", sha256(FAKE_CLI) + "  " + ARTIFACT + "\n");
    Files.setPosixFilePermissions(checksums, PosixFilePermissions.fromString("---------"));
    try {
      var unreadable = run(List.of(linuxX8664()), false, local, "--version", VERSION);

      assertThat(unreadable.status()).as(unreadable.err()).isEqualTo(3);
      assertThat(unreadable.err()).contains("download failed");
    } finally {
      Files.setPosixFilePermissions(checksums, PosixFilePermissions.fromString("rw-r--r--"));
    }
    assertThat(installed()).doesNotExist();
  }

  @Test
  void anArtifactChecksumsDoesNotListExitsOneAndInstallsNothing() throws Exception {
    asset(ARTIFACT, FAKE_CLI);
    asset("checksums.txt", sha256(FAKE_CLI) + "  memory-cli-" + VERSION + ".jar\n");

    var exited = run(linuxX8664(), "--version", VERSION);

    assertThat(exited.status()).isEqualTo(1);
    assertThat(exited.err()).contains("does not list " + ARTIFACT);
    assertThat(installed()).doesNotExist();
  }

  @Test
  void noSha256ToolExitsOneAndInstallsNothing() throws Exception {
    goodRelease();
    // PATH holds only the commands install.sh needs besides a SHA-256 tool.
    var bin = Files.createDirectories(work.resolve("no-sha-bin"));
    for (var tool :
        List.of(
            "sh", "curl", "dirname", "id", "mktemp", "rm", "cp", "awk", "tr", "mkdir", "install",
            "grep", "sed", "cat")) {
      Files.createSymbolicLink(bin.resolve(tool), onPath(tool));
    }
    Files.copy(linuxX8664().resolve("uname"), bin.resolve("uname"));

    var exited = run(List.of(bin), true, Map.of(), "--version", VERSION);

    assertThat(exited.status()).as(exited.err()).isEqualTo(1);
    assertThat(exited.err()).contains("no SHA-256 tool");
    assertThat(installed()).doesNotExist();
  }

  private static Path onPath(String tool) {
    for (var dir : System.getenv("PATH").split(File.pathSeparator)) {
      var candidate = Path.of(dir, tool);
      if (Files.isExecutable(candidate)) {
        return candidate;
      }
    }
    throw new AssertionError(tool + " is not on PATH");
  }

  // ------------------------------------------------------------------ unsupported platforms

  @Test
  void unsupportedOsExitsTwoNamingTheSupportedOnes() throws Exception {
    goodRelease();

    var exited = run(unameReporting("SunOS", "x86_64"), "--version", VERSION);

    assertThat(exited.status()).isEqualTo(2);
    assertThat(exited.err())
        .containsIgnoringCase("unsupported OS: SunOS")
        .contains("supported: Linux, macOS");
    assertThat(home.resolve(".local")).doesNotExist();
  }

  @Test
  void unsupportedArchitectureExitsTwoNamingTheSupportedOnes() throws Exception {
    goodRelease();

    var exited = run(unameReporting("Linux", "mips64"), "--version", VERSION);

    assertThat(exited.status()).isEqualTo(2);
    assertThat(exited.err())
        .containsIgnoringCase("unsupported architecture: mips64")
        .contains("supported: x86_64, aarch64");
    assertThat(home.resolve(".local")).doesNotExist();
  }

  @Test
  void anIntelMacExitsTwoSayingTheNativeBuildIsAppleSiliconOnly() throws Exception {
    // #509 (owner decision 2026-12-06): no GraalVM 25 release ships darwin-x86_64, so there is no
    // Intel macOS image; the installer says so instead of failing on a missing download.
    goodRelease();

    var exited = run(unameReporting("Darwin", "x86_64"), "--version", VERSION);

    assertThat(exited.status()).isEqualTo(2);
    assertThat(exited.err()).contains("Intel").contains("Apple Silicon");
    assertThat(home.resolve(".local")).doesNotExist();
  }

  // ------------------------------------------------------------------ --sudo, never run

  @Test
  void sudoWithoutAPrefixPlansTheSystemPrefix() throws Exception {
    assumeTrue(!root(), "as root the plan carries no sudo");

    // The default ~/.local never needs sudo, so --sudo alone means the system prefix /usr/local.
    var exited = run(linuxX8664(), "--sudo", "--dry-run", "--version", VERSION);

    assertThat(exited.status()).as(exited.err()).isZero();
    assertThat(exited.out()).contains("to /usr/local/bin/memory with sudo");
  }

  /** A prefix whose bin directory the test user cannot write; {@link #unlock} restores it. */
  private Path lockedPrefix() throws IOException {
    var prefix = Files.createDirectories(home.resolve("locked"));
    var bin = Files.createDirectories(prefix.resolve("bin"));
    Files.setPosixFilePermissions(bin, PosixFilePermissions.fromString("r-xr-xr-x"));
    return prefix;
  }

  private static void unlock(Path prefix) throws IOException {
    Files.setPosixFilePermissions(
        prefix.resolve("bin"), PosixFilePermissions.fromString("rwxr-xr-x"));
  }

  // Replaces anUnwritableInstallDirectoryFallsBackToTheSystemDirectory (owner decision
  // 2026-12-06): an unwritable directory never switches to /usr/local/bin.
  @Test
  void anUnwritableInstallDirectoryExitsThreeAndInstallsNothing() throws Exception {
    assumeTrue(!root(), "root can write any directory");
    goodRelease();
    var prefix = lockedPrefix();
    try {
      var exited = run(linuxX8664(), "--prefix", prefix.toString(), "--version", VERSION);

      assertThat(exited.status()).as(exited.err()).isEqualTo(3);
      assertThat(exited.err())
          .contains(prefix.resolve("bin") + " is not writable")
          .contains("--sudo")
          .doesNotContain("/usr/local/bin");
      assertThat(exited.out()).doesNotContain("Installed");
      assertThat(prefix.resolve("bin/memory")).doesNotExist();
    } finally {
      unlock(prefix);
    }
  }

  @Test
  void sudoInstallsIntoTheChosenPrefix() throws Exception {
    assumeTrue(!root(), "as root the plan carries no sudo");
    var prefix = lockedPrefix();
    try {
      var exited =
          run(
              linuxX8664(),
              "--sudo",
              "--prefix",
              prefix.toString(),
              "--dry-run",
              "--version",
              VERSION);

      assertThat(exited.status()).as(exited.err()).isZero();
      assertThat(exited.out())
          .contains("to " + prefix.resolve("bin/memory") + " with sudo")
          .doesNotContain("/usr/local/bin");
    } finally {
      unlock(prefix);
    }
  }

  // ------------------------------------------------------------------ a clean ubuntu container

  /**
   * The issue's container test: install.sh in a clean {@code ubuntu:latest} (whose {@code /bin/sh}
   * is dash, with no curl or wget), installing from the release mounted as a directory ({@code
   * file://}) into {@code ~/.local/bin}, then {@code memory --version}. Skipped where no Docker
   * daemon answers; CI's ubuntu runner has one.
   */
  @Test
  void installsInACleanUbuntuContainer() throws Exception {
    assumeTrue(dockerAnswers(), "no Docker daemon");
    goodRelease();
    // The container runs on the daemon's architecture, which may be either.
    var arm = "memory-" + VERSION + "-linux-aarch64";
    asset(arm, FAKE_CLI);
    asset(
        "checksums.txt",
        sha256(FAKE_CLI) + "  " + ARTIFACT + "\n" + sha256(FAKE_CLI) + "  " + arm + "\n");

    var command =
        List.of(
            "docker",
            "run",
            "--rm",
            "-v",
            release + ":/release:ro",
            "-v",
            script() + ":/install.sh:ro",
            "-e",
            "MEMORY_INSTALL_BASE_URL=file:///release",
            "ubuntu:latest",
            "sh",
            "-c",
            "sh /install.sh --version " + VERSION + " && \"$HOME/.local/bin/memory\" --version");
    var out = work.resolve("docker.out");
    var process =
        new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(out.toFile()).start();
    assertThat(process.waitFor(10, TimeUnit.MINUTES)).as("docker run finished").isTrue();
    var output = Files.readString(out);

    assertThat(process.exitValue()).as(output).isZero();
    assertThat(output).contains("Installed memory " + VERSION + " to /root/.local/bin/memory");
    assertThat(output.lines().filter(line -> line.equals("memory 9.9.9-test")).count())
        .as(output)
        .isEqualTo(2);
  }

  private static boolean dockerAnswers() {
    try {
      var process =
          new ProcessBuilder("docker", "info")
              .redirectOutput(ProcessBuilder.Redirect.DISCARD)
              .redirectError(ProcessBuilder.Redirect.DISCARD)
              .start();
      return process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0;
    } catch (IOException | InterruptedException unavailable) {
      return false;
    }
  }
}
