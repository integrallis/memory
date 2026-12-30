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
package com.integrallis.memory.cli;

import com.integrallis.memory.api.admission.AdmissionJournal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

/**
 * The reading verbs: {@code recall}, {@code get}, {@code list}, {@code history}, {@code log} and
 * {@code blame}. None writes, with one opt-in exception: {@code recall --touch} records each read.
 *
 * <p>Point in time, everywhere: {@code --as-of T} asks what was true in the world at T (valid
 * time); {@code --known-at T} asks what the store held as current at T (transaction time). Given
 * alone, {@code --known-at} also sets the valid time to T, so it reads the store as it stood then.
 */
final class ReadCommands {

  private ReadCommands() {}

  /** The valid time a point-in-time read asks about: --as-of, else --known-at, else now. */
  static Instant asOf(Optional<Instant> asOf, Optional<Instant> knownAt, Instant now) {
    return asOf.or(() -> knownAt).orElse(now);
  }

  /** {@code memory recall QUERY}: what the principal may see, best first. */
  @Command(
      name = "recall",
      mixinStandardHelpOptions = true,
      versionProvider = MemoryCli.Version.class,
      description = {
        "Recall memories for a query, best first, as the principal may see them.",
        "A read by default: nothing is written. --touch records each read (access count and"
            + " last access), which changes later rankings."
      })
  static final class Recall extends BackendCommand {

    @Parameters(index = "0", paramLabel = "QUERY", description = "What to recall.")
    String query;

    @Option(
        names = {"-k", "--limit"},
        paramLabel = "N",
        defaultValue = "10",
        description = "How many memories to return (default ${DEFAULT-VALUE}).")
    int limit;

    @Option(
        names = "--as-of",
        paramLabel = "TIME",
        description = "What was true at TIME (valid time).")
    String asOf;

    @Option(
        names = "--known-at",
        paramLabel = "TIME",
        description = "What the store held as current at TIME (transaction time).")
    String knownAt;

    @Option(
        names = {"-t", "--type"},
        paramLabel = "TYPE",
        description = "Only memories of this type.")
    String type;

    @Option(names = "--touch", description = "Record each read (off by default).")
    boolean touch;

    @Option(
        names = "--explain",
        description =
            "Report what each signal contributed to each result's rank: every ranking that placed"
                + " it, then fusion, as rank and score (off by default).")
    boolean explain;

    @Option(
        names = "--context-chars",
        paramLabel = "N",
        description =
            "Return a labelled, credential-redacted context block capped at N characters, including framing (30..65536); incompatible with --explain.")
    Integer contextChars;

    @Override
    CliDocument run(Backend backend) {
      if (limit <= 0) {
        throw CliException.usage("--limit must be positive, not " + limit);
      }
      if (contextChars != null && (contextChars < 30 || contextChars > 65536 || explain)) {
        throw CliException.usage(
            "--context-chars must be 30..65536 and cannot be combined with --explain");
      }
      var known = instant("--known-at", knownAt);
      var valid = instant("--as-of", asOf).or(() -> known);
      var request =
          new Backend.Recall(query, limit, valid, known, Optional.ofNullable(type), touch);
      // #71: with --explain, each result carries what each signal contributed, as REST reports it.
      var recalled =
          explain
              ? backend.recallExplained(request)
              : backend.recall(request).stream()
                  .map(record -> new Backend.Explained(record, Map.of()))
                  .toList();
      if (contextChars != null) {
        var formatter =
            new com.integrallis.memory.facade.coding.CodingContextFormatter(
                com.integrallis.memory.facade.coding.CodingContextFormatter.DEFAULT_LABEL,
                contextChars);
        var text =
            formatter.formatContent(
                recalled.stream().map(item -> item.record().content()).toList());
        return CliDocument.of("context", Map.of("text", text, "maxChars", contextChars), text);
      }
      var now = Instant.now();
      var items = new ArrayList<Map<String, Object>>();
      var text = new StringBuilder();
      var rank = 1;
      for (var explained : recalled) {
        var record = explained.record();
        var item = new LinkedHashMap<String, Object>();
        item.put("rank", rank);
        item.putAll(record.fields(now));
        if (explain) {
          item.put("explain", explained.explain());
        }
        items.add(item);
        text.append(rank).append(". ").append(record.line(now)).append('\n');
        if (explain) {
          text.append("   explain: ").append(explained.explain()).append('\n');
        }
        rank++;
      }
      return CliDocument.list("recall", "memory", items, text.toString());
    }
  }

