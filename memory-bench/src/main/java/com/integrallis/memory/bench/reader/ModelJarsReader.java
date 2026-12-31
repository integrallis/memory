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
package com.integrallis.memory.bench.reader;

import com.integrallis.memory.inference.LocalChatModel;
import com.integrallis.memory.inference.ModelJarsEmbedder;
import com.integrallis.models.api.SamplingOptions;
import com.integrallis.models.api.StopReason;
import com.integrallis.models.runtime.TextGenerationSession;
import com.integrallis.models.runtime.chat.ChatMessage;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.modeljars.ModelJar;
import org.modeljars.ModelJarRuntime;
import org.modeljars.ModelJars;
import org.modeljars.ModelLoadOptions;

/**
 * The local reader's model, opened through ModelJars exactly as memory's own local stages open one
 * ({@link LocalChatModel}, #134): {@link ModelJars#openRuntime(ModelJar, ModelLoadOptions)} selects
 * the qualified artifact and backend, and the prompt is rendered with the chat template that
 * qualification proved. Where this differs from {@link LocalChatModel} it is because an
 * OpenAI-compatible request carries more than a system and a user message: the whole message list
 * is rendered, and the request's temperature, top-p, budget, seed and stop sequences are the
 * sampling options.
 *
 * <p>The runtime's sampling defaults are not OpenAI's ({@code SamplingOptions.Builder.build}
 * defaults top-p to 0.9 and top-k to 40), so both are always set: top-p to the request's value
 * (OpenAI's default 1 when absent) and top-k to the vocabulary size, which leaves top-k inactive as
 * an OpenAI endpoint has none. Completions are serialized: one loaded model, one session per call.
 */
public final class ModelJarsReader implements ReaderBackend {

  // As LocalChatModel: a reasoning model may emit its scratchpad even under a no-think template.
  private static final Pattern THINKING = Pattern.compile("(?s)^\\s*<think>.*?</think>\\s*");

  private final String coordinate;
  private final ModelJarRuntime runtime;
  private final int maxContextLength;
  private final Object serial = new Object();

  private ModelJarsReader(String coordinate, ModelJarRuntime runtime, int maxContextLength) {
    this.coordinate = coordinate;
    this.runtime = runtime;
    this.maxContextLength = maxContextLength;
  }

  /**
   * Opens a generation model by its marker coordinate ({@code modeljars:} prefix optional), with no
   * context bound of the reader's own.
   *
   * @param configured the coordinate
   * @return the reader
   */
  public static ModelJarsReader open(String configured) {
    return open(configured, ModelLoadOptions.UNBOUNDED_CONTEXT);
  }

  /**
   * Opens a generation model with its context bounded for this runtime only ({@link
   * ModelLoadOptions#maxContextLength()}, models#357, #392).
   *
   * @param configured the coordinate
   * @param maxContextLength the bound in tokens, or {@link ModelLoadOptions#UNBOUNDED_CONTEXT}
   * @return the reader
   */
  public static ModelJarsReader open(String configured, int maxContextLength) {
    var coordinate = strip(configured);
    var options = ModelLoadOptions.builder();
    if (maxContextLength != ModelLoadOptions.UNBOUNDED_CONTEXT) {
      options.maxContextLength(maxContextLength);
    }
    try {
      return new ModelJarsReader(
          coordinate,
          ModelJars.openRuntime(ModelJar.of(coordinate), options.build()),
          maxContextLength);
    } catch (OutOfMemoryError e) {
      throw outOfHeap("opening", coordinate, e);
    }
  }

  /**
   * Opens an embedding model by its marker coordinate ({@code modeljars:} prefix optional), through
   * memory's own {@link ModelJarsEmbedder}.
   *
   * @param configured the coordinate
   * @return the embedding model
   */
  public static ReaderBackend.Embeddings openEmbeddings(String configured) {
    var coordinate = strip(configured);
    var embedder = ModelJarsEmbedder.open(coordinate);
    return new ReaderBackend.Embeddings() {
      @Override
      public String id() {
        return coordinate;
      }

      @Override
      public Map<String, Object> describe() {
        var out = new LinkedHashMap<String, Object>();
        out.put("coordinate", coordinate);
        out.put("kind", "embedding");
        out.put("dimension", embedder.dimension());
        out.put("modeljars_jar", jarOf(ModelJars.class));
        return out;
      }

      @Override
      public List<float[]> embedAll(List<String> inputs) {
        return embedder.embedAll(inputs);
      }

      @Override
      public void close() {
        embedder.close();
      }
    };
  }

