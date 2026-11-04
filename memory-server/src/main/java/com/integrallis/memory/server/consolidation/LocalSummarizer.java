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
package com.integrallis.memory.server.consolidation;

import com.integrallis.memory.api.inference.Summarizer;
import com.integrallis.memory.inference.ChatModel;
import java.util.List;
import java.util.Objects;

/**
 * Summarization on a local model (#134), with {@link OpenAiSummarizer}'s instruction and message
 * shape, so the prompt does not change with the model.
 */
public final class LocalSummarizer implements Summarizer, AutoCloseable {

  private final ChatModel model;

  public LocalSummarizer(ChatModel model) {
    this.model = Objects.requireNonNull(model, "model");
  }

  /** What answers: {@code modeljars:<coordinate>}. */
  public String model() {
    return model.id();
  }

  /** Where summarization runs: the model's {@link ChatModel#route()}. */
  public String route() {
    return model.route();
  }

  @Override
  public String summarize(List<String> texts, String instruction) {
    return model.complete(
        OpenAiSummarizer.SYSTEM + instruction, String.join(OpenAiSummarizer.SEPARATOR, texts), 0);
  }

  @Override
  public void close() throws Exception {
    if (model instanceof AutoCloseable closeable) {
      closeable.close();
    }
  }
}
