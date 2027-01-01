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
package com.integrallis.memory.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * A memory-server test that opens real model weights runs in its own JVM, not the shared test JVM
 * that holds every cached Spring context. In the shared one a model's working set fits or not
 * depending on which tests ran before it (LocalModelsContextBoundTest failed with OutOfMemoryError
 * on CI this way). Such a class carries {@code @Tag("real-weights")}, which {@code test} excludes
 * and {@code realWeightsTest} runs one class per JVM with its own heap; {@code check} depends on
 * both. Scans this module's test sources: a class that opens a real model without the tag, or
 * carries the tag without opening one, fails here.
 */
class RealWeightsTestsRunAloneTest {

  /** Every route by which a test in this module opens real weights. */
  private static final Pattern OPENS_REAL_WEIGHTS =
      Pattern.compile(
          "LocalModels\\.modelJars\\(\\)"
              + "|ModelJarsEmbedder\\.open\\("
              + "|PooledEmbedder\\.open\\("
              + "|LocalChatModel\\.open\\("
              + "|ModelJars\\.open[A-Za-z]*\\(");

  /** The annotation on a line of its own, as realWeightsTest's class filter reads it. */
  private static final String TAG = "@Tag(\"real-weights\")";

  @Test
  void everyTestThatOpensRealWeightsIsTaggedToRunInItsOwnJvm() throws IOException {
    var untagged = new ArrayList<String>();
    var taggedWithoutWeights = new ArrayList<String>();
    var root = Path.of("src/test/java");
    try (Stream<Path> files = Files.walk(root)) {
      for (var file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
        if (file.getFileName().toString().equals("RealWeightsTestsRunAloneTest.java")) {
          continue;
        }
        var text = read(file);
        var opens = OPENS_REAL_WEIGHTS.matcher(code(text)).find();
        var tagged = text.lines().anyMatch(line -> line.strip().equals(TAG));
        if (opens && !tagged) {
          untagged.add(root.relativize(file).toString());
        } else if (tagged && !opens) {
          taggedWithoutWeights.add(root.relativize(file).toString());
        }
      }
    }
    assertThat(untagged).as("tests opening real weights in the shared test JVM").isEmpty();
    assertThat(taggedWithoutWeights).as("real-weights tag on a test that opens none").isEmpty();
  }

  /** The source without comments, so a Javadoc that names a route does not count as using it. */
  private static String code(String text) {
    return text.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("//[^\\n]*", "");
  }

  private static String read(Path file) {
    try {
      return Files.readString(file);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Test
  void theGuardSeesEveryRoute() {
    for (var route :
        List.of(
            "LocalModels.modelJars()",
            "ModelJarsEmbedder.open(",
            "PooledEmbedder.open(",
            "LocalChatModel.open(",
            "ModelJars.openRuntime(")) {
      assertThat(OPENS_REAL_WEIGHTS.matcher(route).find()).as(route).isTrue();
    }
    assertThat(OPENS_REAL_WEIGHTS.matcher(code("// LocalModels.modelJars()")).find()).isFalse();
  }
}
