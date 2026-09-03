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
package com.integrallis.memory.workbench.compat;

import com.integrallis.memory.workbench.MemoryRig;
import com.integrallis.models.api.SamplingOptions;
import com.integrallis.models.runtime.chat.ChatMessage;
import com.integrallis.models.runtime.chat.ChatTemplate;
import java.util.List;

/** One templated instruction call against the rig's in-process model. */
final class ChatCompletions {

  private final MemoryRig rig;

  ChatCompletions(MemoryRig rig) {
    this.rig = rig;
  }

  String complete(String instruction, int maxTokens) {
    var prompt =
        ChatTemplate.CHATML.render(
            List.of(
                ChatMessage.system("You are a precise assistant. Follow the instructions exactly."),
                ChatMessage.user(instruction)));
    return rig.chatModel()
        .generate(
            prompt,
            SamplingOptions.builder()
                .temperature(0.0f)
                .maxTokens(maxTokens)
                .stopSequence("<|im_end|>")
                .build());
  }
}
