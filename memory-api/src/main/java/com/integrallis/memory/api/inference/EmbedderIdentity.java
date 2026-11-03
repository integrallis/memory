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
package com.integrallis.memory.api.inference;

import java.util.Objects;
import java.util.Optional;

/**
 * Which model, at which version and with which input prefixes, produced an embedder's vectors.
 *
 * <p>Dimension is not identity: two unrelated 768-dimension models produce mutually meaningless
 * vectors, and an index that knows only the dimension mixes them without complaint. A vector index
 * that is told this identity can bind itself to it and refuse to be filled or queried by another
 * model — the mixed space degrades retrieval silently rather than failing, so the refusal is the
 * only place the mistake becomes visible.
 *
 * <p>The prefixes are part of the identity because an instruction-tuned embedder given a different
 * instruction yields a different vector for the same text. An embedder that applies no prefix
 * reports both as empty; that is a statement, not an omission.
 *
 * <p>Vendor-neutral on purpose: this module must not depend on any storage library, so a storage
 * adapter translates this into whatever its own store records.
 *
 * @param model the model's stable name, for a ModelJars marker its {@code group:artifact}
 * @param version the model's version, for a ModelJars marker the marker version
 * @param documentPrefix text prepended to every stored document before it is embedded
 * @param queryPrefix text prepended to every query before it is embedded
 */
public record EmbedderIdentity(
    String model, String version, Optional<String> documentPrefix, Optional<String> queryPrefix) {

  public EmbedderIdentity {
    Objects.requireNonNull(model, "model");
    Objects.requireNonNull(version, "version");
    Objects.requireNonNull(documentPrefix, "documentPrefix");
    Objects.requireNonNull(queryPrefix, "queryPrefix");
    if (model.isBlank()) {
      throw new IllegalArgumentException("model must not be blank");
    }
    if (version.isBlank()) {
      throw new IllegalArgumentException("version must not be blank");
    }
  }

  /**
   * The identity of a model named by a versioned coordinate, {@code group:artifact:version}, that
   * applies no input prefix.
   *
   * <p>The version is everything after the second colon, so a classifier-style suffix such as
   * {@code 3.0.0-q8_0.1} stays part of it: a different quantisation is a different model.
   *
   * @throws IllegalArgumentException if the coordinate does not have the form {@code g:a:v}
   */
  public static EmbedderIdentity ofCoordinate(String coordinate) {
    Objects.requireNonNull(coordinate, "coordinate");
    var first = coordinate.indexOf(':');
    var second = first < 0 ? -1 : coordinate.indexOf(':', first + 1);
    if (first <= 0 || second <= first + 1 || second == coordinate.length() - 1) {
      throw new IllegalArgumentException(
          "expected a coordinate of the form group:artifact:version, got '" + coordinate + "'");
    }
    return new EmbedderIdentity(
        coordinate.substring(0, second),
        coordinate.substring(second + 1),
        Optional.empty(),
        Optional.empty());
  }

  /** One line naming the model, version and prefixes, for logs and refusal messages. */
  public String describe() {
    return model
        + ' '
        + version
        + " documentPrefix="
        + documentPrefix.map(p -> '"' + p + '"').orElse("none")
        + " queryPrefix="
        + queryPrefix.map(p -> '"' + p + '"').orElse("none");
  }
}
