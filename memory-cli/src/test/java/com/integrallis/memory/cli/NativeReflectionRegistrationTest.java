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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Every class of ours that picocli instantiates by reflection for an option or a positional (a
 * converter, a preprocessor, completion candidates) is registered for the native image, in the
 * metadata picocli's annotation processor generates or in our own reachability metadata. The
 * processor does not register a {@code preprocessor}, and the native binary failed at startup with
 * {@code NoSuchMethodException: RetrievalOptions$RerankPreprocessor.<init>()} while every JVM test
 * passed (review of #626). This walks the parser itself, so a new one is checked without a list.
 */
class NativeReflectionRegistrationTest {

  private static final String GENERATED =
      "META-INF/native-image/picocli-generated/com.integrallis/memory-cli/reflect-config.json";
  private static final String OURS =
      "META-INF/native-image/com.integrallis/memory-cli/reachability-metadata.json";

  @TempDir Path home;

  @Test
  void everyReflectivelyCreatedClassOfOursIsRegisteredForTheNativeImage() throws IOException {
    var env =
        new CliEnvironment(
            Map.of("MEMORY_HOME", home.toString()),
            home,
            "jordan",
            new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
            new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
            CliRun.STUB_EMBEDDER);
    var created = new TreeSet<String>();
    var commands = new ArrayDeque<CommandLine>();
    commands.add(MemoryCli.commandLine(env));
    while (!commands.isEmpty()) {
      var line = commands.poll();
      for (var arg : line.getCommandSpec().args()) {
        if (arg.preprocessor() != null) {
          created.add(arg.preprocessor().getClass().getName());
        }
        if (arg.converters() != null) {
          for (var converter : arg.converters()) {
            created.add(converter.getClass().getName());
          }
        }
        if (arg.completionCandidates() != null) {
          created.add(arg.completionCandidates().getClass().getName());
        }
      }
      commands.addAll(line.getSubcommands().values());
    }
    created.removeIf(name -> !name.startsWith("com.integrallis.") || name.contains("$$Lambda"));
    assertThat(created).as("the walk reaches the CLI's own classes").isNotEmpty();

    var registered = new TreeSet<String>();
    var json = JsonMapper.builder().build();
    for (var entry : read(json, GENERATED)) {
      registered.add(entry.path("name").asString());
    }
    for (var entry : read(json, OURS).path("reflection")) {
      registered.add(entry.path("type").asString());
    }
    assertThat(registered).as("registered for reflection in the native image").containsAll(created);
  }

  private static JsonNode read(JsonMapper json, String resource) throws IOException {
    try (var in =
        NativeReflectionRegistrationTest.class.getClassLoader().getResourceAsStream(resource)) {
      assertThat(in).as(resource).isNotNull();
      return json.readTree(in);
    }
  }
}
