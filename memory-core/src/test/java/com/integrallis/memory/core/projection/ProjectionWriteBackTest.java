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
package com.integrallis.memory.core.projection;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.admission.AdmissionJournal.Outcome;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.WritePolicies;
import com.integrallis.memory.api.admission.WritePolicy;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.okf.OkfValidator;
import com.integrallis.memory.core.projection.ProjectionWriteBack.Kind;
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

/**
 * #15: an edit to a projected file is an admission. It carries {@code FILE_EDIT} and the file's
 * path, supersedes rather than overwrites, and anything the store would not admit leaves both the
 * store and the file as they were.
 */
class ProjectionWriteBackTest {

  private static final Instant NOW = Instant.parse("2026-05-01T12:00:00Z");

  @TempDir Path dir;
  private final List<AdmissionJournal.Entry> lines = new ArrayList<>();
  private MemoryStore store;

  @BeforeEach
  void setUp() throws IOException {
    store = ProjectionScenario.seed(lines);
    Projection.render(store, ProjectionScenario.SCOPE, dir);
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  private ProjectionWriteBack.Report apply() throws IOException {
    return ProjectionWriteBack.apply(
        store,
        ProjectionScenario.SCOPE,
        dir,
        text -> new float[] {0, 0, 1},
        AdmissionSettings.defaults(),
        NOW,
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
  }

  private void edit(String path, String from, String to) throws IOException {
    var file = dir.resolve(path);
    var text = Files.readString(file);
    assertThat(text).as("%s contains the text being edited", path).contains(from);
    Files.writeString(file, text.replace(from, to));
  }

  private int journalSize() {
    return lines.size();
  }

  @Test
  void aDirectoryThatIsNotAProjectionIsRenderedNotReadAsMassDeletion(@TempDir Path fresh)
      throws IOException {
    var before = journalSize();

    var report =
        ProjectionWriteBack.apply(
            store,
            ProjectionScenario.SCOPE,
            fresh,
            text -> new float[] {0, 0, 1},
            AdmissionSettings.defaults(),
            NOW,
            com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                "test: writes the engine directly"));

    assertThat(report.changes()).isEmpty();
    assertThat(journalSize()).isEqualTo(before);
    assertThat(fresh.resolve("MEMORY.md")).exists();
    assertThat(
            store
                .get(ProjectionScenario.SCOPE, "build-before-pr")
                .orElseThrow()
                .validity()
                .isOpenValidity())
        .isTrue();
  }

  @Test
  void anEditNeitherInheritsPiiNotesNorLowersSensitivity() throws IOException {
    // Review of #477 (#462): the secured path's PII notes describe the text an edit replaces, and
    // this path runs no PII protector to recompute them, so it drops them and keeps the access
    // policy rather than resetting a CONFIDENTIAL record to the default.
    var flagged =
        MemoryRecord.create(
                "dana-mobile",
                ProjectionScenario.SCOPE,
                MemoryType.SEMANTIC,
                "Dana's mobile is 415-555-0192.",
                Map.of(
                    WriteAuthority.KEY,
                    "HUMAN",
                    "pii",
                    "PHONE",
                    "piiSensitivity",
                    "INTERNAL->CONFIDENTIAL (PHONE)"),
                NOW.minusSeconds(60))
            .withAccess(
                com.integrallis.memory.api.security.AccessPolicy.defaults()
                    .withSensitivity(com.integrallis.memory.api.security.Sensitivity.CONFIDENTIAL));
    store.remember(flagged, new float[] {0, 0, 1});
    Projection.render(store, ProjectionScenario.SCOPE, dir);

    edit(Projection.pathOf(flagged), "415-555-0192", "the shared inbox");
    apply();

    var current =
        store.records(ProjectionScenario.SCOPE).stream()
            .filter(r -> r.validity().isOpenValidity() && r.content().contains("shared inbox"))
            .findFirst()
            .orElseThrow();
    assertThat(current.metadata()).doesNotContainKeys("pii", "piiSensitivity");
    assertThat(current.access().sensitivity())
        .isEqualTo(com.integrallis.memory.api.security.Sensitivity.CONFIDENTIAL);
  }

  @Test
  void theStrictReaderParsesEveryFileTheRendererWrites() throws Exception {
    for (var file : ProjectionFormatTest.recordFiles()) {
      var parsed = FrontMatter.parse(Files.readString(file));
      assertThat(parsed.values()).as(file.toString()).containsKeys("type", "memory.contentHash");
      assertThat(ProjectionWriteBack.content(parsed.body()))
          .isEqualTo(ProjectionFormatTest.content(file));
    }
  }

  /** #59: an edited value does not keep the attestation of the value the computation produced. */
  @Test
  void anEditedAttestedBodyDropsTheAttestationItNoLongerMatches() throws IOException {
    edit(
        "invoice-total.md",
        "The March invoice total is 42.50.\n",
        "The March invoice total is 45.00.\n");

    var report = apply();

    assertThat(report.changes())
        .singleElement()
        .extracting(c -> c.kind())
        .isEqualTo(Kind.SUPERSEDED);
    var edited =
        store.get(ProjectionScenario.SCOPE, report.changes().getFirst().detail()).orElseThrow();
    assertThat(com.integrallis.memory.api.provenance.ProvenanceKind.of(edited.metadata()))
        .isEqualTo(com.integrallis.memory.api.provenance.ProvenanceKind.ASSERTED);
    assertThat(edited.metadata()).doesNotContainKey("attestation.output");
    var old = store.get(ProjectionScenario.SCOPE, "invoice-total").orElseThrow();
    assertThat(com.integrallis.memory.api.provenance.Attestation.of(old.metadata())).isPresent();
  }

  @Test
  void anEditToTheRenderedAttestationIsRefused() throws IOException {
    edit("invoice-total.md", "  output: \"42.50\"\n", "  output: \"45.00\"\n");

    var report = apply();

    assertThat(report.changes()).singleElement().extracting(c -> c.kind()).isEqualTo(Kind.REFUSED);
    assertThat(report.changes().getFirst().detail()).contains("'attestation' is the store's");
  }

  @Test
  void anEditedBodySupersedesAndTheOldReadingMovesToHistory() throws IOException {
    edit(
        "contact-preference-2.md",
        "Jordan prefers phone calls for project updates.\n",
        "Jordan prefers a weekly summary call for project updates.\n");

    var report = apply();

    assertThat(report.changes())
        .singleElement()
        .extracting(c -> c.kind())
        .isEqualTo(Kind.SUPERSEDED);
    var newId = report.changes().getFirst().detail();
    assertThat(newId)
        .startsWith("contact-preference-2--")
        .hasSize("contact-preference-2--".length() + 12);
    var current = store.get(ProjectionScenario.SCOPE, newId).orElseThrow();
    assertThat(current.content())
        .isEqualTo("Jordan prefers a weekly summary call for project updates.");
    assertThat(current.metadata())
        .containsEntry(WriteAuthority.KEY, "FILE_EDIT")
        .containsEntry("subject", "jordan")
        .containsEntry("predicate", "prefers_channel");

    assertThat(dir.resolve("history/contact-preference-2.md")).exists();
    assertThat(dir.resolve("contact-preference-2.md")).doesNotExist();
    assertThat(dir.resolve(newId + ".md")).content().contains("weekly summary call");
    assertThat(dir.resolve("MEMORY.md")).content().contains("[" + newId + "](" + newId + ".md)");
    assertThat(OkfValidator.validate(dir, java.time.Instant.now()).cleanUnderStrictAndDrift())
        .isTrue();
  }

  @Test
  void theJournalRecordsTheFilePathAsProvenance() throws IOException {
    edit("contact-preference-2.md", "phone calls", "video calls");

    apply();

    var retired =
        lines.stream()
            .filter(
                l -> l.recordId().equals("contact-preference-2") && l.outcome() == Outcome.RETIRED)
            .findFirst()
            .orElseThrow();
    assertThat(retired.detail()).contains("file:contact-preference-2.md");
    assertThat(lines.getLast().outcome()).isEqualTo(Outcome.ADMITTED);
    assertThat(lines.getLast().authority()).contains(WriteAuthority.FILE_EDIT);
  }

  @Test
  void anEditThatChangesNothingTheHashCoversIsANoOp() throws IOException {
    edit(
        "contact-preference-2.md",
        "description: \"Jordan prefers phone calls for project updates.\"",
        "description: \"Phone, please.\"");
    var before = journalSize();

    var report = apply();

    assertThat(report.changes())
        .singleElement()
        .extracting(c -> c.kind())
        .isEqualTo(Kind.UNCHANGED);
    assertThat(journalSize()).isEqualTo(before);
    assertThat(dir.resolve("contact-preference-2.md"))
        .content()
        .contains("description: \"Jordan prefers phone calls for project updates.\"");
  }

  @Test
  void applyingTheSameEditTwiceWritesOnce() throws IOException {
    edit("contact-preference-2.md", "phone calls", "video calls");
    apply();
    var after = journalSize();

    var again = apply();

    assertThat(again.changes()).isEmpty();
    assertThat(journalSize()).isEqualTo(after);
  }

  @Test
  void malformedFrontMatterNeverReachesTheStoreAndTheFileIsKept() throws IOException {
    edit("contact-preference-2.md", "memory.scope: \"jordan\"", "memory.scope: jordan");
    var edited = Files.readString(dir.resolve("contact-preference-2.md"));
    var before = journalSize();
    var records = store.records(ProjectionScenario.SCOPE);

    var report = apply();

    var change = report.changes().getFirst();
    assertThat(change.kind()).isEqualTo(Kind.REFUSED);
    assertThat(change.detail()).contains("malformed").contains("'memory.scope'");
    assertThat(journalSize()).isEqualTo(before);
    assertThat(store.records(ProjectionScenario.SCOPE)).isEqualTo(records);
    assertThat(dir.resolve("contact-preference-2.md")).hasContent(edited);
  }

  @Test
  void aChangedStoreOwnedKeyIsRefusedNamingTheKey() throws IOException {
    edit(
        "contact-preference-2.md",
        "memory.validFrom: \"2026-04-01T09:00:00Z\"",
        "memory.validFrom: \"2020-01-01T00:00:00Z\"");

    var change = apply().changes().getFirst();

    assertThat(change.kind()).isEqualTo(Kind.REFUSED);
    assertThat(change.detail()).contains("'memory.validFrom'");
    assertThat(
            store
                .get(ProjectionScenario.SCOPE, "contact-preference-2")
                .orElseThrow()
                .validity()
                .isOpenValidity())
        .isTrue();
  }

  @Test
  void aDeletedFileRetiresTheRecordAsRetractedNeverDeletesIt() throws IOException {
    Files.delete(dir.resolve("build-before-pr.md"));

    var report = apply();

    assertThat(report.changes())
        .singleElement()
        .extracting(c -> c.kind())
        .isEqualTo(Kind.RETRACTED);
    var record = store.get(ProjectionScenario.SCOPE, "build-before-pr").orElseThrow();
    assertThat(record.validity().isOpenValidity()).isFalse();
    assertThat(record.validity().invalidations())
        .singleElement()
        .satisfies(
            c -> {
              assertThat(c.reason().name()).isEqualTo("RETRACTED");
              assertThat(c.writerId()).isEqualTo("file:build-before-pr.md");
            });
    assertThat(dir.resolve("history/build-before-pr.md"))
        .content()
        .contains("reason: \"RETRACTED\"");
  }

  @Test
  void aDeletedFileRetiresTheSummaryDerivedOnlyFromItsRecord() throws IOException {
    // #267: a retraction through a projected-file delete reaches what was derived from the record.
    store.derivedSourcePolicy(
        com.integrallis.memory.api.model.DerivedSourcePolicy.RETIRE_EXCLUSIVE);
    store.remember(
        com.integrallis.memory.api.model.MemoryRecord.create(
            "build-summary",
            ProjectionScenario.SCOPE,
            com.integrallis.memory.api.model.MemoryType.PROCEDURAL,
            "Summary: build before a pull request.",
            Map.of("authority", "CONSOLIDATION", "derivedFrom", "build-before-pr"),
            NOW.minusSeconds(60)),
        new float[] {0, 0, 1});
    Projection.render(store, ProjectionScenario.SCOPE, dir);
    Files.delete(dir.resolve("build-before-pr.md"));

    apply();

    var summary = store.get(ProjectionScenario.SCOPE, "build-summary").orElseThrow();
    assertThat(summary.validity().isOpenValidity()).isFalse();
    assertThat(summary.validity().invalidations())
        .singleElement()
        .satisfies(c -> assertThat(c.reason().name()).isEqualTo("SOURCE_RETIRED"));
  }

  @Test
  void anEditUnderHistoryIsRefusedAndKept() throws IOException {
    edit("history/contact-preference-1.md", "prefers email", "prefers fax");

    var change = apply().changes().getFirst();

    assertThat(change.kind()).isEqualTo(Kind.REFUSED);
    assertThat(change.detail()).contains("read-only");
    assertThat(dir.resolve("history/contact-preference-1.md")).content().contains("prefers fax");
    assertThat(store.get(ProjectionScenario.SCOPE, "contact-preference-1").orElseThrow().content())
        .contains("email");
  }

  @Test
  void aNewRootFileBecomesANewMemoryWithTheEditorsAuthority() throws IOException {
    Files.writeString(
        dir.resolve("deploy_window.md"),
        "---\nname: deploy window\ndescription: when deploys run\ntype: project\n---\n"
            + "Deploys run Tuesdays at 10:00 UTC.\n");

    var report =
        ProjectionWriteBack.apply(
            store,
            ProjectionScenario.SCOPE,
            dir,
            text -> new float[] {0, 0, 1},
            AdmissionSettings.defaults(),
            NOW,
            WriteAuthority.AGENT_TOOL,
            com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                "test: writes the engine directly"));

    assertThat(report.changes()).singleElement().extracting(c -> c.kind()).isEqualTo(Kind.CREATED);
    var created = store.get(ProjectionScenario.SCOPE, "deploy_window").orElseThrow();
    assertThat(created.typeId()).isEqualTo("project");
    assertThat(created.content()).isEqualTo("Deploys run Tuesdays at 10:00 UTC.");
    assertThat(created.metadata()).containsEntry(WriteAuthority.KEY, "AGENT_TOOL");
    assertThat(dir.resolve("deploy_window.md")).content().contains("memory.id: \"deploy_window\"");
    assertThat(dir.resolve("MEMORY.md")).content().contains("[deploy_window](deploy_window.md)");
  }

