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
package com.integrallis.memory.core.projection;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.provenance.Construction;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * #55: the construction keys follow the format's own rule (docs/projection-format.md): string
 * values are double-quoted JSON strings, so a YAML reader yields strings, not dates or numbers; the
 * revision is an integer. The house reader that enforces the rule accepts the root index.
 */
class ConstructionFrontMatterTest {

  private static final Construction BUILT =
      new Construction(
          "gpt-4o-mini-2024-07-18",
          Map.of("extractor", Construction.sha256("instruction")),
          "none",
          "predicates=canon+vocabulary",
          Map.of("documents", "client-supplied"),
          Map.of("tier", "toy"),
          "BruteForceVectorIndex",
          Map.of("version", "test", "commit", "unknown"),
          Map.of("record", "v3", "journal", "1"));

  private static final Instant SINCE = Instant.parse("2026-03-01T00:00:00.123456789Z");

  @Test
  void aBuiltScopesKeysAreQuotedStringsAndAnIntegerRevision() throws Exception {
    var tree =
        Projection.renderTree(
            java.util.List.of(),
            Optional.empty(),
            ProjectionPolicy.unlimited(),
            Optional.of(new Construction.Revision(2, SINCE, BUILT)));
    var values = FrontMatter.parse(tree.get("index.md")).values();
    assertThat(values.get("memory.construction.fingerprint")).isEqualTo(BUILT.fingerprint());
    assertThat(values.get("memory.construction.revision")).isEqualTo(2L);
    assertThat(values.get("memory.construction.since")).isEqualTo(SINCE.toString());
  }

  @Test
  void aScopeWithNoConstructionSaysNoneInTheSameShape() throws Exception {
    var tree =
        Projection.renderTree(
            java.util.List.of(), Optional.empty(), ProjectionPolicy.unlimited(), Optional.empty());
    var values = FrontMatter.parse(tree.get("index.md")).values();
    assertThat(values.get("memory.construction.fingerprint")).isEqualTo("none");
    assertThat(values.get("memory.construction.revision")).isEqualTo(0L);
    assertThat(values.get("memory.construction.since")).isEqualTo("none");
  }
}
