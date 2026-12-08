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

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

/**
 * #509, #183: what native-image.yml's {@code release-assets} job publishes is what install.sh
 * downloads, on every platform install.sh accepts.
 *
 * <p>Nothing here restates an asset name. The test reads the build matrix and the upload steps from
 * the workflow, lays out what the build cells upload (a stand-in script for each native image, the
 * real JVM archive), runs the release-assets naming step itself with bash, and then runs install.sh
 * against its output for every OS and architecture install.sh's own {@code case} arms accept. A
 * platform without a native image in the matrix, an asset name the two spell differently, or an
 * asset missing from {@code checksums.txt} fails the install it would fail for a user.
 */
class ReleaseAssetsTest {

  private static final String TAG = "v9.9.9-test";

  private static final String FAKE_CLI = "#!/bin/sh\necho \"memory 9.9.9-test\"\n";

  @TempDir Path work;

  private JsonNode workflow;

  @BeforeEach
  void readWorkflow() throws IOException {
    workflow =
        YAMLMapper.builder()
            .build()
            .readTree(Files.readString(Path.of(System.getProperty("memory.native.workflow"))));
  }

  private record Cell(String label, String exe) {}

  private List<Cell> matrix() {
    var cells = new ArrayList<Cell>();
    for (var cell : workflow.at("/jobs/build/strategy/matrix/include")) {
      cells.add(new Cell(cell.path("label").asString(), cell.path("exe").asString("")));
    }
    assertThat(cells).as("the build matrix").isNotEmpty();
    return cells;
  }

  private JsonNode step(String job, String name) {
    for (var step : workflow.at("/jobs/" + job + "/steps")) {
      if (name.equals(step.path("name").asString(""))) {
        return step;
      }
    }
    throw new AssertionError("no step '" + name + "' in job " + job);
  }

  private List<JsonNode> uploads() {
    var uploads = new ArrayList<JsonNode>();
    for (var step : workflow.at("/jobs/build/steps")) {
      if (step.path("uses").asString("").startsWith("actions/upload-artifact@")) {
        uploads.add(step);
      }
    }
    return uploads;
  }

  private record Ran(int status, String out, String err) {}

  private Ran run(List<String> command, Path dir, Map<String, String> env) throws Exception {
    var builder = new ProcessBuilder(command).directory(dir.toFile());
    builder.environment().remove("JAVA_HOME");
    builder.environment().putAll(env);
    var out = work.resolve("out-" + System.nanoTime());
    var err = work.resolve("err-" + System.nanoTime());
    var process = builder.redirectOutput(out.toFile()).redirectError(err.toFile()).start();
    assertThat(process.waitFor(2, TimeUnit.MINUTES)).as(String.join(" ", command)).isTrue();
    return new Ran(process.exitValue(), Files.readString(out), Files.readString(err));
  }

  /**
   * Lays out {@code built/} as actions/download-artifact writes it (one directory per artifact),
   * runs the release-assets naming step in its parent, and returns the {@code assets} directory.
   */
  private Path publishedAssets() throws Exception {
    var root = Files.createDirectories(work.resolve("release-job"));
    var built =
        root.resolve(
            step("release-assets", "download the build artifacts").at("/with/path").asString());
    var jvmArchive = Path.of(System.getProperty("memory.cli.jvmArchive"));
    var repository = Path.of(System.getProperty("memory.root.build")).getParent();
    for (var upload : uploads()) {
      var name = upload.at("/with/name").asString();
      var path = upload.at("/with/path").asString();
      if (name.contains("${{ matrix.label }}")) {
        // The native image cells upload nativeCompile's directory: the image is memory<exe>.
        assertThat(path).isEqualTo("memory-cli/build/native/nativeCompile/*");
        for (var cell : matrix()) {
          var dir =
              Files.createDirectories(
                  built.resolve(name.replace("${{ matrix.label }}", cell.label())));
          Files.writeString(dir.resolve("memory" + cell.exe()), FAKE_CLI);
        }
      } else {
        // The JVM archive: the workflow uploads the very file memory-cli's distTar writes.
        assertThat(repository.resolve(path)).isEqualTo(jvmArchive);
        var dir = Files.createDirectories(built.resolve(name));
        Files.copy(jvmArchive, dir.resolve(jvmArchive.getFileName()));
      }
    }
    var script = step("release-assets", "name the assets and write checksums.txt").at("/run");
    var env = new LinkedHashMap<String, String>();
    env.put("TAG", TAG);
    env.put("PATH", sha256sumOnPath() + File.pathSeparator + System.getenv("PATH"));
    var ran = run(List.of("bash", "-c", script.asString()), root, env);
    assertThat(ran.status()).as(ran.out() + ran.err()).isZero();
    return root.resolve("assets");
  }

