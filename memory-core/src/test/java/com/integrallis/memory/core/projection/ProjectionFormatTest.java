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
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.provenance.Verification;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.temporal.TemporalValidity;
import com.integrallis.memory.core.okf.OkfValidator;
import com.integrallis.memory.core.okf.PinnedOkfBinary;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * #13: the projection format, pinned before any renderer exists. The fixture in {@code
 * projection/v1} is the rendering of {@link ProjectionScenario}; these tests hold it to three
 * things at once — OKF v0.2 conformance (through {@link OkfValidator}), the record model it claims
 * to render (every value parsed back and compared with what the store produced), and the key table
 * in {@code docs/projection-format.md}.
 */
class ProjectionFormatTest {

  static final Path FIXTURE = resource("projection/v1");
  private static final Path SPEC = Path.of("..", "docs", "projection-format.md");
  private static final String LINKS_MARKER = "<!-- memory:links -->";
  private static final Pattern MEMORY_LINE =
      Pattern.compile("^- \\[([^\\]]+)\\]\\(([^)\\s]+\\.md)\\) — (.+)$");
  private static final Pattern LOG_LINE =
      Pattern.compile(
          "^- (\\d{2}:\\d{2}:\\d{2})Z #(\\d+) ([A-Z_]+) (\\S+)(?: -> (\\S+))? by ([A-Z_]+|unknown)"
              + "(?: \\[(\\S+) (\\S+)\\])? — (.*)$");

  private static ProjectionScenario scenario;

  @BeforeAll
  static void runScenario() {
    scenario = ProjectionScenario.run();
  }

  // ---- OKF ----

  @Test
  void theFixtureIsAConformantOkfBundleUnderStrictAndDrift() {
    var result = OkfValidator.validate(FIXTURE, java.time.Instant.now());

    assertThat(result.declaredVersion()).isEqualTo("0.2");
    assertThat(result.conceptCount()).isEqualTo(8);
    assertThat(result.errors()).isEmpty();
    assertThat(result.warnings()).isEmpty();
    assertThat(result.gateFindings()).isEmpty();
    assertThat(result.brokenLinks()).isEmpty();
    assertThat(result.orphans()).isEmpty();
  }

  /** One rule the fixture relies on, broken once: the file, the edit, the finding it must raise. */
  record Breakage(String file, UnaryOperator<String> edit, String expected) {}

  /**
   * A ported validator that reports nothing proves nothing until it is shown to report something:
   * each rule the fixture relies on passing is broken once in a copy and must fire.
   */
  @Test
  void everyPortedRuleTheFixtureReliesOnFiresOnABrokenCopy(@TempDir Path dir) throws IOException {
    var breakages = breakages();
    for (var breakage : breakages) {
      var copy = brokenCopy(dir, breakages.indexOf(breakage), breakage);

      var result = OkfValidator.validate(copy, java.time.Instant.now());
      var everything = new ArrayList<String>();
      everything.addAll(result.errors());
      everything.addAll(result.warnings());
      everything.addAll(result.gateFindings());
      everything.addAll(result.brokenLinks());
      everything.addAll(result.orphans());
      assertThat(everything)
          .as("breaking %s must report '%s'", breakage.file(), breakage.expected())
          .anyMatch(line -> line.contains(breakage.expected()));
    }
  }

  /**
   * #13: the fixture passes the real {@code okf validate --strict --drift}, the pinned, checksummed
   * {@code okf-agent-memory} release ({@link PinnedOkfBinary}), and not only the port.
   */
  @Test
  void theFixturePassesTheRealOkfValidateUnderStrictAndDrift() {
    var run = PinnedOkfBinary.validate(FIXTURE, "--strict", "--drift");

    assertThat(run.exitCode()).as(run.json()).isZero();
    var report = run.report();
    assertThat(report.get("declared_version")).isEqualTo("0.2");
    assertThat(report.get("concept_count")).isEqualTo(8);
    assertThat(report.get("is_conformant")).isEqualTo(true);
    assertThat(report.get("gate_passed")).isEqualTo(true);
    assertThat(run.findings()).as(run.json()).isEmpty();
  }

