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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Specification for {@link EmbedderIdentity} and the {@link Embedder#identity()} default. */
class EmbedderIdentityTest {

  @Test
  void aCoordinateSplitsIntoModelAndVersion() {
    var identity =
        EmbedderIdentity.ofCoordinate(
            "org.modeljars.huggingface:ggml-org.embeddinggemma-300m-gguf.q8_0:3.0.0-q8_0.1");

    assertThat(identity.model())
        .isEqualTo("org.modeljars.huggingface:ggml-org.embeddinggemma-300m-gguf.q8_0");
    assertThat(identity.version()).isEqualTo("3.0.0-q8_0.1");
    assertThat(identity.documentPrefix()).isEmpty();
    assertThat(identity.queryPrefix()).isEmpty();
  }

  @Test
  void aMalformedCoordinateIsRefused() {
    assertThatIllegalArgumentException().isThrownBy(() -> EmbedderIdentity.ofCoordinate("model"));
    assertThatIllegalArgumentException().isThrownBy(() -> EmbedderIdentity.ofCoordinate("g:a"));
    assertThatIllegalArgumentException().isThrownBy(() -> EmbedderIdentity.ofCoordinate("g:a:"));
    assertThatIllegalArgumentException().isThrownBy(() -> EmbedderIdentity.ofCoordinate(":a:v"));
    assertThatIllegalArgumentException().isThrownBy(() -> EmbedderIdentity.ofCoordinate("g::v"));
  }

  @Test
  void blankNamesAreRefused() {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> new EmbedderIdentity(" ", "1", Optional.empty(), Optional.empty()));
    assertThatIllegalArgumentException()
        .isThrownBy(() -> new EmbedderIdentity("m", "", Optional.empty(), Optional.empty()));
  }

  @Test
  void describeNamesModelVersionAndPrefixes() {
    var identity = new EmbedderIdentity("m", "1", Optional.of("passage: "), Optional.of("query: "));

    assertThat(identity.describe())
        .isEqualTo("m 1 documentPrefix=\"passage: \" queryPrefix=\"query: \"");
    assertThat(EmbedderIdentity.ofCoordinate("g:a:2").describe())
        .isEqualTo("g:a 2 documentPrefix=none queryPrefix=none");
  }

  @Test
  void anEmbedderDeclaresNoIdentityUnlessItSaysSo() {
    Embedder anonymous = text -> new float[] {1, 0};

    assertThat(anonymous.identity()).isEmpty();
  }
}
