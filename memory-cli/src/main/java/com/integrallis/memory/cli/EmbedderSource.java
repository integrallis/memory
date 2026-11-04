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

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.inference.ModelJarsEmbedder;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Where the embedded backend gets its embedder: a name to report, and an opener called only when a
 * command needs to embed or to stand up the store.
 *
 * <p>The command line uses {@link #modelJars()}, an in-process model resolved from the classpath.
 * Tests pass their own, as every other test in this repository passes a stub embedder rather than
 * loading weights.
 *
 * @param name what {@code config} reports as the embedder
 * @param opener opens the embedder
 * @param owned whether the command line closes what the opener returns (when it is {@link
 *     AutoCloseable}) with the store
 */
public record EmbedderSource(String name, Supplier<Embedder> opener, boolean owned) {

  /**
   * The embedder the command line ships: the same qualified marker memory-mcp-server ships as its
   * default (all-MiniLM-L6-v2, Q4_K_M, 384 dimensions). Whether embedded recall quality matches the
   * server's default embedder has not been measured here (#128 C1 note).
   */
  public static final String DEFAULT_COORDINATE =
      "org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2";

  public EmbedderSource {
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(opener, "opener");
  }

  /** The shipped default: {@link #DEFAULT_COORDINATE}, loaded in process on first use. */
  public static EmbedderSource modelJars() {
    return new EmbedderSource(
        DEFAULT_COORDINATE, () -> ModelJarsEmbedder.open(DEFAULT_COORDINATE), true);
  }

  /**
   * An embedder already in hand, reported under {@code name}.
   *
   * @param name what {@code config} reports
   * @param embedder the embedder; not closed by the command line
   * @return the source
   */
  public static EmbedderSource of(String name, Embedder embedder) {
    Objects.requireNonNull(embedder, "embedder");
    return new EmbedderSource(name, () -> embedder, false);
  }
}