  /**
   * #13: the port and the real tool side by side. Every broken copy the port is required to catch,
   * the real {@code okf validate --strict --drift} must report too, with the same finding text and
   * in the same list (errors, warnings, gate findings, broken links or orphans); a rule the two read
   * differently is reported as a named disagreement. Exit codes are not compared: a missing {@code
   * type} is a report line under the tool's gate, not a gate failure.
   */
  @Test
  void theRealOkfValidateCatchesEveryBreakageThePortCatches(@TempDir Path dir) throws IOException {
    var breakages = breakages();
    var disagreements = new ArrayList<String>();
    for (var breakage : breakages) {
      var copy = brokenCopy(dir, breakages.indexOf(breakage), breakage);

      var port = OkfValidator.validate(copy, java.time.Instant.now());
      var run = PinnedOkfBinary.validate(copy, "--strict", "--drift");

      var portSays = whereReported(port.fields(), breakage.expected(), PORT_LISTS);
      var toolSays = whereReported(run.report(), breakage.expected(), TOOL_LISTS);
      if (!portSays.equals(toolSays)) {
        disagreements.add(
            breakage.file()
                + " '"
                + breakage.expected()
                + "': port "
                + portSays
                + ", okf "
                + toolSays);
      }
    }
    assertThat(disagreements)
        .as(
            "okf %s and the port must report each breakage in the same list",
            PinnedOkfBinary.RELEASE)
        .isEmpty();
  }

  private static final List<String> PORT_LISTS =
      List.of("errors", "warnings", "gateFindings", "brokenLinks", "orphans");
  private static final List<String> TOOL_LISTS =
      List.of("errors", "warnings", "gate_findings", "broken_links", "orphans");

  /**
   * Which of the five lists (by position: errors, warnings, gate findings, broken links, orphans)
   * carry a line containing {@code expected}; a broken link object reads as its fields joined.
   */
  private static List<Integer> whereReported(
      java.util.Map<String, Object> report, String expected, List<String> lists) {
    var where = new ArrayList<Integer>();
    for (int i = 0; i < lists.size(); i++) {
      if (report.get(lists.get(i)) instanceof List<?> items
          && items.stream()
              .map(
                  item ->
                      item instanceof java.util.Map<?, ?> m
                          ? m.values().toString()
                          : String.valueOf(item))
              .anyMatch(line -> line.contains(expected))) {
        where.add(i);
      }
    }
    return where;
  }

  private static Path brokenCopy(Path dir, int index, Breakage breakage) throws IOException {
    var copy = dir.resolve("b" + index);
    copyTree(FIXTURE, copy);
    var target = copy.resolve(breakage.file());
    Files.writeString(target, breakage.edit().apply(Files.readString(target)));
    assertThat(Files.readString(target))
        .as("edit to %s applied", breakage.file())
        .isNotEqualTo(Files.readString(FIXTURE.resolve(breakage.file())));
    return copy;
  }