  private static String strip(String configured) {
    var coordinate =
        configured != null && configured.startsWith(LocalChatModel.PREFIX)
            ? configured.substring(LocalChatModel.PREFIX.length())
            : configured;
    if (coordinate == null || coordinate.isBlank()) {
      throw new IllegalArgumentException("a local model needs a ModelJars marker coordinate");
    }
    return coordinate.strip();
  }

  @Override
  public String id() {
    return coordinate;
  }

  /**
   * {@code modeljars/<backend> template=<chat template>}, read from the qualification ModelJars
   * selected the runtime by, as {@link LocalChatModel#route()} reports it.
   *
   * @return the route
   */
  public String route() {
    var qualification = runtime.executionQualification();
    return "modeljars/" + qualification.backend() + " template=" + qualification.promptTemplate();
  }

  @Override
  public Map<String, Object> describe() {
    var out = new LinkedHashMap<String, Object>();
    out.put("coordinate", coordinate);
    out.put("kind", "chat");
    out.put("runtime", route());
    out.put("modeljars_jar", jarOf(ModelJars.class));
    out.put("models_runtime_jar", jarOf(TextGenerationSession.class));
    out.put(
        "maxContextLength",
        maxContextLength == ModelLoadOptions.UNBOUNDED_CONTEXT
            ? "unbounded"
            : Integer.toString(maxContextLength));
    out.put("contextCapacity", runtime.contextWindow().capacity());
    return out;
  }

  @Override
  public Completion complete(ChatRequest request) {
    synchronized (serial) {
      var messages = request.messages().stream().map(ModelJarsReader::message).toList();
      var prompt = runtime.chatTemplate().render(messages);
      var options =
          SamplingOptions.builder()
              .temperature((float) request.temperature())
              .topP((float) request.topP())
              .topK(runtime.tokenizer().vocabSize())
              .maxTokens(request.maxTokens())
              .stopSequences(request.stop());
      if (request.seed() != null) {
        options.seed(request.seed());
      }
      String text;
      int promptTokens;
      int completionTokens;
      StopReason stopReason;
      try (var session = runtime.openGenerationSession()) {
        text = session.generate(prompt, options.build());
        var metrics = session.lastGenerationMetrics();
        promptTokens = metrics.usage().promptTokens();
        completionTokens = metrics.usage().completionTokens();
        stopReason = metrics.stopReason().orElse(null);
      } catch (OutOfMemoryError e) {
        throw outOfHeap("running a session on", coordinate, e);
      }
      var thinking = THINKING.matcher(text);
      boolean stripped = thinking.find();
      if (stripped) {
        text = text.substring(thinking.end());
      }
      return new Completion(
          text,
          promptTokens,
          completionTokens,
          finishReason(stopReason, completionTokens, request.maxTokens()),
          stopReason == null ? null : stopReason.name(),
          stripped);
    }
  }

  /**
   * OpenAI's {@code finish_reason} for the runtime's stop reason: {@code length} when the budget
   * ended it, {@code stop} otherwise. With no reported reason, a completion that used its whole
   * budget is {@code length}.
   */
  static String finishReason(StopReason reason, int completionTokens, int maxTokens) {
    if (reason == null) {
      return completionTokens >= maxTokens ? "length" : "stop";
    }
    return reason == StopReason.MAX_TOKENS ? "length" : "stop";
  }

  private static ChatMessage message(ChatRequest.Turn turn) {
    return switch (turn.role()) {
      case "system" -> ChatMessage.system(turn.content());
      case "assistant" -> ChatMessage.assistant(turn.content());
      default -> ChatMessage.user(turn.content());
    };
  }

  /** The file name of the jar a class was loaded from: the version that ran, not the one pinned. */
  static String jarOf(Class<?> type) {
    try {
      var source = type.getProtectionDomain().getCodeSource();
      if (source == null || source.getLocation() == null) {
        return "not recorded";
      }
      var name = Path.of(source.getLocation().toURI()).getFileName();
      return name == null ? "not recorded" : name.toString();
    } catch (java.net.URISyntaxException | SecurityException e) {
      return "not recorded";
    }
  }

  private static IllegalStateException outOfHeap(
      String doing, String coordinate, OutOfMemoryError e) {
    return new IllegalStateException(
        "ran out of Java heap "
            + doing
            + " the local model "
            + coordinate
            + "; bound the session's context with --max-context 8192 (models#357) or give the JVM"
            + " more heap",
        e);
  }

  @Override
  public void close() {
    runtime.close();
  }
}
