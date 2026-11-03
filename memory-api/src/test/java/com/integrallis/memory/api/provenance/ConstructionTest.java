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
package com.integrallis.memory.api.provenance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** #55: the construction record is a value, round-trips through its stored form, and is hashed. */
class ConstructionTest {

  static Construction sample(String extractorModel) {
    return new Construction(
        extractorModel,
        Map.of("extractor", Construction.sha256("instruction text")),
        "none",
        "predicates=canon+vocabulary",
        Map.of("documents", "client-supplied", "longTextPolicy", "split-and-pool"),
        Map.of("model", "org.example:model-a", "version", "1.0.0", "tier", "gemma"),
        "VectorCollectionIndex",
        Map.of("version", "0.0.1-SNAPSHOT", "commit", "abc123"),
        Map.of("record", "v3", "journal", "1"));
  }

  @Test
  @DisplayName("sha256 is the standard digest, lowercase hex")
  void sha256IsStandard() {
    // The published SHA-256 test vector for "abc" (FIPS 180-2, appendix B.1).
    assertThat(Construction.sha256("abc"))
        .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
  }

  @Test
  @DisplayName("a construction round-trips through its stored encoding, hostile values included")
  void roundTrips() {
    var hostile =
        new Construction(
            "model\twith\ntabs and \\ slashes",
            Map.of(),
            "none",
            "raw",
            Map.of(),
            Map.of(),
            "brute",
            Map.of(),
            Map.of());
    for (var construction : new Construction[] {sample("gpt-4o-mini-2024-07-18"), hostile}) {
      var decoded = Construction.decode(construction.encode());
      assertThat(decoded).isEqualTo(construction);
      assertThat(decoded.fingerprint()).isEqualTo(construction.fingerprint());
      assertThat(construction.encode().lines())
          .allMatch(l -> l.indexOf('\t') == l.lastIndexOf('\t'));
    }
  }

  @Test
  @DisplayName("two extractors make two constructions, and the difference is named")
  void differentExtractorsDiffer() {
    var a = sample("gpt-4o-mini-2024-07-18");
    var b = sample("modeljars:org.example:extractor:1.0.0");
    assertThat(a.fingerprint()).isNotEqualTo(b.fingerprint()).hasSize(64);
    assertThat(a.differences(b)).containsExactly("extractor.model");
    assertThat(a.differences(sample("gpt-4o-mini-2024-07-18"))).isEmpty();
  }

  @Test
  @DisplayName("the flat form is what /config prints, in a stable order")
  void flatFormIsOrdered() {
    var flat = sample("gpt-4o-mini-2024-07-18").toMap();
    assertThat(flat.keySet())
        .containsExactly(
            "extractor.model",
            "prompt.extractor",
            "vocabulary",
            "predicateKeying",
            "chunking.documents",
            "chunking.longTextPolicy",
            "embedder.model",
            "embedder.tier",
            "embedder.version",
            "index",
            "build.commit",
            "build.version",
            "schema.journal",
            "schema.record");
    assertThat(Construction.fromMap(flat)).isEqualTo(sample("gpt-4o-mini-2024-07-18"));
  }

  @Test
  @DisplayName("maps are copied, so a caller cannot change a construction after the fact")
  void mapsAreCopied() {
    var prompts = new HashMap<String, String>();
    prompts.put("extractor", "x");
    var construction =
        new Construction(
            "m", prompts, "none", "raw", Map.of(), Map.of(), "brute", Map.of(), Map.of());
    prompts.put("extractor", "y");
    assertThat(construction.promptHashes()).containsEntry("extractor", "x");
  }

  @Test
  @DisplayName("another format version, or an unknown key, is refused rather than half-read")
  void strictDecode() {
    var encoded = sample("m").encode();
    assertThatThrownBy(() -> Construction.decode(encoded.replace("v\t1", "v\t2")))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> Construction.decode(encoded + "summarizer.model\tx\n"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  @DisplayName("a revision carries its number and when it took effect")
  void revisionRoundTrips() {
    var revision = new Construction.Revision(2, Instant.parse("2026-11-03T10:00:00Z"), sample("m"));
    assertThat(Construction.Revision.decode(revision.encode())).isEqualTo(revision);
    assertThatThrownBy(() -> new Construction.Revision(0, Instant.EPOCH, sample("m")))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
