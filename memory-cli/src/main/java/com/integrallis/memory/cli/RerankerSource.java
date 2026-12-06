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

import com.integrallis.memory.api.inference.Reranker;
import com.integrallis.memory.inference.LocalReranker;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Where the embedded backend gets its reranker when rerank is on (#468): a name to report, and an
 * opener called only when a recall first reaches the rerank stage, as {@link EmbedderSource} opens
 * the embedder. With rerank off (the default) the opener is never called, so nothing is fetched.
 *
 * <p>The command line uses {@link #modelJars()}, the cross-encoder memory-server runs in process
 * when its rerank stage is on. Only the marker ships with the CLI: ModelJars fetches and verifies
 * the weights on first use. Tests pass their own reranker, as they pass a stub embedder.
 *
 * @param name what {@code config} reports as {@code rerankModel}
 * @param opener opens the reranker
 * @param owned whether the command line closes what the opener returns (when it is {@link
 *     AutoCloseable}) with the store
 */
public record RerankerSource(String name, Supplier<Reranker> opener, boolean owned) {

  /**
   * memory-server's default {@code memory.server.rerank.model} (application.yml), without its
   * {@code modeljars:} prefix: the MS MARCO MiniLM-L6 cross-encoder, Q4_K imatrix. memory-server
   * ships the same marker.
   */
  public static final String DEFAULT_COORDINATE =
      "org.modeljars.huggingface:cstr.ms-marco-minilm-l-6-v2-gguf.q4_k_imatrix_g7c_f7:2.0.0-q4_k_imatrix_g7c_f7.2";

  public RerankerSource {
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(opener, "opener");
  }

  /**
   * The shipped default, {@link #DEFAULT_COORDINATE}, loaded in process on first use and reported
   * as {@code modeljars:<coordinate>}, the id memory-server's {@code /api/v1/config} reports.
   */
  public static RerankerSource modelJars() {
    return new RerankerSource(
        "modeljars:" + DEFAULT_COORDINATE, () -> LocalReranker.open(DEFAULT_COORDINATE), true);
  }

  /**
   * A reranker already in hand, reported under {@code name}.
   *
   * @param name what {@code config} reports
   * @param reranker the reranker; not closed by the command line
   * @return the source
   */
  public static RerankerSource of(String name, Reranker reranker) {
    Objects.requireNonNull(reranker, "reranker");
    return new RerankerSource(name, () -> reranker, false);
  }
}