  static List<Breakage> breakages() {
    return List.of(
        new Breakage(
            "build-before-pr.md",
            s -> s.replace("type: \"procedural\"\n", ""),
            "'type' field is missing or empty"),
        new Breakage(
            "build-before-pr.md",
            s -> s.replaceFirst("---\n", ""),
            "missing YAML frontmatter block"),
        new Breakage(
            "build-before-pr.md",
            s -> s.replace("generated:\n", "timestamp: \"2026-03-09\"\ngenerated:\n"),
            "legacy 'timestamp'"),
        new Breakage(
            "build-before-pr.md",
            s -> s.replace("  by: \"authority:AGENT_TOOL\"\n", ""),
            "'generated' has no 'by' field"),
        new Breakage(
            "build-before-pr.md",
            s -> s.replace("authority:AGENT_TOOL", "agent tool"),
            "is not a valid actor"),
        // #367: a verification older than generated.at is no longer a finding (the normative
        // OKF text makes verified independent of generated.at); an unreadable one still is.
        new Breakage(
            "history/contact-preference-1.md",
            s -> s.replace("at: \"2026-03-02T10:30:00Z\"", "at: \"last March\""),
            "is not a valid ISO 8601 timestamp"),
        new Breakage(
            "history/contact-preference-1.md",
            s -> s.replace("status: \"deprecated\"", "status: \"retired\""),
            "is not draft|stable|deprecated"),
        new Breakage(
            "log.md", s -> s.replace("## 2026-04-15", "## April 15"), "is not ISO 8601 YYYY-MM-DD"),
        new Breakage(
            "history/index.md", s -> "---\ntitle: x\n---\n" + s, "should carry no frontmatter"),
        new Breakage(
            "index.md",
            s -> s.replace("- Run ./gradlew build before", "- Run the build before"),
            "differs from concept description"),
        new Breakage(
            "history/index.md",
            s ->
                s.replace(
                    "- [billing-deploy-freeze](billing-deploy-freeze.md) - Deploys to the billing service are frozen on Fridays.\n",
                    ""),
            "is not listed in parent index"),
        new Breakage(
            "MEMORY.md",
            s -> s.replace("(build-before-pr.md)", "(build-after-pr.md)"),
            "target concept does not exist"),
        new Breakage(
            "MEMORY.md",
            s ->
                s.replace(
                    "- [build-before-pr](build-before-pr.md) — Run ./gradlew build before opening a pull request.\n",
                    ""),
            "build-before-pr"));
  }

  // ---- the record model ----

  @Test
  void everyRecordHasExactlyOneFileCurrentAtTheRootClosedUnderHistory() {
    for (var record : scenario.records.values()) {
      var closed = !record.validity().isOpenValidity() || !record.validity().isCurrentRecord();
      var expected = (closed ? "history/" : "") + record.id() + ".md";
      assertThat(FIXTURE.resolve(expected)).as(record.id()).exists();
      assertThat(FIXTURE.resolve(closed ? record.id() + ".md" : "history/" + record.id() + ".md"))
          .doesNotExist();
    }
    assertThat(recordFiles()).hasSize(scenario.records.size());
  }

  @Test
  void everyFrontMatterValueIsTheRecordModelsValue() throws IOException {
    for (var file : recordFiles()) {
      var fm = frontMatter(file);
      var record = scenario.records.get((String) fm.get("memory.id"));
      assertThat(record).as("%s names a scenario record", file).isNotNull();

      var expected = new LinkedHashMap<String, Object>();
      expected.put("type", record.typeId());
      expected.put("name", record.id());
      expected.put("description", firstLine(record.content()));
      if (!record.validity().isOpenValidity() || !record.validity().isCurrentRecord()) {
        expected.put("status", "deprecated");
      } else {
        com.integrallis.memory.api.model.AuthoredStatus.of(record.metadata())
            .ifPresent(s -> expected.put("status", s.declared()));
      }
      expected.put(
          "generated",
          Map.of(
              "by",
              "authority:" + WriteAuthority.of(record.metadata()).map(Enum::name).orElse("UNKNOWN"),
              "at",
              record.validity().recordedAt().toString()));
      var verifications = Verification.allOf(record.metadata());
      if (!verifications.isEmpty()) {
        expected.put(
            "verified", verifications.stream().map(ProjectionFormatTest::verified).toList());
      }
      // #59: an attested value carries OKF's attestation key; an asserted one does not.
      com.integrallis.memory.api.provenance.Attestation.of(record.metadata())
          .ifPresent(
              a -> {
                var flat = new LinkedHashMap<String, String>();
                a.metadata()
                    .forEach(
                        (k, v) ->
                            flat.put(
                                k.substring(
                                    com.integrallis.memory.api.provenance.Attestation.PREFIX
                                        .length()),
                                v));
                expected.put("attestation", flat);
              });
      expected.put("memory.id", record.id());
      expected.put("memory.tenant", record.scope().tenantId());
      expected.put("memory.scope", record.scope().scopeId());
      record.scope().agentId().ifPresent(a -> expected.put("memory.agent", a));
      record.scope().sessionId().ifPresent(s -> expected.put("memory.session", s));
      expected.put("memory.contentHash", record.contentHash());
      var validity = record.validity();
      expected.put("memory.validFrom", validity.validFrom().toString());
      if (!validity.isOpenValidity()) {
        expected.put("memory.validTo", validity.validTo().toString());
      }
      expected.put("memory.recordedAt", validity.recordedAt().toString());
      if (!validity.isCurrentRecord()) {
        expected.put("memory.expiredAt", validity.expiredAt().toString());
      }
      if (!validity.isOpenValidity()) {
        expected.put("memory.invalidations", invalidations(validity));
      }
      var rest = new java.util.TreeMap<>(record.metadata());
      rest.remove(WriteAuthority.KEY);
      rest.remove(Verification.VERIFIED_KEY);
      if (!rest.isEmpty()) {
        expected.put("memory.metadata", rest);
      }

      assertThat(fm).as(file.toString()).containsExactlyEntriesOf(expected);
      assertThat(content(file)).isEqualTo(record.content());
    }
  }

