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
import java.io.PrintStream;
import java.util.List;
import java.util.Objects;

/**
 * The reranker of one CLI invocation, opened on the first call that reaches the rerank stage
 * (#468), as {@link LazyEmbedder} opens the embedder. The facade is handed this when rerank is on,
 * so a command that never recalls, and a recall the difficulty or intent gate routes past the
 * reranker, never fetches or loads the model.
 */
final class LazyReranker implements Reranker, AutoCloseable {

  private final RerankerSource source;
  private final PrintStream err;
  private Reranker opened;

  LazyReranker(RerankerSource source, PrintStream err) {
    this.source = Objects.requireNonNull(source, "source");
    this.err = Objects.requireNonNull(err, "err");
  }

  private synchronized Reranker open() {
    if (opened == null) {
      opened = Objects.requireNonNull(source.opener().get(), "the reranker source opened nothing");
    }
    return opened;
  }

  @Override
  public List<Integer> rerank(String query, List<String> documents) {
    return open().rerank(query, documents);
  }

  /** Closes the reranker if it was opened and the command line owns it. */
  @Override
  public synchronized void close() {
    if (opened != null && source.owned() && opened instanceof AutoCloseable closeable) {
      try {
        closeable.close();
      } catch (Exception e) {
        err.println("memory: closing the reranker failed: " + e.getMessage());
      }
    }
    opened = null;
  }
}