  @Test
  void aNewFileUnderHistoryOrWithAnUnusableNameOrHeaderIsRefusedAndKept() throws IOException {
    Files.writeString(dir.resolve("history/sneaky.md"), "A closed reading nobody closed.\n");
    Files.writeString(dir.resolve("Upper Case.md"), "Hello.\n");
    Files.writeString(dir.resolve("bad-header.md"), "---\nowner: me\n---\nHello.\n");
    var before = store.records(ProjectionScenario.SCOPE).size();

    var report = apply();

    assertThat(report.of(Kind.REFUSED))
        .extracting(c -> c.path() + " " + c.detail())
        .anyMatch(d -> d.startsWith("history/sneaky.md") && d.contains("root only"))
        .anyMatch(d -> d.startsWith("Upper Case.md") && d.contains("file name"))
        .anyMatch(d -> d.startsWith("bad-header.md") && d.contains("'owner'"));
    assertThat(store.records(ProjectionScenario.SCOPE)).hasSize(before);
    assertThat(dir.resolve("history/sneaky.md")).exists();
    assertThat(dir.resolve("Upper Case.md")).exists();
    assertThat(dir.resolve("bad-header.md")).exists();
  }

  @Test
  void aRenamedRecordFileIsNotARetraction() throws IOException {
    Files.move(dir.resolve("build-before-pr.md"), dir.resolve("gradle-habit.md"));

    var report = apply();

    assertThat(report.changes())
        .singleElement()
        .extracting(c -> c.kind())
        .isEqualTo(Kind.UNCHANGED);
    assertThat(
            store
                .get(ProjectionScenario.SCOPE, "build-before-pr")
                .orElseThrow()
                .validity()
                .isOpenValidity())
        .isTrue();
    assertThat(dir.resolve("build-before-pr.md")).exists();
    assertThat(dir.resolve("gradle-habit.md")).doesNotExist();
  }

