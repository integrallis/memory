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

import com.integrallis.models.backend.purejava.gguf.GgufParser;
import com.integrallis.models.backend.purejava.tokenizer.GgufTokenizer;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.util.function.ToIntFunction;
import org.modeljars.ModelJar;
import org.modeljars.ModelJarInstaller;
import org.modeljars.ModelJarRegistry;

/** A verified GGUF tokenizer without an inference backend or generation session. */
public final class ModelTokenizer {
  private ModelTokenizer() {}

  /** Resolves the marker and verifies its artifact before copying the GGUF tokenizer metadata. */
  public static ToIntFunction<String> open(String coordinate) {
    var weights =
        new ModelJarInstaller(ModelJarRegistry.fromClasspath()).install(ModelJar.of(coordinate));
    try (var arena = Arena.ofConfined()) {
      // The tokenizer owns heap strings/arrays; no mapped tensor or metadata buffer escapes.
      var tokenizer = GgufTokenizer.fromMetadata(GgufParser.parse(weights, arena).metadata());
      return text -> tokenizer.encode(text).length;
    } catch (IOException failure) {
      throw new IllegalStateException("could not read projection tokenizer " + coordinate, failure);
    }
  }
}