  /** #59: the fixture holds both kinds, and the projection tells them apart by the OKF key. */
  @Test
  void anAttestedRecordIsDistinguishableFromAnAssertedOneInItsFile() throws IOException {
    var kinds = new java.util.TreeMap<String, String>();
    for (var file : recordFiles()) {
      var fm = frontMatter(file);
      var record = scenario.records.get((String) fm.get("memory.id"));
      var kind = com.integrallis.memory.api.provenance.ProvenanceKind.of(record.metadata());
      assertThat(fm.containsKey("attestation"))
          .as(file.toString())
          .isEqualTo(kind == com.integrallis.memory.api.provenance.ProvenanceKind.ATTESTED);
      kinds.put(record.id(), kind.declared());
    }
    assertThat(kinds).containsEntry("invoice-total", "attested").containsValue("asserted");
  }

  /** The hash a file states is recomputable from the file alone — the write path's (#15) check. */
  @Test
  void aFilesContentHashIsRecomputableFromTheFileAlone() throws IOException {
    for (var file : recordFiles()) {
      var fm = frontMatter(file);
      var metadata = new HashMap<String, String>();
      @SuppressWarnings("unchecked")
      var rest = (Map<String, String>) fm.getOrDefault("memory.metadata", Map.of());
      metadata.putAll(rest);
      @SuppressWarnings("unchecked")
      var verified = (List<Map<String, String>>) fm.getOrDefault("verified", List.of());
      if (!verified.isEmpty()) {
        metadata.put(
            Verification.VERIFIED_KEY,
            Verification.encode(
                verified.stream()
                    .map(
                        v ->
                            new Verification(
                                v.get("by").substring("writer:".length()),
                                Instant.parse(v.get("at")),
                                Trust.valueOf(v.get("trust")),
                                Optional.ofNullable(v.get("note"))))
                    .toList()));
      }
      var scope = MemoryScope.of((String) fm.get("memory.tenant"), (String) fm.get("memory.scope"));
      var at = Instant.parse((String) fm.get("memory.recordedAt"));
      var rebuilt =
          new MemoryRecord(
              (String) fm.get("memory.id"),
              scope,
              (String) fm.get("type"),
              content(file),
              metadata,
              TemporalValidity.startingAt(at, at),
              at,
              0L,
              MemoryRecord.DEFAULT_IMPORTANCE,
              com.integrallis.memory.api.security.AccessPolicy.defaults());

      assertThat(rebuilt.contentHash()).as(file.toString()).isEqualTo(fm.get("memory.contentHash"));
    }
  }

  // ---- the index ----

