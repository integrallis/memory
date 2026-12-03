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
package com.integrallis.memory.spring.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.projection.Projection;
import com.integrallis.memory.core.projection.ProjectionWriteBack;
import com.integrallis.memory.core.projection.ProjectionWriteBack.Kind;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springaicommunity.agent.tools.AutoMemoryTools;

/**
 * #16: Spring AI's {@code AutoMemoryTools} (spring-ai-agent-utils 0.13.0, unmodified) pointed at a
 * projection. Each of its six tools — MemoryView, MemoryCreate, MemoryStrReplace, MemoryInsert,
 * MemoryDelete, MemoryRename — is called as an agent would call it, then the write path runs with
 * {@code AGENT_TOOL}, and the store's state is asserted: the tools write files, the store decides.
 */
class AutoMemoryToolsCompatibilityTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T09:00:00Z");
  private static final Instant NOW = Instant.parse("2026-05-01T12:00:00Z");

  @TempDir Path dir;
  private final List<AdmissionJournal.Entry> lines = new ArrayList<>();
  private MemoryStore store;
  private AutoMemoryTools tools;

  @BeforeEach
  void setUp() throws IOException {
    store =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(3),
            null,
            RetrievalSettings.defaults().semanticOnly());
    store.admissionJournal(AdmissionJournal.inMemory(lines));
    seed("testing-style", "Prefer integration tests over mocks for the store.");
    seed("release-order", "Release vectors, then models, then modeljars.");
    Projection.render(store, SCOPE, dir);
    tools = AutoMemoryTools.builder().memoriesDir(dir).build();
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  private void seed(String id, String content) {
    store.admit(
        MemoryRecord.create(
            id, SCOPE, MemoryType.SEMANTIC, content, Map.of("authority", "HUMAN"), T0),
        new float[] {1, 0, 0},
        AdmissionSettings.defaults(),
        d -> {},
        T0,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
  }

  private ProjectionWriteBack.Report applyAsAgentTool() throws IOException {
    return ProjectionWriteBack.apply(
        store,
        SCOPE,
        dir,
        text -> new float[] {0, (float) text.length(), 1},
        AdmissionSettings.defaults(),
        NOW,
        WriteAuthority.AGENT_TOOL,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
  }

  private MemoryRecord current(String content) {
    return store.records(SCOPE).stream()
        .filter(r -> r.validity().isOpenValidity() && r.content().equals(content))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no current memory with content: " + content));
  }

  @Test
  void memoryViewReadsTheIndexAndATopicAndChangesNothing() throws IOException {
    assertThat(tools.memoryView("MEMORY.md", null))
        .contains("[release-order](release-order.md) — Release vectors")
        .contains("[testing-style](testing-style.md) — Prefer integration tests");
    assertThat(tools.memoryView("testing-style.md", null)).contains("Prefer integration tests");
    var before = lines.size();

    assertThat(applyAsAgentTool().changes()).isEmpty();
    assertThat(lines).hasSize(before);
  }

  @Test
  void memoryCreateThenTheIndexPointerIsAnAdmissionAsAgentTool() throws IOException {
    var created =
        tools.memoryCreate(
            "feedback_reviews.md",
            """
            ---
            name: review style
            description: how the owner wants reviews written
            type: feedback
            ---
            Lead a review with the defects, ranked by severity.
            **Why:** the owner reads the first lines only.
            **How to apply:** every code review.
            """);
    assertThat(created).doesNotStartWith("Error");
    tools.memoryInsert(
        "MEMORY.md", 3, "- [Review style](feedback_reviews.md) — defects first, ranked");

    var report = applyAsAgentTool();

    assertThat(report.of(Kind.CREATED)).singleElement();
    var memory = store.get(SCOPE, "feedback_reviews").orElseThrow();
    assertThat(memory.typeId()).isEqualTo("feedback");
    assertThat(memory.content()).startsWith("Lead a review with the defects");
    assertThat(memory.metadata()).containsEntry(WriteAuthority.KEY, "AGENT_TOOL");
    assertThat(lines.getLast().authority()).contains(WriteAuthority.AGENT_TOOL);
    assertThat(tools.memoryView("MEMORY.md", null))
        .contains("[feedback_reviews](feedback_reviews.md) — Lead a review with the defects");
  }

  /**
   * The one layout deviation the tools surface: a memory's first line is also its {@code
   * description}, so it occurs twice in the file and the tool asks for more context. Its own error
   * says what a model does next, which the tests below do.
   */
  @Test
  void replacingExactlyTheFirstLineAsksForContextAsTheToolIsDesignedTo() throws IOException {
    var result =
        tools.memoryStrReplace(
            "testing-style.md", "Prefer integration tests over mocks for the store.", "x");

    assertThat(result).startsWith("Error: old_str appears 2 times");
    assertThat(applyAsAgentTool().changes()).isEmpty();
  }

  @Test
  void memoryStrReplaceSupersedesAndKeepsTheOldReading() throws IOException {
    var result =
        tools.memoryStrReplace(
            "testing-style.md",
            "---\nPrefer integration tests over mocks for the store.",
            "---\nPrefer integration tests over mocks, and run them against both index"
                + " implementations.");
    assertThat(result).doesNotStartWith("Error");

    var report = applyAsAgentTool();

    assertThat(report.of(Kind.SUPERSEDED)).singleElement();
    var next =
        current(
            "Prefer integration tests over mocks, and run them against both index"
                + " implementations.");
    assertThat(next.metadata()).containsEntry(WriteAuthority.KEY, "AGENT_TOOL");
    assertThat(store.get(SCOPE, "testing-style").orElseThrow().validity().isOpenValidity())
        .isFalse();
    assertThat(tools.memoryView("history/testing-style.md", null))
        .contains("reason: \"SUPERSEDED\"");
  }

  @Test
  void memoryInsertIntoATopicBodySupersedes() throws IOException {
    var view = tools.memoryView("release-order.md", null);
    var bodyLine =
        view.lines()
            .filter(l -> l.endsWith("Release vectors, then models, then modeljars."))
            .findFirst()
            .orElseThrow();
    var lineNumber = Integer.parseInt(bodyLine.strip().split("\\t")[0]);

    var result = tools.memoryInsert("release-order.md", lineNumber, "Never release out of order.");
    assertThat(result).doesNotStartWith("Error");

    assertThat(applyAsAgentTool().of(Kind.SUPERSEDED)).singleElement();
    assertThat(
            current("Release vectors, then models, then modeljars.\nNever release out of order."))
        .isNotNull();
  }

  @Test
  void memoryDeleteRetiresAsRetractedAndNothingIsHardDeleted() throws IOException {
    assertThat(tools.memoryDelete("release-order.md")).doesNotStartWith("Error");

    assertThat(applyAsAgentTool().of(Kind.RETRACTED)).singleElement();
    var retired = store.get(SCOPE, "release-order").orElseThrow();
    assertThat(retired.validity().isOpenValidity()).isFalse();
    assertThat(retired.validity().invalidations())
        .singleElement()
        .satisfies(c -> assertThat(c.writerId()).contains("AGENT_TOOL"));
    assertThat(tools.memoryView("MEMORY.md", null)).doesNotContain("[release-order]");
    assertThat(tools.memoryView("history/release-order.md", null)).contains("RETRACTED");
  }

  @Test
  void memoryRenameKeepsTheMemoryAndRestoresItsName() throws IOException {
    assertThat(tools.memoryRename("testing-style.md", "testing_preferences.md"))
        .doesNotStartWith("Error");

    var report = applyAsAgentTool();

    assertThat(report.of(Kind.RETRACTED)).isEmpty();
    assertThat(store.get(SCOPE, "testing-style").orElseThrow().validity().isOpenValidity())
        .isTrue();
    assertThat(dir.resolve("testing-style.md")).exists();
    assertThat(dir.resolve("testing_preferences.md")).doesNotExist();
  }

  @Test
  void aConsolidationPassThroughTheToolsLeavesTheStoreConsistent() throws IOException {
    // What AutoMemoryToolsAdvisor's consolidation reminder asks the model to do: merge two
    // memories into one and delete the other, through the same tools.
    assertThat(
            tools.memoryStrReplace(
                "testing-style.md",
                "---\nPrefer integration tests over mocks for the store.",
                "---\nPrefer integration tests over mocks; release vectors, then models, then"
                    + " modeljars."))
        .doesNotStartWith("Error");
    tools.memoryDelete("release-order.md");

    var report = applyAsAgentTool();

    assertThat(report.of(Kind.SUPERSEDED)).hasSize(1);
    assertThat(report.of(Kind.RETRACTED)).hasSize(1);
    var open = store.records(SCOPE).stream().filter(r -> r.validity().isOpenValidity()).toList();
    assertThat(open)
        .singleElement()
        .satisfies(r -> assertThat(r.content()).contains("release vectors"));
    assertThat(Files.list(dir).map(p -> p.getFileName().toString()).toList())
        .contains("MEMORY.md")
        .doesNotContain("release-order.md", "testing-style.md");
  }
}