  @Test
  void textAppendedAfterTheLinksIsRefusedNotSilentlyDropped() throws IOException {
    var file = dir.resolve("contact-preference-2.md");
    Files.writeString(file, Files.readString(file) + "Also: never on Fridays.\n");

    var change = apply().changes().getFirst();

    assertThat(change.kind()).isEqualTo(Kind.REFUSED);
    assertThat(change.detail()).contains("memory:links");
    assertThat(file).content().contains("never on Fridays");
  }

  @Test
  void anEditOfAStaleRenderIsAConflictAndWritesNothing() throws IOException {
    var current = store.get(ProjectionScenario.SCOPE, "contact-preference-2").orElseThrow();
    store.supersede(
        ProjectionScenario.SCOPE,
        current.id(),
        current.contentHash(),
        MemoryRecord.create(
            "contact-preference-3",
            ProjectionScenario.SCOPE,
            MemoryType.SEMANTIC,
            "Jordan prefers chat for project updates.",
            Map.of("authority", "HUMAN"),
            NOW),
        new float[] {1, 0, 1},
        AdmissionSettings.defaults(),
        d -> {},
        NOW,
        "riley",
        com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
            "test: writes the engine directly"));
    edit("contact-preference-2.md", "phone calls", "video calls");

    var change =
        apply().changes().stream()
            .filter(c -> c.path().equals("contact-preference-2.md"))
            .findFirst()
            .orElseThrow();

