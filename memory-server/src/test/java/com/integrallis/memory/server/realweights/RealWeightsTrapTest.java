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
package com.integrallis.memory.server.realweights;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.integrallis.memory.inference.ModelTokenizer;
import com.integrallis.memory.server.LocalModels;
import com.integrallis.memory.server.MemoryServerConfig;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.UniqueId;
import org.junit.platform.engine.support.descriptor.AbstractTestDescriptor;
import org.junit.platform.launcher.TestIdentifier;

/**
 * The shared {@code test} JVM's weights trap: every route to real weights reaches it, including
 * indirect ones no scan of test sources would list, and {@link RealWeightsTrap} records a test that
 * reaches it however that test then handles the failure.
 */
class RealWeightsTrapTest {

  /** The tokenizer marker on memory-server's runtime classpath (build.gradle.kts). */
  private static final String QWEN3_TOKENIZER =
      "org.modeljars.huggingface:ggml-org.qwen3-0.6b-gguf.q4_0:3.0.0-q4_0.1";

  private static final String QWEN3_0_6B =
      "modeljars:org.modeljars.huggingface:ggml-org.qwen3-0.6b-gguf.q4_0:3.0.0-q4_0.1";

  @BeforeEach
  void inTheSharedJvm() {
    // Only memory-server's Gradle `test` task sets the trap; an IDE run of this class has none.
    assumeTrue(
        System.getProperty(RealWeightsTrap.TRAP_PROPERTY) != null,
        "the weights trap is set only by the Gradle test task");
  }

  @Test
  void theSharedJvmReadsTheWeightsCacheThroughTheTrap() {
    assertThat(RealWeightsTrap.installed()).isTrue();
    var answer = new String[1];
    assertThat(
            RealWeightsTrap.expectingTrap(
                () -> answer[0] = System.getProperty(RealWeightsTrap.CACHE_PROPERTY)))
        .isEqualTo(1);
    assertThat(answer[0]).isEqualTo(System.getProperty(RealWeightsTrap.TRAP_PROPERTY));
    assertThat(Files.exists(Path.of(answer[0]))).isFalse();
  }

  @Test
  void anIndirectEmbedderRouteReachesTheTrap() {
    // The server's own bean method: not a name any scan of test sources would list.
    assertThat(RealWeightsTrap.expectingTrap(() -> new MemoryServerConfig().embedder("minilm", 1)))
        .isPositive();
  }

  @Test
  void aChatModelRouteReachesTheTrap() {
    assertThat(RealWeightsTrap.expectingTrap(() -> LocalModels.modelJars().chat(QWEN3_0_6B, 1024)))
        .isPositive();
  }

  @Test
  void theMarkerPathTokenizerRouteReachesTheTrap() {
    // ModelJarInstaller.install(ModelJar) installs to the descriptor's localPath, not the cache.
    assertThat(RealWeightsTrap.expectingTrap(() -> ModelTokenizer.open(QWEN3_TOKENIZER)))
        .isPositive();
  }

  @Test
  void theServersProjectionTokenizerRouteReachesTheTrap() {
    // memory.server.projection.index-tokenizer (MemoryServerConfig.projectionPolicy).
    assertThat(
            RealWeightsTrap.expectingTrap(
                () -> MemoryServerConfig.projectionPolicy(0, 100, QWEN3_TOKENIZER)))
        .isPositive();
  }

  @Test
  void anExplicitCacheDirectoryRouteReachesTheTrap(@TempDir Path cache) {
    // No modeljars.cache read at all: the descriptor is still resolved from the registry.
    assertThat(
            RealWeightsTrap.expectingTrap(
                () ->
                    org.modeljars.ModelJars.openRuntime(
                        org.modeljars.ModelJar.of(QWEN3_TOKENIZER),
                        org.modeljars.ModelLoadOptions.builder()
                            .cacheDirectory(cache)
                            .offline(true)
                            .build())))
        .isPositive();
  }

  @Test
  void otherReadsOfUserHomeAreUntouched() {
    assertThat(
            RealWeightsTrap.expectingTrap(
                () -> assertThat(System.getProperty("user.home")).isNotEqualTo(trapPath())))
        .isZero();
  }

  @Test
  void replacingTheSystemPropertiesIsReportedAndTheTrapReinstalled(@TempDir Path dir)
      throws Exception {
    var violations = dir.resolve("violations.txt");
    var listener = new RealWeightsTrap(trapPath(), violations.toString());
    var replacer = identifier("[test:replacer]");
    var original = System.getProperties();
    listener.executionStarted(replacer);
    var copy = new java.util.Properties();
    copy.putAll(original);
    System.setProperties(copy);
    try {
      listener.executionFinished(replacer, TestExecutionResult.successful());
      assertThat(RealWeightsTrap.installed()).isTrue();
      assertThat(Files.readAllLines(violations))
          .singleElement()
          .asString()
          .contains("System.setProperties replaced the trapped system properties");
    } finally {
      if (!RealWeightsTrap.installed()) {
        System.setProperties(original);
      }
    }
  }

  private static String trapPath() {
    return System.getProperty(RealWeightsTrap.TRAP_PROPERTY);
  }

  @Test
  void aReadDuringATestIsRecordedAgainstItWhateverTheTestDidWithTheFailure(@TempDir Path dir)
      throws Exception {
    var violations = dir.resolve("violations.txt");
    var listener = new RealWeightsTrap("/trap/cache", violations.toString());
    var reached = identifier("[test:reached]");
    var clean = identifier("[test:clean]");

    listener.executionStarted(reached);
    listener.recordRead("org.modeljars.ModelJarCache.defaultDirectory:42");
    listener.executionFinished(reached, TestExecutionResult.successful());
    listener.executionStarted(clean);
    listener.executionFinished(clean, TestExecutionResult.successful());

    assertThat(Files.readAllLines(violations))
        .singleElement()
        .asString()
        .startsWith("[test:reached] reached real model weights")
        .contains("ModelJarCache.defaultDirectory:42");
    assertThat(listener.readsFor(reached)).isEmpty();
  }

  private static TestIdentifier identifier(String id) {
    return TestIdentifier.from(
        new AbstractTestDescriptor(UniqueId.parse(id), id, null) {
          @Override
          public Type getType() {
            return Type.TEST;
          }
        });
  }
}
