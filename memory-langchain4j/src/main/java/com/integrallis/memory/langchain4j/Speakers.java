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
package com.integrallis.memory.langchain4j;

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.Authorship;
import com.integrallis.memory.api.security.Principal;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;

/**
 * Who a user turn an adapter stores is attributed to (#460), the stamp author-scoped erasure
 * selects by. It comes only from the adapter's configuration: the speaker hook the application set
 * ({@code speaker}), given the memory id and the message; or the scope's subject, when the
 * application declared that each conversation is that one person's ({@code speakerIsScopeSubject}).
 * With neither, the turn is not stamped, and author erasure refuses the partition rather than
 * guess: a shared scope stamped as its subject would attribute every speaker's words to the
 * channel. Never from the message's own fields unless the application's hook chooses to read them.
 * The principal is a host application's, not a credential's, so the stamp says it was asserted.
 */
final class Speakers {
  private Speakers() {}

  /**
   * The authorship keys for {@code message}, a turn of {@code scope}: empty for a non-user turn,
   * and when neither a hook nor {@code subjectSpeaks} is configured.
   */
  static Map<String, String> authorship(
      BiFunction<Object, UserMessage, Principal> speaker,
      boolean subjectSpeaks,
      Object memoryId,
      MemoryScope scope,
      ChatMessage message) {
    if (!(message instanceof UserMessage user) || (speaker == null && !subjectSpeaks)) {
      return Map.of();
    }
    var principal =
        speaker == null
            ? Principal.user(scope.scopeId(), scope.tenantId())
            : Objects.requireNonNull(
                speaker.apply(memoryId, user), "the speaker hook answered no principal");
    if (!principal.tenantId().equals(scope.tenantId())) {
      throw new IllegalArgumentException(
          "the speaker hook named a principal of tenant '"
              + principal.tenantId()
              + "' for a conversation of tenant '"
              + scope.tenantId()
              + "'");
    }
    return Authorship.of(principal);
  }

  /** Refuses a builder given both a speaker hook and the single-person declaration. */
  static void requireOneSource(Object speaker, boolean subjectSpeaks) {
    if (speaker != null && subjectSpeaks) {
      throw new IllegalStateException(
          "set either a speaker hook or speakerIsScopeSubject(), not both");
    }
  }
}
