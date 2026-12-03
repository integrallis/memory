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
package com.integrallis.memory.facade;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.WorkingMemory;
import com.integrallis.memory.api.security.AccessMode;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.security.SecuredMemoryStore;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #157: working-memory writes go through the caller's principal, as long-term writes do. A
 * read-only attachment refuses an append and a clear; a principal of another user or another tenant
 * cannot touch the session at all; the session's own user, and an agent acting for them, can. Each
 * refusal leaves the transcript as it was.
 */
class WorkingMemoryPrincipalTest {

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[8];
          vector[Math.floorMod(text.hashCode(), 8)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 8;
        }
      };

  private static final MemoryScope SESSION = MemoryScope.of("acme", "jordan").withSession("s-1");
  private static final Principal JORDAN = Principal.user("jordan", "acme");

  private final Memory memory = Memory.builder().embedder(EMBEDDER).build();

  @AfterEach
  void close() {
    memory.close();
  }

  private static MemoryMessage turn(String text) {
    return MemoryMessage.of(MemoryMessage.Role.USER, text, Instant.now());
  }

  private List<String> transcript() {
    return memory.session(JORDAN, SESSION).map(WorkingMemory::messages).orElse(List.of()).stream()
        .map(MemoryMessage::content)
        .toList();
  }

  @Test
  void theSessionsOwnUserAndAnAgentActingForThemMayWrite() {
    memory.append(JORDAN, SESSION, turn("hello"));
    memory.append(Principal.agent("helper", "acme", "jordan"), SESSION, turn("from the agent"));

    assertThat(transcript()).containsExactly("hello", "from the agent");

    memory.clearSession(JORDAN, SESSION);
    assertThat(memory.session(JORDAN, SESSION)).isEmpty();
  }

  @Test
  void aReadOnlyAttachmentRefusesAnAppendAndAClear() {
    memory.append(JORDAN, SESSION, turn("hello"));
    memory.attach(JORDAN, MemoryScope.of("acme", "jordan"), AccessMode.READ_ONLY);

    assertThatThrownBy(() -> memory.append(JORDAN, SESSION, turn("injected")))
        .isInstanceOf(SecuredMemoryStore.ReadOnlyAttachmentException.class);
    assertThatThrownBy(() -> memory.clearSession(JORDAN, SESSION))
        .isInstanceOf(SecuredMemoryStore.ReadOnlyAttachmentException.class);

    assertThat(transcript()).containsExactly("hello");
  }

  @Test
  void anotherUserCannotAppendToOrClearTheSession() {
    memory.append(JORDAN, SESSION, turn("hello"));
    var mallory = Principal.user("mallory", "acme");

    assertThatThrownBy(() -> memory.append(mallory, SESSION, turn("injected")))
        .isInstanceOf(SecuredMemoryStore.AccessDeniedException.class);
    assertThatThrownBy(() -> memory.clearSession(mallory, SESSION))
        .isInstanceOf(SecuredMemoryStore.AccessDeniedException.class);
    assertThatThrownBy(() -> memory.session(mallory, SESSION))
        .isInstanceOf(SecuredMemoryStore.AccessDeniedException.class);

    assertThat(transcript()).containsExactly("hello");
  }

  @Test
  void theSameUserIdInAnotherTenantCannotAppendToOrClearTheSession() {
    memory.append(JORDAN, SESSION, turn("hello"));
    var otherTenant = Principal.user("jordan", "globex");

    assertThatThrownBy(() -> memory.append(otherTenant, SESSION, turn("injected")))
        .isInstanceOf(SecuredMemoryStore.AccessDeniedException.class);
    assertThatThrownBy(() -> memory.clearSession(otherTenant, SESSION))
        .isInstanceOf(SecuredMemoryStore.AccessDeniedException.class);

    assertThat(transcript()).containsExactly("hello");
  }

  @Test
  void anAgentActingForAnotherUserCannotAppendToOrClearTheSession() {
    memory.append(JORDAN, SESSION, turn("hello"));
    var strayAgent = Principal.agent("helper", "acme", "mallory");

    assertThatThrownBy(() -> memory.append(strayAgent, SESSION, turn("injected")))
        .isInstanceOf(SecuredMemoryStore.AccessDeniedException.class);
    assertThatThrownBy(() -> memory.clearSession(strayAgent, SESSION))
        .isInstanceOf(SecuredMemoryStore.AccessDeniedException.class);

    assertThat(transcript()).containsExactly("hello");
  }
}
