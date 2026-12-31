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
package com.integrallis.memory.spring.ai.session;

import com.integrallis.memory.inference.ChatModel;
import com.integrallis.memory.inference.LocalChatModel;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.session.compaction.ChatModelSummarizer;
import org.springframework.ai.session.compaction.CompactionSummarizer;
import org.springframework.ai.session.compaction.SummaryRequest;

/**
 * Spring AI's compaction prompt and failure semantics, backed only by an in-process ModelJars
 * runtime. The model is opened on the first summary and closed with this component. Calls and
 * shutdown are serialized so a session cannot close another session's active generation.
 *
 * <p>There is no hosted fallback. A failed or empty completion leaves Spring AI's active view
 * unchanged. Producer metadata describes the selected runtime; it grants no authority and is not an
 * attestation of summary faithfulness.
 */
public final class LocalSessionSummarizer implements CompactionSummarizer, AutoCloseable {
  /** The actual runtime model id, including its marker coordinate. */
  public static final String MODEL = "memory.summary.model";

  /** The actual backend and prompt-template route. */
  public static final String ROUTE = "memory.summary.route";

  /** The context bound, in tokens, the local model is opened under unless the builder sets one. */
  public static final int DEFAULT_MAX_CONTEXT_LENGTH = 8192;

  /** The generated-token cap unless the builder sets one, as the auto-configuration's default. */
  public static final int DEFAULT_MAX_TOKENS = 512;

  private final Supplier<? extends ChatModel> opener;
  private final int maxContextLength;
  private final ChatModelSummarizer delegate;
  private ChatModel model;
  private boolean closed;

  /**
   * Builds a lazy local summarizer. A model's catalog qualification does not itself establish
   * dialogue-summary quality; select the coordinate using a recorded dialogue evaluation.
   *
   * <p>The model's context is bounded to {@value #DEFAULT_MAX_CONTEXT_LENGTH} tokens; {@link
   * #builder(String)} sets another bound.
   *
   * @param coordinate {@code modeljars:group:artifact:version}
   * @param maxTokens maximum generated tokens, 1 through 4096
   */
  public LocalSessionSummarizer(String coordinate, int maxTokens) {
    this(coordinate, maxTokens, DEFAULT_MAX_CONTEXT_LENGTH, LocalChatModel::open);
  }

  private LocalSessionSummarizer(
      String coordinate, int maxTokens, int maxContextLength, LocalLoad load) {
    this(localOpener(coordinate, maxContextLength, load), maxTokens, maxContextLength);
  }

  /**
   * How the local model is loaded: {@link LocalChatModel#open(String, int, int)}. A seam so a test
   * can see the bound the load itself receives, not only what the getter reports.
   */
  @FunctionalInterface
  interface LocalLoad {
    ChatModel open(String coordinate, int batch, int maxContextLength);
  }

  LocalSessionSummarizer(Supplier<? extends ChatModel> opener, int maxTokens) {
    this(opener, maxTokens, DEFAULT_MAX_CONTEXT_LENGTH);
  }

  private LocalSessionSummarizer(
      Supplier<? extends ChatModel> opener, int maxTokens, int maxContextLength) {
    this.opener = Objects.requireNonNull(opener, "opener");
    this.maxContextLength = maxContextLength;
    if (maxTokens < 1 || maxTokens > 4096) {
      throw new IllegalArgumentException("summary maxTokens must be 1..4096");
    }
    this.delegate =
        ChatModelSummarizer.builder(
                prompt -> {
                  if (model == null)
                    model = Objects.requireNonNull(this.opener.get(), "local runtime");
                  var text =
                      model.complete(
                          prompt.getSystemMessage().getText(),
                          prompt.getUserMessage().getText(),
                          maxTokens);
                  return new ChatResponse(
                      List.of(new Generation(new AssistantMessage(text == null ? "" : text))));
                })
            .chatOptions(ChatOptions.builder().temperature(0.0).maxTokens(maxTokens).build())
            .build();
  }

  private static Supplier<ChatModel> localOpener(
      String coordinate, int maxContextLength, LocalLoad load) {
    Objects.requireNonNull(load, "load");
    Objects.requireNonNull(coordinate, "coordinate");
    if (!coordinate.matches("modeljars:[A-Za-z0-9_.-]+:[A-Za-z0-9_.-]+:[A-Za-z0-9_.+-]+")) {
      throw new IllegalArgumentException("summary model must be modeljars:group:artifact:version");
    }
    if (maxContextLength < 1) {
      throw new IllegalArgumentException(
          "summary maxContextLength must be positive: " + maxContextLength);
    }
    // Bounded for this load only (models#392): the application's other local models keep theirs.
    return () -> load.open(coordinate, 1, maxContextLength);
  }

  /**
   * A builder for the local summarizer of {@code coordinate}.
   *
   * @param coordinate {@code modeljars:group:artifact:version}
   */
  public static Builder builder(String coordinate) {
    return new Builder(coordinate);
  }

  /** The context bound, in tokens, the local model is opened under. */
  public int maxContextLength() {
    return maxContextLength;
  }

  /** Builds a {@link LocalSessionSummarizer}. */
  public static final class Builder {
    private final String coordinate;
    private int maxTokens = DEFAULT_MAX_TOKENS;
    private int maxContextLength = DEFAULT_MAX_CONTEXT_LENGTH;
    private LocalLoad load = LocalChatModel::open;

    private Builder(String coordinate) {
      this.coordinate = Objects.requireNonNull(coordinate, "coordinate");
    }

    /**
     * Maximum generated tokens, 1 through 4096; {@value LocalSessionSummarizer#DEFAULT_MAX_TOKENS}
     * by default.
     */
    public Builder maxTokens(int value) {
      maxTokens = value;
      return this;
    }

    /**
     * The local model's context bound in tokens, passed with its own load ({@code
     * ModelLoadOptions.maxContextLength}, models#392); {@value
     * LocalSessionSummarizer#DEFAULT_MAX_CONTEXT_LENGTH} by default.
     */
    public Builder maxContextLength(int tokens) {
      if (tokens < 1) {
        throw new IllegalArgumentException("summary maxContextLength must be positive: " + tokens);
      }
      maxContextLength = tokens;
      return this;
    }

    /** Replaces the real load, for a test that must see what the load receives. */
    Builder load(LocalLoad value) {
      load = Objects.requireNonNull(value, "load");
      return this;
    }

    /** The summarizer; its model opens on the first summary. */
    public LocalSessionSummarizer build() {
      return new LocalSessionSummarizer(coordinate, maxTokens, maxContextLength, load);
    }
  }

  @Override
  public synchronized List<Message> summarize(SummaryRequest request) {
    if (closed) throw new IllegalStateException("local session summarizer is closed");
    Objects.requireNonNull(request, "request");
    var messages = delegate.summarize(request);
    if (messages.isEmpty()) return List.of();
    var provenance = Map.<String, Object>of(MODEL, model.id(), ROUTE, model.route());
    return messages.stream()
        .map(
            message ->
                message.getMessageType() == MessageType.ASSISTANT
                    ? (Message)
                        AssistantMessage.builder()
                            .content(message.getText())
                            .properties(provenance)
                            .build()
                    : message)
        .toList();
  }

  @Override
  public synchronized void close() {
    if (closed) return;
    closed = true;
    if (model instanceof AutoCloseable owned) {
      try {
        owned.close();
      } catch (Exception e) {
        throw new IllegalStateException("cannot close local session summarizer", e);
      }
    }
  }
}
