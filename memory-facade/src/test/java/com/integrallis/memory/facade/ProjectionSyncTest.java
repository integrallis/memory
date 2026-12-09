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
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.security.AccessMode;
import com.integrallis.memory.api.security.IsolationPolicy;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.core.projection.ProjectionWriteBack.Change;
import com.integrallis.memory.core.projection.ProjectionWriteBack.Kind;
import com.integrallis.memory.security.PiiHandling;
import com.integrallis.memory.security.SecuredMemoryStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The projection's write path through the facade (#15): {@link Memory#syncProjection} turns file
 * edits into admissions as a principal, held to the checks a {@code remember} is, and renders only
 * what the principal may read.
 */
class ProjectionSyncTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Principal SELF = Principal.user("jordan", "acme");

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var v = new float[8];
          v[Math.floorMod(text.hashCode(), 8)] = 1;
          return v;
        }

        @Override
        public int dimension() {
          return 8;
        }
      };

  @TempDir Path dir;

  private final List<AdmissionJournal.Entry> lines = new java.util.ArrayList<>();
  private final Memory memory =
      Memory.builder()
          .embedder(EMBEDDER)
          .admissionJournal(AdmissionJournal.inMemory(lines))
          .build();

  @AfterEach
  void tearDown() {
    memory.close();
  }

  private static MemoryRecord note(MemoryScope scope, String id, String text) {
    return MemoryRecord.create(
        id, scope, MemoryType.SEMANTIC, text, Map.of("authority", "HUMAN"), Instant.now());
  }

  private static void edit(Path file, String from, String to) throws IOException {
    var text = Files.readString(file);
    assertThat(text).contains(from);
    Files.writeString(file, text.replace(from, to));
  }

  private List<AdmissionJournal.Entry> journal() {
    return lines;
  }

  /**
   * The facade's projection policy (#135) reaches the directory a sync writes, as it reaches the
   * served projection: both hold the same capped MEMORY.md and overflow page, and a second sync
   * reads the page as navigation (review of #695).
   */
  @Test
  void aCappedMemorySyncsTheSameCappedIndexItServes() throws IOException {
    try (var capped =
        Memory.builder()
            .embedder(EMBEDDER)
            .projectionPolicy(com.integrallis.memory.core.projection.ProjectionPolicy.capped(1))
            .build()) {
      capped.remember(SELF, note(SCOPE, "deploy-day", "Deploys happen on Tuesdays."));
      capped.remember(SELF, note(SCOPE, "standup", "Standup is at nine."));
      var projection = dir.resolve(".memory");

      var first = capped.syncProjection(SELF, SCOPE, projection);
      var served = capped.projection(SELF, SCOPE);

      assertThat(first.changes()).isEmpty();
      assertThat(Files.readString(projection.resolve("MEMORY.md")))
          .isEqualTo(served.get("MEMORY.md"))
          .contains("[More memories](MORE-0.md)");
      assertThat(Files.readString(projection.resolve("MORE-0.md")))
          .isEqualTo(served.get("MORE-0.md"));
      assertThat(capped.syncProjection(SELF, SCOPE, projection).changes()).isEmpty();
      assertThat(capped.engine().records(SCOPE)).hasSize(2);
    }
  }

  @Test
  void aFirstSyncRendersAndAnEditIsAFileEditAdmissionNamingTheFile() throws IOException {
    memory.remember(SELF, note(SCOPE, "deploy-day", "Deploys happen on Tuesdays."));
    var projection = dir.resolve(".memory");

    var first = memory.syncProjection(SELF, SCOPE, projection);
    edit(projection.resolve("deploy-day.md"), "on Tuesdays", "on Wednesdays");
    var second = memory.syncProjection(SELF, SCOPE, projection);

    assertThat(first.changes()).isEmpty();
    assertThat(second.of(Kind.SUPERSEDED))
        .extracting(Change::recordId)
        .containsExactly("deploy-day");
    var reading = second.of(Kind.SUPERSEDED).getFirst().detail();
    assertThat(memory.engine().get(SCOPE, reading).orElseThrow().content())
        .isEqualTo("Deploys happen on Wednesdays.");
    assertThat(memory.engine().get(SCOPE, "deploy-day").orElseThrow().validity().isOpenValidity())
        .isFalse();
    assertThat(journal())
        .anySatisfy(
            line -> {
              assertThat(line.recordId()).isEqualTo("deploy-day");
              assertThat(line.outcome()).isEqualTo(AdmissionJournal.Outcome.RETIRED);
              assertThat(line.detail()).contains("file:deploy-day.md");
            })
        .anySatisfy(
            line -> {
              assertThat(line.recordId()).isEqualTo(reading);
              assertThat(line.authority())
                  .contains(com.integrallis.memory.api.provenance.WriteAuthority.FILE_EDIT);
            });
    assertThat(projection.resolve("history/deploy-day.md")).exists();
  }

  @Test
  void aCallerThatMayNotActForTheScopeIsRefusedAndNothingIsRendered() {
    var stranger = Principal.user("mallory", "acme");

    assertThatExceptionOfType(SecuredMemoryStore.AccessDeniedException.class)
        .isThrownBy(() -> memory.syncProjection(stranger, SCOPE, dir.resolve(".memory")));
    assertThat(dir.resolve(".memory")).doesNotExist();
  }

  @Test
  void anAgentSeesNeitherAnotherAgentsPrivateMemoryNorRetiresIt() throws IOException {
    memory.secured().isolation(new IsolationPolicy(false, false, true, List.of()));
    var planner = Principal.agent("planner", "acme", "jordan");
    var coder = Principal.agent("coder", "acme", "jordan");
    memory.remember(
        planner, note(SCOPE.withAgent("planner"), "release-plan", "Release is on Friday."));
    var projection = dir.resolve(".memory");

    memory.syncProjection(coder, SCOPE.withAgent("coder"), projection);
    Files.writeString(projection.resolve("coder-note.md"), "The build uses Gradle 9.\n");
    var report = memory.syncProjection(coder, SCOPE.withAgent("coder"), projection);

    assertThat(projection.resolve("release-plan.md")).doesNotExist();
    assertThat(Files.readString(projection.resolve("index.md"))).doesNotContain("release-plan");
    assertThat(report.of(Kind.CREATED)).extracting(Change::recordId).containsExactly("coder-note");
    assertThat(report.of(Kind.RETRACTED)).isEmpty();
    assertThat(memory.engine().get(SCOPE, "release-plan").orElseThrow().validity().isOpenValidity())
        .isTrue();
    assertThat(memory.engine().get(SCOPE, "coder-note").orElseThrow().scope().agentId())
        .contains("coder");
  }

  @Test
  void underAReadOnlyAttachmentADeletionIsRefusedAndRestored() throws IOException {
    memory.remember(SELF, note(SCOPE, "deploy-day", "Deploys happen on Tuesdays."));
    var agent = Principal.agent("planner", "acme", "jordan");
    memory.attach(agent, SCOPE, AccessMode.READ_ONLY);
    var projection = dir.resolve(".memory");
    memory.syncProjection(agent, SCOPE, projection);
    Files.delete(projection.resolve("deploy-day.md"));

    var report = memory.syncProjection(agent, SCOPE, projection);

    assertThat(report.of(Kind.REFUSED)).extracting(Change::recordId).containsExactly("deploy-day");
    assertThat(memory.engine().get(SCOPE, "deploy-day").orElseThrow().validity().isOpenValidity())
        .isTrue();
    assertThat(projection.resolve("deploy-day.md")).exists();
  }

  @Test
  void aRejectingPiiPolicyRefusesANewFileCarryingPii() throws IOException {
    try (var rejecting =
        Memory.builder().embedder(EMBEDDER).piiHandling(PiiHandling.REJECT).build()) {
      var projection = dir.resolve(".memory");
      rejecting.syncProjection(SELF, SCOPE, projection);
      Files.writeString(
          projection.resolve("riley.md"), "Riley is reachable at riley@example.com.\n");

      var report = rejecting.syncProjection(SELF, SCOPE, projection);

      assertThat(report.of(Kind.REFUSED)).extracting(Change::path).containsExactly("riley.md");
      assertThat(rejecting.engine().records(SCOPE)).isEmpty();
      assertThat(projection.resolve("riley.md")).exists();
    }
  }
}
