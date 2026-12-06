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

import com.integrallis.memory.api.inference.Embedder;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;

/** Deterministic stand-ins for the two models a conversation needs, shared by the session tests. */
final class SessionFixtures {

  private SessionFixtures() {}

  /**
   * A bag-of-words embedder: each lower-cased word lights one of 64 dimensions, so texts that share
   * words are near and texts that share none are orthogonal. Deterministic, with no model weights.
   */
  static Embedder wordEmbedder() {
    return new Embedder() {
      @Override
      public float[] embed(String text) {
        var vector = new float[64];
        for (var word : text.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
          if (!word.isEmpty()) {
            vector[Math.floorMod(word.hashCode(), 64)] += 1;
          }
        }
        var norm = 0.0;
        for (var v : vector) {
          norm += v * v;
        }
        if (norm > 0) {
          for (int i = 0; i < vector.length; i++) {
            vector[i] /= (float) Math.sqrt(norm);
          }
        }
        return vector;
      }

      @Override
      public int dimension() {
        return 64;
      }
    };
  }

  /** A chat model that answers every prompt with the same text and keeps the prompts it saw. */
  static final class RecordingModel implements ChatModel {
    final List<Prompt> prompts = new ArrayList<>();
    private final String answer;

    RecordingModel(String answer) {
      this.answer = answer;
    }

    @Override
    public ChatOptions getOptions() {
      return ToolCallingChatOptions.builder().build();
    }

    @Override
    public ChatResponse call(Prompt prompt) {
      prompts.add(prompt);
      return new ChatResponse(List.of(new Generation(new AssistantMessage(answer))));
    }

    /** The text of the system message of the last prompt, or empty. */
    String lastSystemText() {
      var instructions = prompts.getLast().getInstructions();
      return instructions.stream()
          .filter(
              m -> m.getMessageType() == org.springframework.ai.chat.messages.MessageType.SYSTEM)
          .map(org.springframework.ai.chat.messages.Message::getText)
          .findFirst()
          .orElse("");
    }
  }
}
