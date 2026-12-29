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
package com.integrallis.memory.inference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.models.api.EmbeddingBackend;
import com.integrallis.models.api.InputTooLongException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Specification for {@link ModelJarsEmbedder} against a stand-in backend. Loading a real model is
 * covered separately, because it needs weights on disk; what matters here is that the adapter
 * delegates faithfully and does not quietly change the vectors.
 */
class ModelJarsEmbedderTest {

  /** A backend that records what it was asked and answers from the text length. */
  private static final class RecordingBackend implements EmbeddingBackend {
    private final List<List<String>> batches = new ArrayList<>();
    private int singleCalls;
    private boolean closed;

    @Override
    public int dimension() {
      return 3;
    }

    @Override
    public float[] embed(String text) {
      singleCalls++;
      return new float[] {text.length(), 0, 0};
    }

    @Override
    public List<float[]> embedAllAsList(List<String> texts) {
      batches.add(List.copyOf(texts));
      return texts.stream().map(this::embed).toList();
    }

    @Override
    public void close() {
      closed = true;
    }
  }

  @Test
  void embed_returnsWhatTheBackendProduced() {
    var embedder = new ModelJarsEmbedder(new RecordingBackend(), "test-model");

    assertThat(embedder.embed("abcd")[0]).isEqualTo(4f);
  }

  @Test
  void dimension_comesFromTheBackendRatherThanAProbe() {
    var backend = new RecordingBackend();
    var embedder = new ModelJarsEmbedder(backend, "test-model");

    assertThat(embedder.dimension()).isEqualTo(3);
    // The default would have embedded a throwaway string to find this out.
    assertThat(backend.singleCalls).isZero();
  }

  @Test
  void embedAll_isBatchedIntoASingleBackendCall() {
    var backend = new RecordingBackend();
    var embedder = new ModelJarsEmbedder(backend, "test-model");

    embedder.embedAll(List.of("one", "two", "three"));

    // One batch, not three round trips — this is what makes re-embedding a store affordable.
    assertThat(backend.batches).containsExactly(List.of("one", "two", "three"));
  }

  @Test
  void embedAll_preservesOrder() {
    var embedder = new ModelJarsEmbedder(new RecordingBackend(), "test-model");

    var vectors = embedder.embedAll(List.of("a", "bb", "ccc"));

    assertThat(vectors).extracting(v -> v[0]).containsExactly(1f, 2f, 3f);
  }

  @Test
  void embedAll_ofNothingDoesNotTouchTheModel() {
    var backend = new RecordingBackend();

    assertThat(new ModelJarsEmbedder(backend, "test-model").embedAll(List.of())).isEmpty();

    assertThat(backend.batches).isEmpty();
  }

  @Test
  void modelId_identifiesWhoseVectorsTheseAre() {
    // An index holds one model's vectors; mixing two models' embeddings is meaningless.
    assertThat(new ModelJarsEmbedder(new RecordingBackend(), "all-minilm").modelId())
        .isEqualTo("all-minilm");
  }

  @Test
  void identity_isTheCoordinateSplitIntoModelAndVersion() {
    var embedder =
        new ModelJarsEmbedder(
            new RecordingBackend(),
            "org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m"
                + ":2.0.0-q4_k_m.2");

    var identity = embedder.identity().orElseThrow();

    assertThat(identity.model())
        .isEqualTo("org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m");
    assertThat(identity.version()).isEqualTo("2.0.0-q4_k_m.2");
    assertThat(identity.documentPrefix()).isEmpty();
    assertThat(identity.queryPrefix()).isEmpty();
  }

  @Test
  void identity_isEmptyForALabelThatIsNotACoordinate() {
    // A free-form label is not a versioned model; passing it off as one would bind an index to a
    // name that a different model could carry tomorrow.
    assertThat(new ModelJarsEmbedder(new RecordingBackend(), "all-minilm").identity()).isEmpty();
  }

  @Test
  void close_releasesTheModel() {
    var backend = new RecordingBackend();

    new ModelJarsEmbedder(backend, "test-model").close();

    assertThat(backend.closed).isTrue();
  }

  @Test
  void open_failsClearlyWhenTheModelCannotBeResolved() {
    // A missing or misspelled coordinate must name what could not be opened, rather than surfacing
    // as an obscure failure from inside the model runtime.
    assertThatThrownBy(() -> ModelJarsEmbedder.open("org.example:not-a-real-model:0.0.0"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("not-a-real-model")
        .hasCauseInstanceOf(RuntimeException.class);
  }

  /** A backend that fails as the racing model did, or refuses an over-long input. */
  private static EmbeddingBackend failing(RuntimeException failure) {
    return new EmbeddingBackend() {
      @Override
      public int dimension() {
        return 3;
      }

      @Override
      public float[] embed(String text) {
        throw failure;
      }
    };
  }

  @Test
  void aModelFailureIsAnInferenceFailureNotABadRequest() {
    // Review of #477: "softmax input contains NaN" is the model failing, not the caller's input,
    // so it must surface as an InferenceFailedException (503 at the server), not an
    // IllegalArgumentException (400).
    var embedder =
        new ModelJarsEmbedder(
            failing(new IllegalArgumentException("softmax input contains NaN at index 13")), "m");

    // By name, so this compiles (and fails) against a build without the type.
    var expected = "com.integrallis.memory.api.inference.InferenceFailedException";
    assertThatThrownBy(() -> embedder.embed("anything"))
        .satisfies(e -> assertThat(e.getClass().getName()).isEqualTo(expected))
        .hasMessageContaining("softmax input contains NaN");
    assertThatThrownBy(() -> embedder.embedAll(List.of("a", "b")))
        .satisfies(e -> assertThat(e.getClass().getName()).isEqualTo(expected));
  }

  @Test
  void anInputLongerThanTheModelsContextIsStillTheCallersError() {
    // Consolidation compresses a summary that outgrew the window on exactly this exception.
    // Preserve the typed limit even when a backend uses a different human-readable message.
    var failure = new InputTooLongException("the input does not fit", 3000, 2048);
    var embedder = new ModelJarsEmbedder(failing(failure), "m");

    assertThatThrownBy(() -> embedder.embed("long")).isSameAs(failure);
    assertThatThrownBy(() -> embedder.embedAll(List.of("long", "also long"))).isSameAs(failure);
  }

  @Test
  void mentioningContextLengthDoesNotTurnAModelFailureIntoACallerError() {
    var failure = new IllegalArgumentException("context length state is inconsistent");
    var embedder = new ModelJarsEmbedder(failing(failure), "m");

    assertThatThrownBy(() -> embedder.embed("short"))
        .isInstanceOf(com.integrallis.memory.api.inference.InferenceFailedException.class)
        .hasNoCause()
        .satisfies(error -> assertThat(error.getSuppressed()).containsExactly(failure));
    assertThatThrownBy(() -> embedder.embedAll(List.of("short")))
        .isInstanceOf(com.integrallis.memory.api.inference.InferenceFailedException.class)
        .hasNoCause()
        .satisfies(error -> assertThat(error.getSuppressed()).containsExactly(failure));
  }

  @Test
  void construction_rejectsNulls() {
    assertThatNullPointerException().isThrownBy(() -> new ModelJarsEmbedder(null, "test-model"));
    assertThatNullPointerException()
        .isThrownBy(() -> new ModelJarsEmbedder(new RecordingBackend(), null));
    assertThatNullPointerException().isThrownBy(() -> ModelJarsEmbedder.open(null));
  }
}
