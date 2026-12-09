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
import java.util.regex.Pattern;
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

  /** The JVM build's asset, which install.sh falls back to without a native image (#509). */
  private static final String JVM_ARCHIVE = "memory-" + VERSION + "-jvm.tar.gz";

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

  private Path asset(String name, byte[] content) throws IOException {
    return Files.write(release.resolve(VERSION).resolve(name), content);
  }

  private static String sha256(String content) throws Exception {
    return sha256(content.getBytes(StandardCharsets.UTF_8));
  }

  private static String sha256(byte[] content) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
  }

  /** The release a good build publishes: the artifact and a checksums.txt listing it. */
  private void goodRelease() throws Exception {
    asset(ARTIFACT, FAKE_CLI);
    asset("checksums.txt", sha256(FAKE_CLI) + "  " + ARTIFACT + "\n");
  }

  /** A directory holding a {@code uname} that reports {@code system} and {@code machine}. */
  private Path unameReporting(String system, String machine) throws IOException {
    var dir =
        Files.createDirectories(
            work.resolve(("uname-" + system + "-" + machine).replaceAll("[^A-Za-z0-9-]", "_")));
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
    // Which Java the JVM fallback finds is part of what is tested; a test that wants one sets it.
    environment.remove("JAVA_HOME");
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
    for (var tool : INSTALL_TOOLS) {
      Files.createSymbolicLink(bin.resolve(tool), onPath(tool));
    }
    Files.copy(linuxX8664().resolve("uname"), bin.resolve("uname"));

    var exited = run(List.of(bin), true, Map.of(), "--version", VERSION);

    assertThat(exited.status()).as(exited.err()).isEqualTo(1);
    assertThat(exited.err()).contains("no SHA-256 tool");
    assertThat(installed()).doesNotExist();
  }

  /** The commands install.sh runs, other than a SHA-256 tool, java and uname. */
  private static final List<String> INSTALL_TOOLS =
      List.of(
          "sh", "curl", "dirname", "id", "mktemp", "rm", "cp", "awk", "tr", "mkdir", "install",
          "grep", "sed", "cat", "head");

  /** A directory holding install.sh's commands, a SHA-256 tool and a linux/x86_64 uname. */
  private Path curatedBin(String name) throws IOException {
    var bin = Files.createDirectories(work.resolve(name));
    for (var tool : INSTALL_TOOLS) {
      Files.createSymbolicLink(bin.resolve(tool), onPath(tool));
    }
    var sha =
        List.of("sha256sum", "shasum").stream().filter(InstallScriptTest::isOnPath).findFirst();
    assertThat(sha).as("a SHA-256 tool on PATH").isPresent();
    Files.createSymbolicLink(bin.resolve(sha.get()), onPath(sha.get()));
    Files.copy(linuxX8664().resolve("uname"), bin.resolve("uname"));
    return bin;
  }

  private static boolean isOnPath(String tool) {
    for (var dir : System.getenv("PATH").split(File.pathSeparator)) {
      if (Files.isExecutable(Path.of(dir, tool))) {
        return true;
      }
    }
    return false;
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

  // ------------------------------------------------------------------ the JVM build (#509)

  /** The real installDist archive this build makes (memory-cli's distTar). */
  private static byte[] jvmArchive() throws IOException {
    var archive = System.getProperty("memory.cli.jvmArchive");
    assertThat(archive).as("memory.cli.jvmArchive is set by the build").isNotNull();
    return Files.readAllBytes(Path.of(archive));
  }

  /** The Java feature version the build's toolchain targets, read from the root build file. */
  private static int toolchainJavaVersion() throws IOException {
    var build = Files.readString(Path.of(System.getProperty("memory.root.build")));
    var versions =
        Pattern.compile("JavaLanguageVersion\\.of\\((\\d+)\\)")
            .matcher(build)
            .results()
            .map(found -> Integer.parseInt(found.group(1)))
            .distinct()
            .toList();
    assertThat(versions).as("one toolchain version in the root build").hasSize(1);
    return versions.getFirst();
  }

  /** A release with no native image for the platform: only the JVM archive and its checksum. */
  private void jvmOnlyRelease() throws Exception {
    var archive = jvmArchive();
    asset(JVM_ARCHIVE, archive);
    asset("checksums.txt", sha256(archive) + "  " + JVM_ARCHIVE + "\n");
  }

  private static Path javaRunningTheseTests() {
    return Path.of(System.getProperty("java.home"), "bin", "java");
  }

  /**
   * A directory whose {@code java} records its arguments in {@code log}, then runs the real one.
   */
  private Path recordingJava(Path log) throws IOException {
    var dir = Files.createDirectories(work.resolve("recording-java"));
    var java = dir.resolve("java");
    Files.writeString(
        java,
        "#!/bin/sh\nprintf '%s\\n' \"$@\" >> '"
            + log
            + "'\nexec '"
            + javaRunningTheseTests()
            + "' \"$@\"\n");
    Files.setPosixFilePermissions(java, PosixFilePermissions.fromString("rwxr-xr-x"));
    return dir;
  }

  /** A directory whose {@code java -version} reports {@code version}, as an older JDK does. */
  private Path javaReporting(String version) throws IOException {
    var dir = Files.createDirectories(work.resolve("java-" + version));
    var java = dir.resolve("java");
    Files.writeString(
        java,
        "#!/bin/sh\necho 'openjdk version \""
            + version
            + "\" 2024-10-15' >&2\necho 'OpenJDK Runtime Environment' >&2\n");
    Files.setPosixFilePermissions(java, PosixFilePermissions.fromString("rwxr-xr-x"));
    return dir;
  }

  @Test
  void withoutANativeImageAndWithJavaInstallsTheJvmBuildBehindAWrapperPassingTheLauncherFlags()
      throws Exception {
    jvmOnlyRelease();
    var log = work.resolve("java-args.log");
    var java = recordingJava(log);

    var exited = run(List.of(linuxX8664(), java), false, Map.of(), "--version", VERSION);

    assertThat(exited.status()).as(exited.err()).isZero();
    assertThat(exited.err()).contains("No native image memory-" + VERSION + "-linux-x86_64");
    assertThat(exited.out()).contains("Installed memory " + VERSION);
    assertThat(installed()).isRegularFile().isExecutable();
    assertThat(home.resolve(".local/lib/memory-cli/bin/memory")).isRegularFile().isExecutable();

    // The installed command runs on the JVM, from the jar (a version, not "dev")...
    Files.deleteIfExists(log);
    var builder = new ProcessBuilder(installed().toString(), "--version");
    builder.environment().remove("JAVA_HOME");
    builder.environment().put("PATH", java + File.pathSeparator + System.getenv("PATH"));
    var version = builder.redirectError(ProcessBuilder.Redirect.DISCARD).start();
    assertThat(version.waitFor(2, TimeUnit.MINUTES)).isTrue();
    var printed = new String(version.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertThat(version.exitValue()).as(printed).isZero();
    assertThat(printed).startsWith("memory ").doesNotContain("memory dev");
    // ...with every launcher JVM flag the build declares (memory-cli's launcherJvmArgs).
    var flags = System.getProperty("memory.cli.jvmArgs", "").split(" ");
    assertThat(flags).isNotEmpty();
    assertThat(Files.readAllLines(log)).contains(flags);
  }

  @Test
  void withoutANativeImageOrJavaExitsTwoSayingWhichJavaToInstall() throws Exception {
    jvmOnlyRelease();
    // PATH holds what install.sh needs, and no java.
    var bin = curatedBin("no-java-bin");

    var exited = run(List.of(bin), true, Map.of(), "--version", VERSION);

    assertThat(exited.status()).as(exited.err()).isEqualTo(2);
    assertThat(exited.err())
        .contains("no native image for linux/x86_64")
        .contains("no java found")
        .contains("Install a JDK " + toolchainJavaVersion() + " or later");
    assertThat(installed()).doesNotExist();
    assertThat(home.resolve(".local/lib")).doesNotExist();
  }

  @Test
  void withoutANativeImageAnOlderJavaExitsTwoNamingTheVersionFound() throws Exception {
    jvmOnlyRelease();

    var exited =
        run(List.of(linuxX8664(), javaReporting("21.0.5")), false, Map.of(), "--version", VERSION);

    assertThat(exited.status()).as(exited.err()).isEqualTo(2);
    assertThat(exited.err())
        .contains("found Java 21.0.5")
        .contains("Install a JDK " + toolchainJavaVersion() + " or later");
    assertThat(installed()).doesNotExist();
  }

  @Test
  void theJavaHomeTheLauncherWouldUseIsTheOneChecked() throws Exception {
    // The installed launcher runs JAVA_HOME's java when it is set, so that is the one checked, even
    // with a suitable java on PATH. "1.8.0_392" is the old version scheme: feature version 8.
    jvmOnlyRelease();
    var oldHome = Files.createDirectories(work.resolve("old-jdk"));
    Files.move(javaReporting("1.8.0_392"), oldHome.resolve("bin"));
    var onPath = javaRunningTheseTests().getParent();

    var exited =
        run(
            List.of(linuxX8664(), onPath),
            false,
            Map.of("JAVA_HOME", oldHome.toString()),
            "--version",
            VERSION);

    assertThat(exited.status()).as(exited.err()).isEqualTo(2);
    assertThat(exited.err()).contains("found Java 1.8.0_392");
    assertThat(installed()).doesNotExist();
  }

  @Test
  void aNativeImageIsPreferredOverTheJvmBuildEvenWithJava() throws Exception {
    var archive = jvmArchive();
    asset(ARTIFACT, FAKE_CLI);
    asset(JVM_ARCHIVE, archive);
    asset(
        "checksums.txt",
        sha256(FAKE_CLI) + "  " + ARTIFACT + "\n" + sha256(archive) + "  " + JVM_ARCHIVE + "\n");

    var exited =
        run(
            List.of(linuxX8664(), javaRunningTheseTests().getParent()),
            false,
            Map.of(),
            "--version",
            VERSION);

    assertThat(exited.status()).as(exited.err()).isZero();
    assertThat(exited.out()).contains("memory 9.9.9-test");
    assertThat(exited.err()).doesNotContain("No native image");
    assertThat(home.resolve(".local/lib")).doesNotExist();
  }

  // ------------------------------------------------------------------ platforms without an image

  // #509 (owner decision 2026-12-08): a platform with no native image (Intel macOS, which no
  // GraalVM 25 release builds, or an architecture no cell builds) is not refused up front; it takes
  // the JVM build when Java is installed and exits 2 naming the JDK otherwise.

  @Test
  void anIntelMacWithJavaInstallsTheJvmBuild() throws Exception {
    jvmOnlyRelease();

    var exited =
        run(
            List.of(unameReporting("Darwin", "x86_64"), javaRunningTheseTests().getParent()),
            false,
            Map.of(),
            "--version",
            VERSION);

    assertThat(exited.status()).as(exited.err()).isZero();
    assertThat(exited.err()).contains("No native image memory-" + VERSION + "-darwin-x86_64");
    assertThat(exited.out()).contains("Installed the JVM build");
    assertThat(home.resolve(".local/lib/memory-cli/bin/memory")).isRegularFile();
  }

  @Test
  void anIntelMacWithoutASuitableJavaExitsTwoNamingTheJdk() throws Exception {
    jvmOnlyRelease();

    var exited =
        run(
            List.of(unameReporting("Darwin", "x86_64"), javaReporting("21.0.5")),
            false,
            Map.of(),
            "--version",
            VERSION);

    assertThat(exited.status()).as(exited.err()).isEqualTo(2);
    assertThat(exited.err())
        .contains("no native image for darwin/x86_64")
        .contains("Install a JDK " + toolchainJavaVersion() + " or later");
    assertThat(home.resolve(".local")).doesNotExist();
  }

  @Test
  void anArchitectureNoCellBuildsReachesTheJavaCheck() throws Exception {
    jvmOnlyRelease();

    var exited =
        run(
            List.of(unameReporting("Linux", "riscv64"), javaReporting("21.0.5")),
            false,
            Map.of(),
            "--version",
            VERSION);

    assertThat(exited.status()).as(exited.err()).isEqualTo(2);
    assertThat(exited.err())
        .contains("No native image memory-" + VERSION + "-linux-riscv64")
        .contains("Install a JDK " + toolchainJavaVersion() + " or later");
    assertThat(home.resolve(".local")).doesNotExist();
  }

  @Test
  void anOsNoCellBuildsReachesTheJavaCheck() throws Exception {
    jvmOnlyRelease();

    var exited =
        run(
            List.of(unameReporting("SunOS", "x86_64"), javaReporting("21.0.5")),
            false,
            Map.of(),
            "--version",
            VERSION);

    assertThat(exited.status()).as(exited.err()).isEqualTo(2);
    assertThat(exited.err())
        .contains("no native image for sunos/x86_64")
        .contains("Install a JDK " + toolchainJavaVersion() + " or later");
    assertThat(home.resolve(".local")).doesNotExist();
  }

  // ------------------------------------------------------------------ reinstalling and switching

  /**
   * A JVM archive laid out as the real one ({@code memory-cli/bin/memory}, and a lib directory)
   * whose launcher prints {@code banner}, so which install answers is visible.
   */
  private byte[] jvmArchivePrinting(String banner) throws Exception {
    var root = Files.createDirectories(work.resolve("archive-" + System.nanoTime()));
    var bin = Files.createDirectories(root.resolve("memory-cli/bin"));
    Files.createDirectories(root.resolve("memory-cli/lib"));
    Files.writeString(root.resolve("memory-cli/lib/" + banner.replace(' ', '-') + ".jar"), banner);
    var launcher = bin.resolve("memory");
    Files.writeString(launcher, "#!/bin/sh\necho \"" + banner + "\"\n");
    Files.setPosixFilePermissions(launcher, PosixFilePermissions.fromString("rwxr-xr-x"));
    var archive = work.resolve("archive-" + System.nanoTime() + ".tar.gz");
    var tar =
        new ProcessBuilder("tar", "-czf", archive.toString(), "memory-cli")
            .directory(root.toFile())
            .redirectErrorStream(true)
            .start();
    assertThat(tar.waitFor(1, TimeUnit.MINUTES)).isTrue();
    assertThat(tar.exitValue()).isZero();
    return Files.readAllBytes(archive);
  }

  /** Publishes {@code assets} as release {@code version}, with a checksums.txt listing each. */
  private void release(String version, Map<String, byte[]> assets) throws Exception {
    var dir = Files.createDirectories(release.resolve(version));
    var checksums = new StringBuilder();
    for (var entry : assets.entrySet()) {
      Files.write(dir.resolve(entry.getKey()), entry.getValue());
      checksums.append(sha256(entry.getValue())).append("  ").append(entry.getKey()).append('\n');
    }
    Files.writeString(dir.resolve("checksums.txt"), checksums.toString());
  }

  private Exited install(Path uname, String version, String... more) throws Exception {
    var args = new ArrayList<>(List.of("--version", version));
    args.addAll(List.of(more));
    return run(
        List.of(uname, javaRunningTheseTests().getParent()),
        false,
        Map.of(),
        args.toArray(String[]::new));
  }

  private static String runs(Path command) throws Exception {
    var process = new ProcessBuilder(command.toString(), "--version").start();
    assertThat(process.waitFor(1, TimeUnit.MINUTES)).isTrue();
    return new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
  }

  @Test
  void aSecondJvmInstallReplacesTheFirst() throws Exception {
    release("v1", Map.of("memory-v1-jvm.tar.gz", jvmArchivePrinting("memory one")));
    release("v2", Map.of("memory-v2-jvm.tar.gz", jvmArchivePrinting("memory two")));

    var first = install(linuxX8664(), "v1");
    assertThat(first.status()).as(first.err()).isZero();
    assertThat(runs(installed())).isEqualTo("memory one");

    var second = install(linuxX8664(), "v2");

    assertThat(second.status()).as(second.err()).isZero();
    assertThat(runs(installed())).isEqualTo("memory two");
    // The old tree is gone, not nested under the new one, and no staging directory is left.
    var lib = home.resolve(".local/lib");
    try (var entries = Files.list(lib)) {
      assertThat(entries.map(entry -> entry.getFileName().toString()))
          .containsExactly("memory-cli");
    }
    try (var entries = Files.list(lib.resolve("memory-cli/lib"))) {
      assertThat(entries.map(entry -> entry.getFileName().toString()))
          .containsExactly("memory-two.jar");
    }
  }

  @Test
  void aPrefixWithASpaceAndAQuoteInstallsAWrapperThatRuns() throws Exception {
    release("v1", Map.of("memory-v1-jvm.tar.gz", jvmArchivePrinting("memory one")));
    var prefix = home.resolve("my apps/o'brien");

    var exited = install(linuxX8664(), "v1", "--prefix", prefix.toString());

    assertThat(exited.status()).as(exited.err()).isZero();
    assertThat(runs(prefix.resolve("bin/memory"))).isEqualTo("memory one");
  }

  @Test
  void aNativeInstallAfterAJvmInstallRemovesTheJvmBuild() throws Exception {
    release("v1", Map.of("memory-v1-jvm.tar.gz", jvmArchivePrinting("memory one")));
    release(
        "v2",
        Map.of(
            "memory-v2-linux-x86_64",
            FAKE_CLI.getBytes(StandardCharsets.UTF_8),
            "memory-v2-jvm.tar.gz",
            jvmArchivePrinting("memory two")));

    assertThat(install(linuxX8664(), "v1").status()).isZero();
    var exited = install(linuxX8664(), "v2");

    assertThat(exited.status()).as(exited.err()).isZero();
    assertThat(runs(installed())).isEqualTo("memory 9.9.9-test");
    assertThat(home.resolve(".local/lib/memory-cli")).doesNotExist();
  }

  /** A directory tree standing in for an installed JVM build whose launcher prints banner. */
  private static void jvmTreePrinting(Path dir, String banner) throws IOException {
    var launcher = Files.createDirectories(dir.resolve("bin")).resolve("memory");
    Files.writeString(launcher, "#!/bin/sh\necho \"" + banner + "\"\n");
    Files.setPosixFilePermissions(launcher, PosixFilePermissions.fromString("rwxr-xr-x"));
    Files.createDirectories(dir.resolve("lib"));
    Files.writeString(dir.resolve("lib/" + banner.replace(' ', '-') + ".jar"), banner);
  }

  private static List<String> names(Path dir) throws IOException {
    try (var entries = Files.list(dir)) {
      return entries.map(entry -> entry.getFileName().toString()).sorted().toList();
    }
  }

  @Test
  void leftoverStagingDirectoriesAreClearedBeforeTheUpgrade() throws Exception {
    // A run killed after staging leaves memory-cli.new and memory-cli.old beside a working install;
    // the next upgrade clears both rather than copying into them.
    release("v1", Map.of("memory-v1-jvm.tar.gz", jvmArchivePrinting("memory one")));
    release("v2", Map.of("memory-v2-jvm.tar.gz", jvmArchivePrinting("memory two")));
    assertThat(install(linuxX8664(), "v1").status()).isZero();
    var lib = home.resolve(".local/lib");
    jvmTreePrinting(lib.resolve("memory-cli.new/memory-cli"), "memory stale new");
    jvmTreePrinting(lib.resolve("memory-cli.old"), "memory stale old");

    var exited = install(linuxX8664(), "v2");

    assertThat(exited.status()).as(exited.err()).isZero();
    assertThat(runs(installed())).isEqualTo("memory two");
    assertThat(names(lib)).containsExactly("memory-cli");
    assertThat(names(lib.resolve("memory-cli/lib"))).containsExactly("memory-two.jar");
  }

  @Test
  void anInterruptedUpgradeIsRestoredByTheNextRunEvenOneThatFails() throws Exception {
    // Killed between moving the old tree aside and renaming the new one in: memory-cli is gone and
    // memory-cli.old holds the working build. The next run puts it back before anything else, so
    // even a run that then fails verification leaves a command that runs.
    release("v1", Map.of("memory-v1-jvm.tar.gz", jvmArchivePrinting("memory one")));
    assertThat(install(linuxX8664(), "v1").status()).isZero();
    var lib = home.resolve(".local/lib");
    Files.move(lib.resolve("memory-cli"), lib.resolve("memory-cli.old"));
    var bad = Files.createDirectories(release.resolve("v2"));
    Files.writeString(bad.resolve("memory-v2-jvm.tar.gz"), "not the archive");
    Files.writeString(
        bad.resolve("checksums.txt"), sha256("another build") + "  memory-v2-jvm.tar.gz\n");

    var exited = install(linuxX8664(), "v2");

    assertThat(exited.status()).as(exited.err()).isEqualTo(1);
    assertThat(names(lib)).containsExactly("memory-cli");
    assertThat(runs(installed())).isEqualTo("memory one");
  }

  @Test
  void aRenameThatFailsPutsTheEarlierBuildBack() throws Exception {
    // The rename of memory-cli.new into place fails (an mv that refuses that one source): the old
    // tree goes back, the command still runs the earlier build, and the install exits 3.
    release("v1", Map.of("memory-v1-jvm.tar.gz", jvmArchivePrinting("memory one")));
    release("v2", Map.of("memory-v2-jvm.tar.gz", jvmArchivePrinting("memory two")));
    assertThat(install(linuxX8664(), "v1").status()).isZero();
    var shim = Files.createDirectories(work.resolve("failing-mv"));
    Files.writeString(
        shim.resolve("mv"),
        "#!/bin/sh\ncase \"$1\" in *.new) echo 'mv: refused' >&2; exit 1 ;; esac\nexec '"
            + onPath("mv")
            + "' \"$@\"\n");
    Files.setPosixFilePermissions(shim.resolve("mv"), PosixFilePermissions.fromString("rwxr-xr-x"));

    var exited =
        run(
            List.of(linuxX8664(), shim, javaRunningTheseTests().getParent()),
            false,
            Map.of(),
            "--version",
            "v2");

    assertThat(exited.status()).as(exited.err()).isEqualTo(3);
    assertThat(runs(installed())).isEqualTo("memory one");
    assertThat(home.resolve(".local/lib/memory-cli/lib/memory-one.jar")).isRegularFile();
    assertThat(home.resolve(".local/lib/memory-cli.old")).doesNotExist();
  }

  @Test
  void unameValuesAreReducedToSafeAssetNameParts() throws Exception {
    // A uname with a slash, a hyphen, a space and capitals becomes lower-case a-z0-9_ only, so the
    // asset name stays one well-formed path segment.
    jvmOnlyRelease();

    var exited =
        run(
            List.of(unameReporting("'My OS/2-x'", "'risc v/64-x'"), javaReporting("21.0.5")),
            false,
            Map.of(),
            "--version",
            VERSION);

    assertThat(exited.status()).as(exited.err()).isEqualTo(2);
    assertThat(exited.err())
        .contains("No native image memory-" + VERSION + "-myos2x-riscv64x in")
        .contains("no native image for myos2x/riscv64x");
  }

  @Test
  void onWindowsSwitchingBuildsLeavesOneMemoryCommand() throws Exception {
    // Under MSYS the native image is memory.exe and the JVM wrapper is memory; a switch either way
    // removes the other, so the shell never finds a stale one first.
    var msys = unameReporting("MINGW64_NT-10.0", "x86_64");
    release("v1", Map.of("memory-v1-jvm.tar.gz", jvmArchivePrinting("memory one")));
    release(
        "v2", Map.of("memory-v2-windows-x86_64.exe", FAKE_CLI.getBytes(StandardCharsets.UTF_8)));
    release("v3", Map.of("memory-v3-jvm.tar.gz", jvmArchivePrinting("memory three")));
    var bin = home.resolve(".local/bin");

    assertThat(install(msys, "v1").status()).isZero();
    assertThat(bin.resolve("memory")).isRegularFile();

    var exited = install(msys, "v2");
    assertThat(exited.status()).as(exited.err()).isZero();
    assertThat(bin.resolve("memory.exe")).isRegularFile();
    assertThat(bin.resolve("memory")).doesNotExist();
    assertThat(home.resolve(".local/lib/memory-cli")).doesNotExist();

    exited = install(msys, "v3");
    assertThat(exited.status()).as(exited.err()).isZero();
    assertThat(bin.resolve("memory.exe")).doesNotExist();
    assertThat(runs(bin.resolve("memory"))).isEqualTo("memory three");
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
