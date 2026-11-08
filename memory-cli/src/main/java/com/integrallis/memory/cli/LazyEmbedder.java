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
import com.integrallis.memory.api.inference.EmbedderIdentity;
import java.io.PrintStream;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The embedder of one CLI invocation, opened on first use (#199).
 *
 * <p>The facade needs an embedder to be built at all, and a command such as {@code get} never
 * embeds. Handing it this instead of an opened model means the model is loaded only when something
 * actually embeds or asks a question only the model can answer. {@link #identity()} answers from
 * the source's declaration and never opens; {@link #dimension()} answers from the store's recorded
 * recipe once {@link #expectDimension} has been told it, and opens only when nothing recorded it.
 *
 * <p>Opening checks what was declared against what arrived: an embedder reporting another identity
 * than its source declared, or another dimension than the store's index holds, is refused rather
 * than allowed to write vectors into a space they do not belong to.
 */
final class LazyEmbedder implements Embedder, AutoCloseable {

  private final EmbedderSource source;
  private final PrintStream err;
  private Embedder opened;
  private int expectedDimension = -1;

  LazyEmbedder(EmbedderSource source, PrintStream err) {
    this.source = Objects.requireNonNull(source, "source");
    this.err = Objects.requireNonNull(err, "err");
  }

  /** Whether the embedder has been opened in this invocation. */
  synchronized boolean isOpen() {
    return opened != null;
  }

  /**
   * The dimension the store's vector index holds. Checked against the embedder now if it is open,
   * and when it opens otherwise; {@link #dimension()} answers with it from then on without opening.
   */
  synchronized void expectDimension(int dimension) {
    expectedDimension = dimension;
    if (opened != null) {
      requireDimension(opened);
    }
  }

  /** The opened embedder, opening and checking it on the first call. */
  synchronized Embedder open() {
    if (opened == null) {
      var embedder = source.opener().get();
      var reported = embedder.identity();
      if (!reported.equals(source.identity())) {
        close(embedder);
        throw new CliException(
            ExitCode.ERROR,
            "the embedder "
                + source.name()
                + " reports "
                + describe(reported)
                + " but was declared as "
                + describe(source.identity())
                + "; refusing to embed with it");
      }
      requireDimension(embedder);
      opened = embedder;
    }
    return opened;
  }

  private void requireDimension(Embedder embedder) {
    if (expectedDimension >= 0 && embedder.dimension() != expectedDimension) {
      throw new CliException(
          ExitCode.ERROR,
          "the embedder "
              + source.name()
              + " produces "
              + embedder.dimension()
              + "-dimensional vectors, and the store's vector index holds "
              + expectedDimension
              + "-dimensional ones; refusing to mix them");
    }
  }

  private static String describe(Optional<EmbedderIdentity> identity) {
    return identity.map(EmbedderIdentity::describe).orElse("no identity");
  }

  @Override
  public float[] embed(String text) {
    return open().embed(text);
  }

  @Override
  public List<float[]> embedAll(List<String> texts) {
    return open().embedAll(texts);
  }

  @Override
  public synchronized int dimension() {
    return expectedDimension >= 0 ? expectedDimension : open().dimension();
  }

  @Override
  public Optional<EmbedderIdentity> identity() {
    return source.identity();
  }

  /** Closes the embedder if it was opened and the command line owns it. */
  @Override
  public synchronized void close() {
    if (opened != null) {
      close(opened);
      opened = null;
    }
  }

  private void close(Embedder embedder) {
    if (source.owned() && embedder instanceof AutoCloseable closeable) {
      try {
        closeable.close();
      } catch (Exception e) {
        err.println("memory: closing the embedder failed: " + e.getMessage());
      }
    }
  }
}