  /** release-assets runs on ubuntu, which has sha256sum; a directory supplying it where absent. */
  private Path sha256sumOnPath() throws IOException {
    var dir = Files.createDirectories(work.resolve("sha256sum"));
    for (var entry : System.getenv("PATH").split(File.pathSeparator)) {
      if (Files.isExecutable(Path.of(entry, "sha256sum"))) {
        return dir;
      }
    }
    var shim = dir.resolve("sha256sum");
    Files.writeString(shim, "#!/bin/sh\nexec shasum -a 256 \"$@\"\n");
    Files.setPosixFilePermissions(shim, PosixFilePermissions.fromString("rwxr-xr-x"));
    return dir;
  }

  /** Every {@code uname} value an arm of install.sh's {@code case "$VAR" in} block matches. */
  private static List<String> armValues(String script, String variable) {
    var start = script.indexOf("case \"$" + variable + "\" in");
    assertThat(start).as("install.sh's case on $" + variable).isNotNegative();
    var block = script.substring(start, script.indexOf("esac", start));
    var values = new ArrayList<String>();
    var arm = Pattern.compile("(?m)^\\s*([A-Za-z0-9_*|]+)\\)\\s*[A-Z]+=\"");
    arm.matcher(block)
        .results()
        .forEach(
            found -> {
              for (var pattern : found.group(1).split("\\|")) {
                var value = pattern.replace("*", "");
                if (!value.isEmpty()) { // the catch-all arm: probed with UNLISTED_* instead
                  values.add(value);
                }
              }
            });
    assertThat(values).as("the values install.sh's $" + variable + " arms match").isNotEmpty();
    return values;
  }

  private Ran install(Path release, String system, String machine, Path extraPath)
      throws Exception {
    var uname = Files.createDirectories(work.resolve("uname-" + system + "-" + machine));
    var script = uname.resolve("uname");
    Files.writeString(
        script,
        "#!/bin/sh\ncase \"$1\" in\n  -m) echo "
            + machine
            + " ;;\n  *) echo "
            + system
            + " ;;\nesac\n");
    Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"));
    var home =
        Files.createDirectories(work.resolve("home-" + system + "-" + machine + System.nanoTime()));
    var path = new ArrayList<String>();
    path.add(uname.toString());
    if (extraPath != null) {
      path.add(extraPath.toString());
    }
    path.add(System.getenv("PATH"));
    var env = new LinkedHashMap<String, String>();
    env.put("HOME", home.toString());
    env.put("PATH", String.join(File.pathSeparator, path));
    env.put("MEMORY_INSTALL_BASE_URL", release.toUri().toString());
    return run(
        List.of("/bin/sh", System.getProperty("memory.install.script"), "--version", TAG),
        work,
        env);
  }

  /** A directory whose {@code java -version} reports Java 21. */
  private Path oldJava() throws IOException {
    var dir = Files.createDirectories(work.resolve("java-21"));
    var java = dir.resolve("java");
    Files.writeString(java, "#!/bin/sh\necho 'openjdk version \"21.0.5\" 2024-10-15' >&2\n");
    Files.setPosixFilePermissions(java, PosixFilePermissions.fromString("rwxr-xr-x"));
    return dir;
  }

  /** The published assets as a release directory install.sh reads over file://. */
  private Path releaseOf(Path assets) throws IOException {
    var release = Files.createDirectories(work.resolve("release"));
    Files.move(assets, release.resolve(TAG));
    return release;
  }

