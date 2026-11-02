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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.within;

import com.integrallis.memory.api.inference.Embedder;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/**
 * A text the model refuses for its length is embedded anyway: split at whitespace until every piece
 * fits, the pieces' vectors pooled into one. Issue #65: 188 LongMemEval user turns were refused
 * with HTTP 400 and never stored because the embedder's window was applied as a storage limit.
 */
class WindowedEmbedderTest {

  /**
   * Refuses anything over {@code window} characters the way the in-process models refuse tokens.
   */
  static final class Toy implements Embedder {
    final int window;
    final List<String> calls = new ArrayList<>();

    Toy(int window) {
      this.window = window;
    }

    @Override
    public float[] embed(String text) {
      calls.add(text);
      if (text.length() > window) {
        throw new IllegalArgumentException(
            "sequence of "
                + text.length()
                + " tokens exceeds the model's context length of "
                + window);
      }
      var vector = new float[4];
      vector[Math.floorMod(text.hashCode(), 4)] = 1;
      return vector;
    }

    @Override
    public int dimension() {
      return 4;
    }
  }

  private static String words(int n) {
    return IntStream.range(0, n).mapToObj(i -> "word" + i).collect(Collectors.joining(" "));
  }

  @Test
  void aTextTheModelAcceptsPassesThroughUntouched() {
    var toy = new Toy(100);
    var embedder = WindowedEmbedder.over(toy);
    var vector = embedder.embed("short enough");
    assertThat(vector).containsExactly(toy.embed("short enough"));
    assertThat(toy.calls).hasSize(2);
    assertThat(embedder.stats().splitTexts()).isZero();
    assertThat(embedder.dimension()).isEqualTo(4);
  }

  @Test
  void aRefusedTextIsSplitAtWhitespaceUntilEveryPieceFits() {
    var toy = new Toy(100);
    var text = words(60); // ~ 420 characters
    var vector = WindowedEmbedder.over(toy).embed(text);
    assertThat(vector).hasSize(4);
    var accepted = toy.calls.stream().filter(c -> c.length() <= 100).toList();
    assertThat(accepted).hasSizeGreaterThanOrEqualTo(5);
    // every accepted piece is whole words, and together they are the text
    for (var piece : accepted) {
      assertThat(piece).doesNotStartWith(" ").doesNotEndWith(" ");
    }
    assertThat(String.join(" ", accepted).split(" ")).containsExactly(text.split(" "));
  }

  @Test
  void thePooledVectorIsTheLengthWeightedMeanOfThePiecesAtTheirNorm() {
    // A delegate whose vector names the piece: the i-th accepted piece lights dimension i.
    var pieces = new ArrayList<String>();
    Embedder byPiece =
        new Embedder() {
          @Override
          public float[] embed(String text) {
            if (text.length() > 100) {
              throw new IllegalArgumentException("sequence exceeds the model's context length");
            }
            pieces.add(text);
            var v = new float[4];
            v[pieces.size() - 1] = 1;
            return v;
          }

          @Override
          public int dimension() {
            return 4;
          }
        };
    var text = words(28); // splits into two pieces under 100 characters
    var vector = WindowedEmbedder.over(byPiece).embed(text);
    assertThat(pieces).hasSize(2);
    double total = pieces.get(0).length() + pieces.get(1).length();
    float[] expected = {
      (float) (pieces.get(0).length() / total), (float) (pieces.get(1).length() / total), 0, 0
    };
    // unit pieces pool to a unit vector pointing along the weighted mean
    double norm = Math.sqrt(expected[0] * expected[0] + expected[1] * expected[1]);
    for (int d = 0; d < 4; d++) {
      assertThat(vector[d]).isCloseTo((float) (expected[d] / norm), within(1e-5f));
    }
  }

  @Test
  void aRefusalThatIsNotAboutLengthStillPropagates() {
    Embedder broken =
        text -> {
          throw new IllegalArgumentException("not a length problem");
        };
    var embedder = WindowedEmbedder.over(broken);
    assertThatIllegalArgumentException()
        .isThrownBy(() -> embedder.embed("short"))
        .withMessage("not a length problem");
    assertThatIllegalArgumentException()
        .isThrownBy(() -> embedder.embed(words(80)))
        .withMessage("not a length problem");
    assertThat(embedder.stats().splitTexts()).isZero();
  }

  @Test
  void aBatchWithOneRefusedTextFallsBackToPerTextEmbedding() {
    var toy = new Toy(100);
    var vectors = WindowedEmbedder.over(toy).embedAll(List.of("fits", words(40), "also fits"));
    assertThat(vectors).hasSize(3);
    assertThat(vectors.get(0)).containsExactly(toy.embed("fits"));
  }

  @Test
  void statsNameThePolicyAndCountWhatWasSplit() {
    var embedder = WindowedEmbedder.over(new Toy(100));
    embedder.embed(words(40));
    embedder.embed(words(60));
    embedder.embed("fits");
    var stats = embedder.stats();
    assertThat(stats.policy()).isEqualTo("split-and-pool");
    assertThat(stats.splitTexts()).isEqualTo(2);
    assertThat(stats.maxPieces()).isGreaterThanOrEqualTo(5);
  }

  @Test
  void wrappingTwiceIsTheSameEmbedder() {
    var once = WindowedEmbedder.over(new Toy(100));
    assertThat(WindowedEmbedder.over(once)).isSameAs(once);
  }
}
