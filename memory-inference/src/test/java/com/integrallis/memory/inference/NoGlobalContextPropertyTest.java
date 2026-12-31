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
package com.integrallis.memory.inference;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * models#392: no code in this repository sets or reads the JVM-global pure-Java context property
 * (the key {@code ModelLoadOptions} names). One JVM can hold two local models with different
 * context needs, so a bound is passed per load ({@code ModelLoadOptions.maxContextLength},
 * ModelJars#277). Scans every module's Java sources, main and test, its Gradle build scripts and
 * Spring factories; a file that names the property, or a constant aliasing it, fails here.
 */
class NoGlobalContextPropertyTest {

  // Spelled in two halves so this file does not match itself.
  private static final String LITERAL = "models.purejava." + "maxContextLength";

  // Memory's own former alias for the property, and ModelJars' constant for it.
  private static final List<String> ALIASES =
      List.of("MAX_CONTEXT_" + "PROPERTY", "MAX_CONTEXT_LENGTH_" + "PROPERTY");

  private static final Set<String> SKIPPED_DIRECTORIES =
      Set.of(".git", ".gradle", "build", "node_modules", "benchmark-results", "out");

  @Test
  void noSourceOrBuildScriptSetsOrReadsTheGlobalContextProperty() throws IOException {
    var root = repositoryRoot();
    var offenders = new ArrayList<String>();
    try (Stream<Path> files = walk(root)) {
      files
          .filter(NoGlobalContextPropertyTest::scanned)
          .forEach(
              file -> {
                var text = read(file);
                if (text.contains(LITERAL) || ALIASES.stream().anyMatch(text::contains)) {
                  offenders.add(root.relativize(file).toString());
                }
              });
    }
    // This test itself uses ModelLoadOptions' constant to set the property on purpose: it proves a
    // deployment-wide value does not replace a per-load bound.
    offenders.remove(
        "memory-inference/src/test/java/com/integrallis/memory/inference/"
            + "LocalChatModelContextBoundTest.java");
    assertThat(offenders).as("files naming the global context property").isEmpty();
  }

  private static Stream<Path> walk(Path root) throws IOException {
    return Files.walk(root)
        .filter(
            path -> {
              for (var part : root.relativize(path)) {
                if (SKIPPED_DIRECTORIES.contains(part.toString())) {
                  return false;
                }
              }
              return Files.isRegularFile(path);
            });
  }

  private static boolean scanned(Path file) {
    var name = file.getFileName().toString();
    return name.endsWith(".java") || name.endsWith(".kts") || name.equals("spring.factories");
  }

  private static String read(Path file) {
    try {
      return Files.readString(file);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static Path repositoryRoot() {
    var dir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
    while (dir != null && !Files.isRegularFile(dir.resolve("settings.gradle.kts"))) {
      dir = dir.getParent();
    }
    assertThat(dir).as("repository root above " + System.getProperty("user.dir")).isNotNull();
    return dir;
  }
}
