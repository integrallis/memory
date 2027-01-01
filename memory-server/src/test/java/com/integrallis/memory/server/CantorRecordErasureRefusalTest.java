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
package com.integrallis.memory.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.server.api.ErasureRestoreGuard;
import com.integrallis.memory.server.cantor.CantorModel;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/**
 * #460, a refusal kept by design: with a CANTOR model configured, its receipts keep the requests
 * sent for a segment (documents, questions, evidence) with no author or source-record link, so
 * author erasure cannot tell which are the author's. It refuses before anything is frozen or
 * deleted, naming why; without CANTOR the same erasure proceeds.
 */
class CantorRecordErasureRefusalTest {

  private static final MemoryScope SHARED = MemoryScope.of("acme", "channel");
  private static final Principal OWNER = Principal.user("channel", "acme");
  private static final Instant AT = Instant.parse("2026-12-31T00:00:00Z");

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          return new float[] {1, 0};
        }

        @Override
        public int dimension() {
          return 2;
        }
      };

  private static void seed(Memory memory) {
    memory
        .engine()
        .remember(
            MemoryRecord.create(
                "dana-record",
                SHARED,
                MemoryType.SEMANTIC,
                "Dana's words",
                Map.of("author", "dana"),
                AT),
            new float[] {1, 0});
  }

  @Test
  void aConfiguredCantorModelRefusesAuthorErasureNamingItsReceipts() {
    try (var memory = Memory.builder().embedder(EMBEDDER).purgeScheduling(false).build()) {
      seed(memory);
      var beans = new StaticListableBeanFactory();
      beans.addBean("cantor", (CantorModel) (stage, request) -> Map.of());
      new ErasureRestoreGuard(memory, beans.getBeanProvider(CantorModel.class));
      assertThatThrownBy(
              () -> memory.eraseRecords(OWNER, SHARED, "dana", Optional.empty(), "offboard"))
          .isInstanceOf(UnsupportedOperationException.class)
          .hasMessageContaining("CANTOR model receipts");
      assertThat(memory.erasurePurge().entries()).isEmpty();
      assertThat(memory.engine().records(SHARED))
          .extracting(MemoryRecord::id)
          .contains("dana-record");
    }
  }

  @Test
  void withoutCantorTheSameErasureProceeds() {
    try (var memory = Memory.builder().embedder(EMBEDDER).purgeScheduling(false).build()) {
      seed(memory);
      new ErasureRestoreGuard(
          memory, new StaticListableBeanFactory().getBeanProvider(CantorModel.class));
      memory.eraseRecords(OWNER, SHARED, "dana", Optional.empty(), "offboard");
      assertThat(memory.engine().records(SHARED)).isEmpty();
    }
  }
}