  /** {@code memory get ID}: one memory, any version, or the version true at a time. */
  @Command(
      name = "get",
      mixinStandardHelpOptions = true,
      versionProvider = MemoryCli.Version.class,
      description = {
        "Show one memory by id, any version.",
        "With --as-of or --known-at, show the version of that memory that held then: an update"
            + " made later does not change the answer. Exits 6 when none held."
      })
  static final class Get extends BackendCommand {

    @Parameters(index = "0", paramLabel = "ID", description = "Any version's id.")
    String id;

    @Option(
        names = "--as-of",
        paramLabel = "TIME",
        description = "The version true at TIME (valid time).")
    String asOf;

    @Option(
        names = "--known-at",
        paramLabel = "TIME",
        description = "The version the store held as current at TIME (transaction time).")
    String knownAt;

    @Override
    CliDocument run(Backend backend) {
      var known = instant("--known-at", knownAt);
      var valid = instant("--as-of", asOf);
      CliRecord found;
      if (valid.isEmpty() && known.isEmpty()) {
        found = backend.get(id).orElseThrow(() -> CliException.notFound("no memory " + id));
      } else {
        var versions = backend.versions(id);
        if (versions.isEmpty()) {
          throw CliException.notFound("no memory " + id);
        }
        var at = asOf(valid, known, Instant.now());
        // The latest version that held, should more than one (a backdated correction).
        found =
            versions.reversed().stream()
                .filter(version -> version.holdsAt(at, known))
                .findFirst()
                .orElseThrow(
                    () ->
                        CliException.notFound(
                            "no version of "
                                + id
                                + " held at "
                                + at
                                + known.map(k -> " as known at " + k).orElse("")));
      }
      var now = Instant.now();
      var fields = found.fields(now);
      return CliDocument.of("memory", fields, CliDocument.columns(found.rows(now), ""));
    }
  }

  /** {@code memory list}: the segment's memories. */
  @Command(
      name = "list",
      mixinStandardHelpOptions = true,
      versionProvider = MemoryCli.Version.class,
      description = {
        "List the memories the principal may read, oldest first: the current ones by default,"
            + " every version with --all.",
        "--since narrows to memories recorded, replaced or closed at or after a time."
      })
  static final class ListMemories extends BackendCommand {

    @Option(names = "--current", description = "Only current memories (the default).")
    boolean current;

    @Option(names = "--all", description = "Every version, closed and replaced ones included.")
    boolean all;

    @Option(
        names = {"-t", "--type"},
        paramLabel = "TYPE",
        description = "Only memories of this type.")
    String type;

    @Option(
        names = "--since",
        paramLabel = "TIME",
        description = "Only memories whose transaction time moved at or after TIME.")
    String since;

    @Override
    CliDocument run(Backend backend) {
      if (current && all) {
        throw CliException.usage("--current and --all are exclusive; give one");
      }
      var items = new ArrayList<Map<String, Object>>();
      var text = new StringBuilder();
      var records = backend.records(instant("--since", since));
      var now = Instant.now();
      for (var record : records) {
        if ((all || record.isCurrent(now)) && (type == null || type.equals(record.type()))) {
          items.add(record.fields(now));
          text.append(record.line(now)).append('\n');
        }
      }
      return CliDocument.list("memories", "memory", items, text.toString());
    }
  }

  /** {@code memory history ID}: every version and the decisions that made it. */
  @Command(
      name = "history",
      mixinStandardHelpOptions = true,
      versionProvider = MemoryCli.Version.class,
      description = {
        "Every version of a memory, oldest first, each with the journal's decisions about it.",
        "decisions is null when no journal is kept, which is not the same as none."
      })
  static final class History extends BackendCommand {

    @Parameters(index = "0", paramLabel = "ID", description = "Any version's id.")
    String id;

    @Override
    CliDocument run(Backend backend) {
      var versions = backend.versions(id);
      if (versions.isEmpty()) {
        throw CliException.notFound("no memory " + id);
      }
      var journal = backend.journal();
      var now = Instant.now();
      var items = new ArrayList<Map<String, Object>>();
      var text = new StringBuilder();
      for (var version : versions) {
        var item = version.fields(now);
        List<Map<String, Object>> decisions = null;
        text.append(version.line(now)).append('\n');
        if (journal.isPresent()) {
          decisions = new ArrayList<>();
          for (var entry : journal.get()) {
            if (entry.recordId().equals(version.id())) {
              decisions.add(decision(entry));
              text.append("    ").append(decisionLine(entry)).append('\n');
            }
          }
        }
        item.put("decisions", decisions);
        items.add(item);
      }
      if (journal.isEmpty()) {
        text.append("(no journal is kept, so no decisions are shown)\n");
      }
      return CliDocument.list("history", "version", items, text.toString());
    }
  }

