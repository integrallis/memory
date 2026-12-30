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
package com.integrallis.memory.api.packing;

import com.integrallis.memory.api.model.MemoryRecord;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Application-supplied derived representation with explicit source-text and generator provenance.
 */
public record StoredContextSummary(
    String text, String sourceHash, String model, String promptVersion) {
  public static final java.util.Set<String> KEYS =
      java.util.Set.of(
          "contextSummary.text",
          "contextSummary.sourceHash",
          "contextSummary.model",
          "contextSummary.promptVersion");

  public StoredContextSummary {
    Objects.requireNonNull(text, "text");
    if (text.isBlank()
        || !sourceHash.matches("[0-9a-f]{64}")
        || model.isBlank()
        || promptVersion.isBlank())
      throw new IllegalArgumentException("incomplete context summary provenance");
    if (model.length() > 256
        || promptVersion.length() > 128
        || model.chars().anyMatch(Character::isISOControl)
        || promptVersion.chars().anyMatch(Character::isISOControl))
      throw new IllegalArgumentException("invalid context summary provenance");
  }

  /** Metadata to merge into an authorized source write, not a grant of trust or authority. */
  public Map<String, String> metadata() {
    return Map.of(
        "contextSummary.text",
        text,
        "contextSummary.sourceHash",
        sourceHash,
        "contextSummary.model",
        model,
        "contextSummary.promptVersion",
        promptVersion);
  }

  /** A missing, malformed or stale derivative is unavailable; the full source remains usable. */
  public static Optional<StoredContextSummary> of(MemoryRecord record) {
    var m = record.metadata();
    if (!m.keySet()
        .containsAll(
            java.util.Set.of(
                "contextSummary.text",
                "contextSummary.sourceHash",
                "contextSummary.model",
                "contextSummary.promptVersion"))) return Optional.empty();
    try {
      var summary =
          new StoredContextSummary(
              m.get("contextSummary.text"),
              m.get("contextSummary.sourceHash"),
              m.get("contextSummary.model"),
              m.get("contextSummary.promptVersion"));
      return summary.sourceHash().equals(sourceHash(record.content()))
          ? Optional.of(summary)
          : Optional.empty();
    } catch (IllegalArgumentException invalid) {
      return Optional.empty();
    }
  }

  /** Digest of exact UTF-8 source text; does not include the derivative's own metadata. */
  public static String sourceHash(String text) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }
}
