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
package com.integrallis.memory.core;

import com.integrallis.memory.api.inference.Embedder;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Embeds what fits: a text the model refuses for its length is split at whitespace until every
 * piece embeds, and the record's vector is the pieces' length-weighted mean at the pieces' norm.
 *
 * <p>Why. The in-process models have a token window (2,048 for embeddinggemma) and refuse a longer
 * sequence with an {@link IllegalArgumentException}; the server relayed that as HTTP 400, so a long
 * turn was never stored at all — 188 of 122,407 LongMemEval user turns in one cell, invisible to a
 * caller that does not count 400s (issue #65). A memory system's job is to keep what it was told;
 * the embedder's window bounds how much of a text one vector can summarise, not whether the text
 * exists. The full text is stored, the lexical index sees all of it, and the semantic index gets
 * the best single vector the model can give.
 *
 * <p>Why not a tokenizer and a fixed chunk size. No embedding backend exposes its window or its
 * tokenizer through {@code EmbeddingBackend}, and a character budget guessed from a chars-per-token
 * ratio is wrong for some language on every model. Letting the model refuse and halving is exact
 * for any model, costs nothing on the text that fits (one call, the common case by 99.85 %), and on
 * a refused text costs about {@code 2 × pieces} calls once.
 *
 * <p>A refusal that is not about length still propagates: the halving bottoms out at {@link
 * #MIN_SPLIT_CHARS}, and a piece that short is refused for a reason this class cannot fix.
 *
 * <p>Every split is counted so {@code /config} and the harness can report how often the window was
 * hit ("handle the limit and report how often it was hit", the working agreement's lesson from a
 * single over-long input that silently killed two datasets).
 */
public final class WindowedEmbedder implements Embedder {

  /** The name reported for this handling, so a result records which policy embedded its texts. */
  public static final String POLICY = "split-and-pool";

  /** Below this length a refusal is not a length problem and is thrown through. */
  static final int MIN_SPLIT_CHARS = 64;

  /** What the policy did so far: how many texts needed splitting and the most pieces one needed. */
  public record Stats(String policy, long splitTexts, int maxPieces) {}

  private final Embedder delegate;
  private final AtomicLong splitTexts = new AtomicLong();
  private final AtomicInteger maxPieces = new AtomicInteger();

  private WindowedEmbedder(Embedder delegate) {
    this.delegate = Objects.requireNonNull(delegate, "delegate");
  }

  /** Wraps an embedder; wrapping one that is already windowed returns it unchanged. */
  public static WindowedEmbedder over(Embedder embedder) {
    return embedder instanceof WindowedEmbedder windowed
        ? windowed
        : new WindowedEmbedder(embedder);
  }

  public Stats stats() {
    return new Stats(POLICY, splitTexts.get(), maxPieces.get());
  }

  @Override
  public float[] embed(String text) {
    Objects.requireNonNull(text, "text");
    var vectors = new ArrayList<float[]>();
    var weights = new ArrayList<Integer>();
    embedPieces(text, vectors, weights);
    if (vectors.size() == 1) {
      return vectors.get(0);
    }
    splitTexts.incrementAndGet();
    maxPieces.accumulateAndGet(vectors.size(), Math::max);
    return pool(vectors, weights);
  }

  @Override
  public List<float[]> embedAll(List<String> texts) {
    Objects.requireNonNull(texts, "texts");
    try {
      return delegate.embedAll(texts);
    } catch (IllegalArgumentException refused) {
      // One over-long text must not fail the batch: embed each on its own, splitting where needed.
      var vectors = new ArrayList<float[]>(texts.size());
      for (var text : texts) {
        vectors.add(embed(text));
      }
      return List.copyOf(vectors);
    }
  }

  @Override
  public int dimension() {
    return delegate.dimension();
  }

  private void embedPieces(String text, List<float[]> vectors, List<Integer> weights) {
    try {
      vectors.add(delegate.embed(text));
      weights.add(text.length());
    } catch (IllegalArgumentException refused) {
      if (text.length() < MIN_SPLIT_CHARS) {
        throw refused;
      }
      int cut = splitPoint(text);
      var head = text.substring(0, cut).strip();
      var tail = text.substring(cut).strip();
      if (head.isEmpty() || tail.isEmpty()) {
        throw refused; // whitespace on one side of the cut: nothing smaller to try
      }
      embedPieces(head, vectors, weights);
      embedPieces(tail, vectors, weights);
    }
  }

  /**
   * The whitespace nearest the middle, searching outward through the middle third; else the middle.
   */
  private static int splitPoint(String text) {
    int middle = text.length() / 2;
    int reach = text.length() / 6;
    for (int offset = 0; offset <= reach; offset++) {
      if (Character.isWhitespace(text.charAt(middle + offset))) {
        return middle + offset;
      }
      if (offset > 0 && Character.isWhitespace(text.charAt(middle - offset))) {
        return middle - offset;
      }
    }
    return middle;
  }

  /**
   * The length-weighted mean of the vectors, rescaled to the pieces' weighted mean norm so that
   * unit pieces pool to a unit vector and a dot-product index is not told the long text is
   * "smaller".
   */
  private static float[] pool(List<float[]> vectors, List<Integer> weights) {
    int dimension = vectors.get(0).length;
    var mean = new double[dimension];
    double total = 0;
    double targetNorm = 0;
    for (int i = 0; i < vectors.size(); i++) {
      var vector = vectors.get(i);
      double weight = weights.get(i);
      double norm = 0;
      for (int d = 0; d < dimension; d++) {
        mean[d] += weight * vector[d];
        norm += (double) vector[d] * vector[d];
      }
      targetNorm += weight * Math.sqrt(norm);
      total += weight;
    }
    double meanNorm = 0;
    for (int d = 0; d < dimension; d++) {
      mean[d] /= total;
      meanNorm += mean[d] * mean[d];
    }
    meanNorm = Math.sqrt(meanNorm);
    targetNorm /= total;
    double scale = meanNorm > 0 ? targetNorm / meanNorm : 1;
    var pooled = new float[dimension];
    for (int d = 0; d < dimension; d++) {
      pooled[d] = (float) (mean[d] * scale);
    }
    return pooled;
  }
}