  @Test
  void memoryMdListsEveryCurrentRecordInIdOrderThenTheClosedReadings() throws IOException {
    var lines = bodyLines(FIXTURE.resolve("MEMORY.md"));
    var current =
        scenario.records.values().stream()
            .filter(r -> r.validity().isOpenValidity() && r.validity().isCurrentRecord())
            .map(MemoryRecord::id)
            .sorted()
            .toList();

    assertThat(lines).hasSize(current.size() + 1);
    for (var i = 0; i < current.size(); i++) {
      var m = MEMORY_LINE.matcher(lines.get(i));
      assertThat(m.matches()).as(lines.get(i)).isTrue();
      assertThat(m.group(1)).isEqualTo(current.get(i));
      assertThat(m.group(2)).isEqualTo(current.get(i) + ".md");
      assertThat(m.group(3))
          .isEqualTo(firstLine(scenario.records.get(current.get(i)).content()))
          .hasSizeLessThanOrEqualTo(150);
    }
    var closed = MEMORY_LINE.matcher(lines.getLast());
    assertThat(closed.matches()).isTrue();
    assertThat(closed.group(2)).isEqualTo("history/CLOSED.md");
  }

  /** The scope id is the data subject; only record files, which erasure deletes, may name it. */
  @Test
  void navigationFilesNameNoTenantOrScope() throws IOException {
    for (var nav : List.of("index.md", "MEMORY.md", "history/index.md", "history/CLOSED.md")) {
      assertThat(Files.readString(FIXTURE.resolve(nav)))
          .as(nav)
          .doesNotContain(ProjectionScenario.SCOPE.tenantId())
          .doesNotContain(ProjectionScenario.SCOPE.scopeId());
    }
  }

  // ---- the log ----

  @Test
  void logMdIsTheJournalNewestFirstGroupedByUtcDate() throws IOException {
    var body = Files.readString(FIXTURE.resolve("log.md"));
    var parsed = new ArrayList<AdmissionJournal.Entry>();
    String date = null;
    for (var line : body.split("\n")) {
      if (line.startsWith("## ")) {
        date = line.substring(3);
        continue;
      }
      if (!line.startsWith("- ")) {
        continue;
      }
      var m = LOG_LINE.matcher(line);
      assertThat(m.matches()).as(line).isTrue();
      parsed.add(
          new AdmissionJournal.Entry(
              Long.parseLong(m.group(2)),
              Instant.parse(date + "T" + m.group(1) + "Z"),
              ProjectionScenario.SCOPE.segmentKey(),
              m.group(4),
              AdmissionJournal.Outcome.valueOf(m.group(3)),
              Optional.ofNullable(m.group(7)),
              Optional.ofNullable(m.group(8)),
              Optional.ofNullable(m.group(5)),
              m.group(9),
              m.group(6).equals("unknown")
                  ? Optional.empty()
                  : Optional.of(WriteAuthority.valueOf(m.group(6)))));
    }

    // log.md does not render a line's agent (#307), so the scenario's lines are compared without
    // it.
    assertThat(parsed)
        .containsExactlyElementsOf(
            scenario.journal.reversed().stream().map(ProjectionFormatTest::withoutAgent).toList());
    for (var entry : parsed) {
      assertThat(body).contains("## " + entry.at().atZone(ZoneOffset.UTC).toLocalDate());
    }
  }

  private static AdmissionJournal.Entry withoutAgent(AdmissionJournal.Entry entry) {
    return new AdmissionJournal.Entry(
        entry.sequence(),
        entry.at(),
        entry.scope(),
        entry.recordId(),
        entry.outcome(),
        entry.subject(),
        entry.predicate(),
        entry.otherId(),
        entry.detail(),
        entry.authority());
  }

  // ---- the spec ----

  @Test
  void theSpecDocumentsExactlyTheKeysTheFixtureUses() throws IOException {
    var documented = new TreeSet<String>();
    var row = Pattern.compile("^\\| `([^`]+)` \\|");
    var inKeyTable = false;
    for (var line : Files.readAllLines(SPEC)) {
      if (line.startsWith("## ")) {
        inKeyTable = line.equals("## Front-matter keys");
        continue;
      }
      if (!inKeyTable) {
        continue;
      }
      var m = row.matcher(line);
      if (m.find()) {
        documented.add(m.group(1));
      }
    }
    var used = new TreeSet<String>();
    try (Stream<Path> walk = Files.walk(FIXTURE)) {
      for (var file : walk.filter(p -> p.toString().endsWith(".md")).toList()) {
        if (!file.getFileName().toString().equals("log.md")
            && !(file.getFileName().toString().equals("index.md")
                && !file.getParent().equals(FIXTURE))) {
          used.addAll(frontMatter(file).keySet());
        }
      }
    }

    assertThat(documented).containsExactlyElementsOf(used);
  }

