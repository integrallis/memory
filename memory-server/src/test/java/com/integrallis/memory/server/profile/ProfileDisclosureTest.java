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
package com.integrallis.memory.server.profile;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.facade.Memory;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * A profile's per-segment write-policy overrides name segments, and a segment's name is a tenant's
 * user id. Nothing a profile reports outside the operator's own files may name one or confirm a
 * guessed one (#504 review, F-b and F-d): not {@code /api/v1/config}'s fields, not {@code
 * profileHash}, which anyone reading the report could recompute from the other fields and a guessed
 * override, and not the boot log.
 */
class ProfileDisclosureTest {

  private static MemoryProfile withScopes(String scopes) {
    return new MemoryProfile(
        "strict", true, "ALL", "HUMAN", scopes, false, false, false, "", "none", "", false, false);
  }

  /**
   * The reviewer's probe: rebuilding the profile from the reported fields with a guessed override
   * and comparing hashes confirmed the guess. Two guesses must now give the same report.
   */
  @Test
  void twoGuessesAtAnOverriddenSegmentAreIndistinguishable() {
    var alice = withScopes("acme/alice=HUMAN/HUMAN");
    var bob = withScopes("acme/bob=HUMAN/HUMAN");
    assertThat(alice.hash()).as("profileHash").isEqualTo(bob.hash());
    assertThat(alice.describe()).as("every reported field").isEqualTo(bob.describe());
  }

  /** The hash still says the profile changed when an override's authorities change. */
  @Test
  void aChangedOverridePolicyStillChangesTheHash() {
    assertThat(withScopes("acme/alice=HUMAN/HUMAN").hash())
        .isNotEqualTo(withScopes("acme/alice=ALL/HUMAN").hash())
        .isNotEqualTo(withScopes("").hash());
  }

  @Test
  void theBootLogNamesNoOverriddenSegment() {
    var embedder =
        new Embedder() {
          @Override
          public float[] embed(String text) {
            var vector = new float[4];
            vector[Math.floorMod(text.hashCode(), 4)] = 1;
            return vector;
          }

          @Override
          public int dimension() {
            return 4;
          }
        };
    var captured = new ByteArrayOutputStream();
    var original = System.out;
    try (var memory = Memory.builder().embedder(embedder).build()) {
      System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
      ProfileApplier.afterBuild(memory, withScopes("acme/zzsecretuser=HUMAN/HUMAN"));
    } finally {
      System.setOut(original);
    }
    var log = captured.toString(StandardCharsets.UTF_8);
    assertThat(log)
        .contains("[memory-server] write policy: default: admit=ALL supersede=HUMAN")
        .contains("1 segment override")
        .doesNotContain("zzsecretuser");
  }
}