    assertThat(change.kind()).isEqualTo(Kind.CONFLICT);
    assertThat(change.detail()).contains("no longer current");
    assertThat(dir.resolve("contact-preference-2.md")).content().contains("video calls");
    assertThat(store.records(ProjectionScenario.SCOPE))
        .noneMatch(r -> r.content().contains("video calls"));
  }

  @Test
  void aWritePolicyThatDoesNotAdmitFileEditsRefusesAndKeepsTheMemoryCurrent() throws IOException {
    store.writePolicies(
        WritePolicies.of(WritePolicy.of("HUMAN,AGENT,AGENT_TOOL,IMPORT", "HUMAN"), Map.of()));
    edit("contact-preference-2.md", "phone calls", "video calls");

    var change = apply().changes().getFirst();

    assertThat(change.kind()).isEqualTo(Kind.REFUSED);
    assertThat(change.detail()).contains("FILE_EDIT");
    assertThat(
            store
                .get(ProjectionScenario.SCOPE, "contact-preference-2")
                .orElseThrow()
                .validity()
                .isOpenValidity())
        .isTrue();
    assertThat(dir.resolve("contact-preference-2.md")).content().contains("video calls");
  }

  /**
   * A record added beside the seeded ones, with {@code extra} metadata, and the tree re-rendered.
   */
  private MemoryRecord seedRecord(String id, String text, Map<String, String> extra)
      throws IOException {
    var metadata = new java.util.HashMap<String, String>(Map.of(WriteAuthority.KEY, "HUMAN"));
    metadata.putAll(extra);
    var record =
        MemoryRecord.create(
            id,
            ProjectionScenario.SCOPE,
            MemoryType.SEMANTIC,
            text,
            metadata,
            NOW.minusSeconds(60));
    store.remember(record, new float[] {0, 0, 1});
    Projection.render(store, ProjectionScenario.SCOPE, dir);
    return record;
  }

  private boolean current(String id) {
    return store.get(ProjectionScenario.SCOPE, id).orElseThrow().validity().isOpenValidity();
  }

  /**
   * #537 item 4: an edit does not release a record held below REPORTED. The new reading keeps the
   * lower trust, as PUT and the embedded CLI update do ({@code TrustCredentials.Grant.over}).
   */
  @Test
  void anEditOfAnUntrustedRecordKeepsItUntrusted() throws IOException {
    var held =
        seedRecord("scraped-claim", "The launch moved to May.", Map.of("trust", "UNTRUSTED"));
    edit(Projection.pathOf(held), "moved to May", "moved to June");

    var report = apply();

    assertThat(report.changes())
        .singleElement()
        .extracting(c -> c.kind())
        .isEqualTo(Kind.SUPERSEDED);
    var edited =
        store.get(ProjectionScenario.SCOPE, report.changes().getFirst().detail()).orElseThrow();
    assertThat(com.integrallis.memory.api.provenance.Trust.of(edited.metadata()))
        .isEqualTo(com.integrallis.memory.api.provenance.Trust.UNTRUSTED);
    assertThat(edited.metadata())
        .doesNotContainKey(com.integrallis.memory.api.provenance.Trust.RAISED_BY_KEY);
  }

  /** #490: a deleted file retires its record only where the write policy lets the editor retire. */
  @Test
  void aWritePolicyThatForbidsRetiringRefusesADeletedFileAndJournalsIt() throws IOException {
    // FILE_EDIT may write but not retire: the edit beside it is refused by supersede already.
    store.writePolicies(WritePolicies.of(WritePolicy.of("ALL", "HUMAN"), Map.of()));
    Files.delete(dir.resolve("build-before-pr.md"));
    lines.clear();

    var report = apply();

    assertThat(report.changes()).singleElement().extracting(c -> c.kind()).isEqualTo(Kind.REFUSED);
    assertThat(report.changes().getFirst().detail()).contains("FILE_EDIT");
    assertThat(current("build-before-pr")).isTrue();
    assertThat(lines)
        .anySatisfy(
            line -> {
              assertThat(line.recordId()).isEqualTo("build-before-pr");
              assertThat(line.outcome()).isEqualTo(Outcome.REFUSED);
            });
    assertThat(lines).noneMatch(line -> line.outcome() == Outcome.RETIRED);
  }

  /** #490: a deleted file does not retire a pinned record, nor one above the editor's trust. */
  @Test
  void aDeletedFileKeepsAPinnedRecordAndAMoreTrustedOne() throws IOException {
    seedRecord("pinned-rule", "Never deploy on Fridays.", Map.of("pinned", "true"));
    seedRecord("payroll-fact", "Dana is paid monthly.", Map.of("trust", "AUTHORITATIVE"));
    Files.delete(dir.resolve("pinned-rule.md"));
    Files.delete(dir.resolve("payroll-fact.md"));
    lines.clear();

    var report = apply();

    assertThat(report.of(Kind.REFUSED))
        .extracting(ProjectionWriteBack.Change::recordId)
        .containsExactlyInAnyOrder("pinned-rule", "payroll-fact");
    assertThat(report.of(Kind.RETRACTED)).isEmpty();
    assertThat(current("pinned-rule")).isTrue();
    assertThat(current("payroll-fact")).isTrue();
    assertThat(lines)
        .filteredOn(line -> line.outcome() == Outcome.REFUSED)
        .extracting(AdmissionJournal.Entry::recordId)
        .contains("pinned-rule", "payroll-fact");
    assertThat(dir.resolve("pinned-rule.md")).exists();
  }

  /**
   * #562: the one public entry point that stamps a caller-chosen authority refuses a system
   * authority, which only the engine may state ({@code EngineProvenance.isSystemAuthority}): an
   * edit admitted as {@code CONSOLIDATION} would pass for the engine's own derivation. Nothing is
   * read or written.
   */
  @Test
  void aSystemAuthorityIsRefused() throws IOException {
    edit("build-before-pr.md", "before opening a pull request", "before opening a PR");
    var before = journalSize();

    for (var authority : WriteAuthority.values()) {
      if (!com.integrallis.memory.api.provenance.EngineProvenance.isSystemAuthority(authority)) {
        continue;
      }
      org.assertj.core.api.Assertions.assertThatThrownBy(
              () ->
                  ProjectionWriteBack.apply(
                      store,
                      ProjectionScenario.SCOPE,
                      dir,
                      text -> new float[] {0, 0, 1},
                      AdmissionSettings.defaults(),
                      NOW,
                      authority,
                      com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                          "test: writes the engine directly")))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining(authority.name());
    }

    assertThat(journalSize()).isEqualTo(before);
    assertThat(
            store
                .get(ProjectionScenario.SCOPE, "build-before-pr")
                .orElseThrow()
                .validity()
                .isOpenValidity())
        .isTrue();
  }

  /**
   * A memory admitted after the directory was rendered has no file yet. That is not a deletion: the
   * next apply renders it and retracts nothing. Only a file the last render wrote (listed in the
   * {@code index.md} on disk) and the editor removed is read as a deletion.
   */
  @Test
  void aMemoryAdmittedAfterTheRenderIsRenderedNotRetracted() throws IOException {
    var later =
        MemoryRecord.create(
            "standup-time",
            ProjectionScenario.SCOPE,
            MemoryType.SEMANTIC,
            "The standup moved to 9:30.",
            Map.of(WriteAuthority.KEY, "HUMAN"),
            NOW.minusSeconds(30));
    store.remember(later, new float[] {0, 0, 1});
    lines.clear();

    var report = apply();

    assertThat(report.of(Kind.RETRACTED)).isEmpty();
    assertThat(report.changes()).isEmpty();
    assertThat(current("standup-time")).isTrue();
    assertThat(lines).noneMatch(line -> line.outcome() == Outcome.RETIRED);
    assertThat(dir.resolve("standup-time.md")).content().contains("9:30");
  }

  /**
   * #549: editing the file of a pinned record, or of one above the editor's REPORTED trust, is
   * refused as deleting it is (#490): the record stays current with no new reading, the refusal is
   * journalled, and the file is restored by the re-render.
   */
  @Test
  void anEditOfAPinnedRecordOrAMoreTrustedOneIsRefusedAndRestored() throws IOException {
    var pinned = seedRecord("pinned-rule", "Never deploy on Fridays.", Map.of("pinned", "true"));
    var trusted =
        seedRecord("payroll-fact", "Dana is paid monthly.", Map.of("trust", "AUTHORITATIVE"));
    edit(Projection.pathOf(pinned), "on Fridays", "on Mondays");
    edit(Projection.pathOf(trusted), "monthly", "weekly");
    var before = store.records(ProjectionScenario.SCOPE).size();
    lines.clear();

    var report = apply();

    assertThat(report.of(Kind.REFUSED))
        .extracting(ProjectionWriteBack.Change::recordId)
        .containsExactlyInAnyOrder("pinned-rule", "payroll-fact");
    assertThat(report.of(Kind.SUPERSEDED)).isEmpty();
    assertThat(report.changes())
        .filteredOn(c -> c.recordId().equals("pinned-rule"))
        .singleElement()
        .extracting(ProjectionWriteBack.Change::detail)
        .asString()
        .contains("pinned")
        .contains("restored");
    assertThat(report.changes())
        .filteredOn(c -> c.recordId().equals("payroll-fact"))
        .singleElement()
        .extracting(ProjectionWriteBack.Change::detail)
        .asString()
        .contains("AUTHORITATIVE")
        .contains("restored");
    assertThat(current("pinned-rule")).isTrue();
    assertThat(current("payroll-fact")).isTrue();
    assertThat(store.records(ProjectionScenario.SCOPE)).hasSize(before);
    assertThat(lines)
        .filteredOn(line -> line.outcome() == Outcome.REFUSED)
        .extracting(AdmissionJournal.Entry::recordId)
        .contains("pinned-rule", "payroll-fact");
    assertThat(dir.resolve("pinned-rule.md")).content().contains("on Fridays");
    assertThat(dir.resolve("payroll-fact.md")).content().contains("monthly");
  }
}