  /**
   * Platforms install.sh's named arms produce that have no native image in the matrix, so they
   * install the JVM build. An entry that gains a matrix cell fails this test until it is removed,
   * and a new gap fails it until it is listed, so none appears unnoticed. darwin-x86_64: no GraalVM
   * 25 release builds Intel macOS (owner decision 2026-12-08: it takes the JVM build).
   * windows-aarch64: no Oracle GraalVM or GraalVM Community release for JDK 25 ships windows
   * aarch64, so no cell can build it.
   */
  private static final Set<String> WITHOUT_NATIVE_IMAGE =
      Set.of("darwin-x86_64", "windows-aarch64");

  /** uname values outside every named arm: they must reach the JVM build too, not a refusal. */
  private static final String UNLISTED_SYSTEM = "SunOS";

  private static final String UNLISTED_MACHINE = "riscv64";

  @Test
  void everyPlatformInstallsItsPublishedNativeImageOrReachesTheJavaCheck() throws Exception {
    var release = releaseOf(publishedAssets());
    var script = Files.readString(Path.of(System.getProperty("memory.install.script")));
    var labels = matrix().stream().map(Cell::label).toList();
    assertThat(labels)
        .as("WITHOUT_NATIVE_IMAGE only shrinks")
        .doesNotContainAnyElementsOf(WITHOUT_NATIVE_IMAGE);
    var missing =
        Pattern.compile(
            "No native image memory-" + Pattern.quote(TAG) + "-([a-z0-9_]+-[a-z0-9_]+)");
    // A java too old for the JVM build: a platform without a native image then stops at the Java
    // check (exit 2) instead of unpacking and starting the JVM build, which the next test covers.
    var java = oldJava();

    var native_ = new TreeSet<String>();
    var jvm = new TreeSet<String>();
    var systems = new ArrayList<>(armValues(script, "SYSTEM"));
    systems.add(UNLISTED_SYSTEM);
    var machines = new ArrayList<>(armValues(script, "MACHINE"));
    machines.add(UNLISTED_MACHINE);
    for (var system : systems) {
      for (var machine : machines) {
        var platform = system + "/" + machine;
        var ran = install(release, system, machine, java);
        // No platform is refused up front: each installs a native image or reaches the Java check.
        var gap = missing.matcher(ran.err());
        if (gap.find()) {
          assertThat(ran.status()).as(platform + ": " + ran.err()).isEqualTo(2);
          assertThat(ran.err()).as(platform).contains("Install a JDK");
          if (!system.equals(UNLISTED_SYSTEM) && !machine.equals(UNLISTED_MACHINE)) {
            assertThat(WITHOUT_NATIVE_IMAGE)
                .as(platform + " has no native image")
                .contains(gap.group(1));
            jvm.add(gap.group(1));
          }
        } else {
          assertThat(ran.status()).as(platform + ": " + ran.err()).isZero();
          assertThat(ran.out()).as(platform).contains("memory 9.9.9-test");
          native_.add(platform);
        }
      }
    }
    // #183: linux-aarch64 is one of them.
    assertThat(native_).contains("Linux/aarch64", "Linux/x86_64", "Darwin/arm64", "MINGW/x86_64");
    assertThat(jvm).as("every listed gap is still reachable").isEqualTo(WITHOUT_NATIVE_IMAGE);
  }

  @Test
  void theJvmArchiveTheReleasePublishesIsTheOneInstallShFallsBackTo() throws Exception {
    var assets = publishedAssets();
    // A release missing the platform's native image (checksums.txt still lists everything).
    var removed = 0;
    try (var files = Files.list(assets)) {
      for (var file : files.toList()) {
        if (file.getFileName().toString().endsWith("-linux-x86_64")) {
          Files.delete(file);
          removed++;
        }
      }
    }
    assertThat(removed).isEqualTo(1);
    var release = releaseOf(assets);
    var java = Path.of(System.getProperty("java.home"), "bin");

    var ran = install(release, "Linux", "x86_64", java);

    assertThat(ran.status()).as(ran.err()).isZero();
    assertThat(ran.err()).contains("No native image");
    assertThat(ran.out()).contains("Installed memory " + TAG);
  }
}