  /** {@code memory log}: the admission journal. */
  @Command(
      name = "log",
      mixinStandardHelpOptions = true,
      versionProvider = MemoryCli.Version.class,
      description = {
        "The admission journal as the principal may read it, in sequence order: decisions about"
            + " memories the principal can read, and lines naming no stored memory (discards,"
            + " settled tasks, forgets), which under agent privacy an agent sees only when it"
            + " produced them.",
        "Exits 1 when no journal is kept."
      })
  static final class Log extends BackendCommand {

    @Option(
        names = "--since",
        paramLabel = "TIME",
        description = "Only decisions taken at or after TIME.")
    String since;

    @Option(
        names = "--outcome",
        paramLabel = "OUTCOME",
        completionCandidates = BackendCommand.Outcomes.class,
        description = "Only decisions with this outcome: ${COMPLETION-CANDIDATES}.")
    String outcome;

    @Override
    CliDocument run(Backend backend) {
      var from = instant("--since", since);
      AdmissionJournal.Outcome wanted = null;
      if (outcome != null) {
        try {
          wanted =
              AdmissionJournal.Outcome.valueOf(outcome.strip().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException unknown) {
          throw CliException.usage(
              "--outcome must be one of "
                  + java.util.Arrays.toString(AdmissionJournal.Outcome.values()));
        }
      }
      var journal =
          backend
              .journal()
              .orElseThrow(
                  () ->
                      new CliException(
                          ExitCode.ERROR,
                          "no readable journal: the store keeps none"
                              + " (memory-server: memory.server.audit.journal)"));
      var items = new ArrayList<Map<String, Object>>();
      var text = new StringBuilder();
      for (var entry : journal) {
        if (from.isPresent() && entry.at().isBefore(from.get())) {
          continue;
        }
        if (wanted != null && entry.outcome() != wanted) {
          continue;
        }
        items.add(decision(entry));
        text.append(decisionLine(entry)).append('\n');
      }
      return CliDocument.list("log", "decision", items, text.toString());
    }
  }

  /** {@code memory blame ID}: who wrote each version, under which authority, and when. */
  @Command(
      name = "blame",
      mixinStandardHelpOptions = true,
      versionProvider = MemoryCli.Version.class,
      description = {
        "For each version of a memory: who wrote it, under which authority, when it was recorded"
            + " and true, and what closed it.",
        "The writer is the agent the version is scoped to, else the user it is about."
      })
  static final class Blame extends BackendCommand {

    @Parameters(index = "0", paramLabel = "ID", description = "Any version's id.")
    String id;

    @Override
    CliDocument run(Backend backend) {
      var versions = backend.versions(id);
      if (versions.isEmpty()) {
        throw CliException.notFound("no memory " + id);
      }
      var items = new ArrayList<Map<String, Object>>();
      var rows = new ArrayList<String[]>();
      for (var version : versions) {
        var item = new LinkedHashMap<String, Object>();
        item.put("id", version.id());
        item.put("writer", version.writer());
        item.put("agent", version.agent().orElse(null));
        item.put("authority", version.authority().orElse(null));
        item.put("recordedAt", version.validity().recordedAt().toString());
        item.put("validFrom", version.validity().validFrom().toString());
        item.put(
            "validTo",
            version.validity().isOpenValidity() ? null : version.validity().validTo().toString());
        item.put("endedBy", version.endedBy().map(CliRecord::claim).orElse(null));
        item.put("supersededBy", version.supersededBy().orElse(null));
        item.put("contentHash", version.contentHash());
        item.put("content", version.content());
        items.add(item);
        rows.add(
            new String[] {
              version.id(),
              version.validity().recordedAt()
                  + "  "
                  + version.writer()
                  + "  "
                  + version.authority().orElse("-")
                  + version
                      .endedBy()
                      .map(c -> "  closed " + c.at() + " " + c.reason() + " by " + c.writerId())
                      .orElse("")
                  + "  "
                  + version.content()
            });
      }
      return CliDocument.list("blame", "version", items, CliDocument.columns(rows, ""));
    }
  }
}
