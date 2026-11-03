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

import com.integrallis.models.api.SamplingOptions;
import com.integrallis.models.runtime.chat.ChatMessage;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import org.modeljars.ModelJarRuntime;
import org.modeljars.ModelJars;

/**
 * A local text-generation model from ModelJars, as the system-plus-user completion the memory's
 * extractors and summarizer need (#134): no hosted call, no key, no network after the artifact is
 * resolved.
 *
 * <p>Opened through {@link ModelJars#openRuntime(String)}, so the artifact is the qualified one and
 * the prompt is rendered with the chat template its qualification proved. Decoding is greedy
 * (temperature 0) so a memory extracted twice from the same text is the same memory. Calls are
 * serialized: one loaded model, one context, reset per call.
 */
public final class LocalChatModel implements ChatModel, AutoCloseable {

  /** The prefix a configured model id carries to select a local ModelJars model. */
  public static final String PREFIX = "modeljars:";

  // A reasoning model may emit its scratchpad even under a no-think template; it is not output.
  private static final Pattern THINKING = Pattern.compile("(?s)^\\s*<think>.*?</think>\\s*");

  private final String coordinate;
  private final ModelJarRuntime runtime;
  private final AtomicInteger calls = new AtomicInteger();
  private final AtomicInteger strippedThinking = new AtomicInteger();

  private LocalChatModel(String coordinate, ModelJarRuntime runtime) {
    this.coordinate = coordinate;
    this.runtime = runtime;
  }

  /**
   * Opens the model a configured id names: {@code modeljars:<marker coordinate>} or the bare
   * coordinate.
   */
  public static LocalChatModel open(String configured) {
    Objects.requireNonNull(configured, "configured");
    var coordinate =
        configured.startsWith(PREFIX) ? configured.substring(PREFIX.length()) : configured;
    if (coordinate.isBlank()) {
      throw new IllegalArgumentException("a local model needs a ModelJars marker coordinate");
    }
    return new LocalChatModel(coordinate, ModelJars.openRuntime(coordinate));
  }

  /** Whether a configured model id selects a local ModelJars model. */
  public static boolean isLocal(String configured) {
    return configured != null && configured.startsWith(PREFIX);
  }

  @Override
  public String id() {
    return PREFIX + coordinate;
  }

  @Override
  public synchronized String complete(String system, String user, int maxTokens) {
    calls.incrementAndGet();
    var prompt =
        runtime.chatTemplate().render(List.of(ChatMessage.system(system), ChatMessage.user(user)));
    var options =
        SamplingOptions.builder()
            .temperature(0)
            .maxTokens(maxTokens > 0 ? maxTokens : 1024)
            .build();
    String text;
    try (var session = runtime.openGenerationSession()) {
      text = session.generate(prompt, options);
    }
    var thinking = THINKING.matcher(text);
    if (thinking.find()) {
      strippedThinking.incrementAndGet();
      text = text.substring(thinking.end());
    }
    return text;
  }

  /** Completions served so far. */
  public int calls() {
    return calls.get();
  }

  /** Completions that began with a reasoning block, which was removed from the output. */
  public int strippedThinking() {
    return strippedThinking.get();
  }

  @Override
  public void close() {
    runtime.close();
  }
}
