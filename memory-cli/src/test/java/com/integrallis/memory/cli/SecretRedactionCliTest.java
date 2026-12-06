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

import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Secrets are redacted on write through the CLI (#463): {@code memory remember} stores a typed
 * placeholder in place of a pasted key, so {@code memory get} never prints it, and a later process
 * on the same store reads the placeholder too. The key is invented and assembled from pieces.
 */
class SecretRedactionCliTest {

  private static final String KEY = "AKIA" + "QX4M2N7RT5Y3W8ZB";

  @TempDir Path home;

  private CliRun memory(String... args) {
    var all =
        new java.util.ArrayList<String>(
            java.util.List.of("--store", home.resolve("store").toString()));
    all.addAll(java.util.List.of(args));
    return CliRun.in(home, Map.of(), all.toArray(String[]::new));
  }

  @Test
  void aKeyRememberedThroughTheCliIsNeverPrintedBack() {
    var remembered = memory("remember", "The CI uses access key " + KEY + ".", "-o", "json");
    assertThat(remembered.exit()).as(remembered.err()).isZero();
    assertThat(remembered.out()).doesNotContain(KEY);
    var id = remembered.json().get("memory").get("id").asString();

    var got = memory("get", id, "-o", "json");
    assertThat(got.exit()).as(got.err()).isZero();
    assertThat(got.json().get("content").asString())
        .isEqualTo("The CI uses access key [REDACTED:aws-key].");
    assertThat(got.out()).doesNotContain(KEY);
  }
}
