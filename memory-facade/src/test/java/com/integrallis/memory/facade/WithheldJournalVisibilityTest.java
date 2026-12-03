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

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.security.Sensitivity;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Review of #477 (#462, owner decision): the journal line counting records withheld from a recall
 * for clearance is an operator's. Through {@link Memory#journal} and {@link Memory#journalHistory}
 * it is visible only to a reader whose clearance admits the withheld level; the uncleared agent
 * whose recall it counts, and the user at the default clearance, see nothing of it.
 */
class WithheldJournalVisibilityTest {

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          return new float[] {1, 0, 0, 0};
        }

        @Override
        public int dimension() {
          return 4;
        }
      };

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "dana");

  private static boolean mentionsWithheld(List<AdmissionJournal.Entry> lines) {
    return lines.stream().anyMatch(line -> line.detail().contains("withheld"));
  }

  @Test
  void onlyAReaderClearedForTheWithheldLevelSeesTheLine() {
    var lines = new ArrayList<AdmissionJournal.Entry>();
    try (var memory = Memory.builder().embedder(EMBEDDER).build()) {
      memory.engine().admissionJournal(AdmissionJournal.inMemory(lines));
      var user = Principal.user("dana", "acme");
      memory.remember(
          user,
          MemoryRecord.create(
              "m1",
              SCOPE,
              MemoryType.SEMANTIC,
              "Page the on-call at 415-555-0192.",
              Map.of("authority", "HUMAN"),
              Instant.parse("2026-12-01T00:00:00Z")));
      var bot = Principal.agent("bot", "acme", "dana");
      assertThat(memory.recall(bot, SCOPE, "on call", 5)).isEmpty();
      assertThat(lines).anyMatch(line -> line.detail().contains("withheld"));

      assertThat(mentionsWithheld(memory.journal(bot, SCOPE).orElseThrow())).isFalse();
      assertThat(mentionsWithheld(memory.journal(user, SCOPE).orElseThrow())).isFalse();
      assertThat(mentionsWithheld(memory.journalHistory(user, SCOPE, "(read)").orElseThrow()))
          .isFalse();

      var operator = user.withClearance(Sensitivity.CONFIDENTIAL);
      assertThat(mentionsWithheld(memory.journal(operator, SCOPE).orElseThrow())).isTrue();
      assertThat(mentionsWithheld(memory.journalHistory(operator, SCOPE, "(read)").orElseThrow()))
          .isTrue();
    }
  }
}
