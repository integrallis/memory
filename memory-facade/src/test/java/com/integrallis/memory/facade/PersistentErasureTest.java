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
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.store.embedded.FileDocumentStore;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #317: a {@link Memory} built {@link Memory.Builder#persistentIn persistentIn} a directory, with
 * its attachments log and a file journal in the same directory, leaves none of an erased segment's
 * content in any file there: not the long-term memory, not the session turn, not the staged memory.
 * Every file is scanned as raw bytes in every encoding {@link DiskScan} knows. Another segment's
 * content survives in the same files and reopens intact.
 */
class PersistentErasureTest {

  @TempDir Path directory;

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final MemoryScope RILEY = MemoryScope.of("acme", "riley");
  private static final Principal JORDAN_SELF = Principal.user("jordan", "acme");
  private static final Principal RILEY_SELF = Principal.user("riley", "acme");

  private static final String ERASED_MEMORY = "Quillfeather7Z9 keeps a zebra called Marmalade41";
  private static final String ERASED_TURN = "Zanzibarite88 said the vault code is 0451";
  private static final String ERASED_STAGED = "Wolframgate913 is allergic to penicillin";
  private static final String KEPT_MEMORY = "Brightwater22 keeps a heron called Juniper77";
  private static final String KEPT_TURN = "Copperfield55 said the gate code is 9081";
  private static final String KEPT_STAGED = "Saffronvale274 is allergic to latex";

  /** Near-orthogonal vectors per text, so no two memories are near-duplicates. */
  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var random = new java.util.Random(text.hashCode());
          var vector = new float[32];
          for (var i = 0; i < vector.length; i++) {
            vector[i] = (float) random.nextGaussian();
          }
          return vector;
        }

        @Override
        public int dimension() {
          return 32;
        }
      };

  private Memory open(AdmissionJournal journal) {
    var memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .persistentIn(directory)
            .attachmentStore(new FileDocumentStore(directory.resolve("attachments.log")))
            .build();
    memory.engine().admissionJournal(journal);
    memory.reindexAll();
    return memory;
  }

  private static MemoryRecord record(Memory memory, MemoryScope scope, String id, String text) {
    return MemoryRecord.create(
        id,
        scope,
        MemoryType.SEMANTIC.id(),
        text,
        Map.of("predicate", "note", "authority", "HUMAN"),
        memory.now());
  }

  private static void write(
      Memory memory,
      Principal who,
      MemoryScope scope,
      String memoryText,
      String turn,
      String staged) {
    memory.remember(who, record(memory, scope, scope.scopeId() + "-m", memoryText));
    var session = scope.withSession("chat-1");
    memory.append(who, session, MemoryMessage.user(turn, memory.now()));
    memory
        .sessions()
        .stage(session, record(memory, session, scope.scopeId() + "-s", staged), memory.now());
  }

  @Test
  void anErasedSegmentLeavesNoBytesInAnyFileAndTheOtherSegmentReopensIntact() throws Exception {
    var journalFile = directory.resolve("journal.ndjson");
    try (var journal = AdmissionJournal.toFile(journalFile);
        var memory = open(journal)) {
      write(memory, JORDAN_SELF, JORDAN, ERASED_MEMORY, ERASED_TURN, ERASED_STAGED);
      write(memory, RILEY_SELF, RILEY, KEPT_MEMORY, KEPT_TURN, KEPT_STAGED);
      for (var text : List.of(ERASED_MEMORY, ERASED_TURN, ERASED_STAGED)) {
        assertThat(DiskScan.find(directory, text)).as("before erasure: %s", text).isNotEmpty();
      }

      memory.erase(JORDAN_SELF, JORDAN, "DSAR-317");

      var left = new LinkedHashMap<String, List<String>>();
      for (var text : List.of(ERASED_MEMORY, ERASED_TURN, ERASED_STAGED)) {
        left.put(text, DiskScan.find(directory, text));
      }
      assertThat(left).as("after erasure").allSatisfy((text, hits) -> assertThat(hits).isEmpty());
      for (var text : List.of(KEPT_MEMORY, KEPT_TURN, KEPT_STAGED)) {
        assertThat(DiskScan.find(directory, text)).as("kept: %s", text).isNotEmpty();
      }
    }

    try (var journal = AdmissionJournal.toFile(journalFile);
        var memory = open(journal)) {
      assertThat(memory.engine().records(RILEY))
          .extracting(MemoryRecord::content)
          .containsExactly(KEPT_MEMORY);
      assertThat(memory.recall(RILEY_SELF, RILEY, KEPT_MEMORY, 5))
          .extracting(MemoryRecord::content)
          .contains(KEPT_MEMORY);
      var session = memory.session(RILEY_SELF, RILEY.withSession("chat-1")).orElseThrow();
      assertThat(session.staged()).extracting(MemoryRecord::content).containsExactly(KEPT_STAGED);
      assertThat(memory.engine().records(JORDAN)).isEmpty();
      assertThat(memory.session(JORDAN_SELF, JORDAN.withSession("chat-1"))).isEmpty();
    }
  }
}