  // ---- helpers ----

  /** The description rule: the content's first line, whitespace collapsed, at most 150 chars. */
  static String firstLine(String content) {
    var line = content.strip().split("\n", 2)[0].strip().replaceAll("\\s+", " ");
    return line.length() <= 150 ? line : line.substring(0, 149) + "…";
  }

  private static Map<String, Object> verified(Verification v) {
    var out = new LinkedHashMap<String, Object>();
    out.put("by", "writer:" + v.by());
    out.put("at", v.at().toString());
    out.put("trust", v.conferred().name());
    v.note().ifPresent(n -> out.put("note", n));
    return out;
  }

  private static List<Map<String, Object>> invalidations(TemporalValidity validity) {
    return validity.invalidations().stream()
        .sorted(
            java.util.Comparator.comparing(
                    com.integrallis.memory.api.temporal.InvalidationClaim::at)
                .thenComparing(c -> c.recordedAt()))
        .map(
            c -> {
              var out = new LinkedHashMap<String, Object>();
              out.put("at", c.at().toString());
              out.put("reason", c.reason().name());
              out.put("by", "writer:" + c.writerId());
              out.put("recordedAt", c.recordedAt().toString());
              c.causeContentHash().ifPresent(h -> out.put("causeContentHash", h));
              c.provenanceRef().ifPresent(r -> out.put("provenanceRef", r));
              return (Map<String, Object>) out;
            })
        .toList();
  }

  static List<Path> recordFiles() {
    var reserved = Set.of("index.md", "log.md", "MEMORY.md", "CLOSED.md");
    try (Stream<Path> walk = Files.walk(FIXTURE)) {
      return walk.filter(Files::isRegularFile)
          .filter(p -> !reserved.contains(p.getFileName().toString()))
          .sorted()
          .toList();
    } catch (IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  @SuppressWarnings("unchecked")
  static Map<String, Object> frontMatter(Path file) throws IOException {
    var text = Files.readString(file, StandardCharsets.UTF_8);
    assertThat(text).startsWith("---\n");
    var end = text.indexOf("\n---\n", 3);
    var yaml = new Yaml(new SafeConstructor(new LoaderOptions()));
    var loaded = (Map<String, Object>) yaml.load(text.substring(4, end + 1));
    return loaded == null ? Map.of() : loaded;
  }

  /** The record's content: the body up to the links trailer, without the final newline. */
  static String content(Path file) throws IOException {
    var text = Files.readString(file, StandardCharsets.UTF_8);
    var body = text.substring(text.indexOf("\n---\n", 3) + 5);
    var trailer = body.indexOf("\n\n" + LINKS_MARKER + "\n");
    var content = trailer >= 0 ? body.substring(0, trailer + 1) : body;
    assertThat(content).endsWith("\n");
    return content.substring(0, content.length() - 1);
  }

  private static List<String> bodyLines(Path file) throws IOException {
    var text = Files.readString(file, StandardCharsets.UTF_8);
    var body = text.substring(text.indexOf("\n---\n", 3) + 5);
    return body.lines().filter(l -> !l.isBlank()).toList();
  }

  private static void copyTree(Path from, Path to) throws IOException {
    try (Stream<Path> walk = Files.walk(from)) {
      for (var source : walk.toList()) {
        var target = to.resolve(from.relativize(source).toString());
        if (Files.isDirectory(source)) {
          Files.createDirectories(target);
        } else {
          Files.copy(source, target);
        }
      }
    }
  }

  private static Path resource(String name) {
    try {
      return Path.of(ProjectionFormatTest.class.getClassLoader().getResource(name).toURI());
    } catch (java.net.URISyntaxException e) {
      throw new IllegalStateException(e);
    }
  }
}
