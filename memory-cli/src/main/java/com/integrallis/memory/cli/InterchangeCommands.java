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

import com.integrallis.memory.core.okf.OkfExport;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/**
 * The commands that move memory in or out of a segment as a whole: {@code export} and {@code
 * import} (OKF v0.2 bundles, #19 and #20), {@code forget} (a scoped retirement, previewed first,
 * #85) and {@code erase} (a segment's bytes removed, #317). Each reaches the same library operation
 * embedded and remote: the facade's {@code exportOkf}, {@code importOkf}, {@code forgetPreview} and
 * {@code forgetApply}, and {@code erase}, or memory-server's routes over them.
 */
final class InterchangeCommands {

  private InterchangeCommands() {}

  /** {@code memory export --okf DIR}: the segment as an OKF bundle in a new directory. */
  @Command(
      name = "export",
      mixinStandardHelpOptions = true,
      versionProvider = MemoryCli.Version.class,
      description = {
        "Export the segment as an OKF v0.2 bundle into DIR, which must be empty or absent: an"
            + " export never overwrites (exit 4 otherwise).",
        "Only what the principal may read is exported. A bundle that came from an import goes"
            + " back to its own paths and keys, so importing the export into an empty store gives"
            + " the same records."
      })
  static final class Export extends BackendCommand {

    @Option(
        names = "--okf",
        paramLabel = "DIR",
        required = true,
        description = "Write an OKF v0.2 bundle into DIR.")
    Path dir;

    @Override
    CliDocument run(Backend backend) {
      requireEmpty(dir);
      var tree = backend.exportOkf();
      try {
        OkfExport.writeTree(tree, dir);
      } catch (IllegalStateException exists) {
        throw new CliException(ExitCode.CONFLICT, exists.getMessage(), exists);
      } catch (IllegalArgumentException unsafe) {
        throw new CliException(ExitCode.ERROR, unsafe.getMessage(), unsafe);
      } catch (IOException e) {
        throw new UncheckedIOException("cannot write the bundle into " + dir, e);
      }
      var fields = new LinkedHashMap<String, Object>();
      fields.put("format", "okf-0.2");
      fields.put("directory", dir.toString());
      fields.put("fileCount", tree.size());
      fields.put("files", List.copyOf(tree.keySet()));
      return CliDocument.of("exported", fields, "exported " + tree.size() + " files to " + dir);
    }

    private static void requireEmpty(Path dir) {
      if (Files.isDirectory(dir)) {
        try (var entries = Files.list(dir)) {
          if (entries.findAny().isPresent()) {
            throw new CliException(
                ExitCode.CONFLICT, dir + " is not empty; an export never overwrites");
          }
        } catch (IOException e) {
          throw new UncheckedIOException("cannot read " + dir, e);
        }
      } else if (Files.exists(dir)) {
        throw new CliException(
            ExitCode.CONFLICT, dir + " is not a directory; an export never overwrites");
      }
    }
  }

  /** {@code memory import --okf DIR}: an OKF bundle into the principal's own scope. */
  @Command(
      name = "import",
      mixinStandardHelpOptions = true,
      versionProvider = MemoryCli.Version.class,
      description = {
        "Import the OKF bundle in DIR: each concept is admitted with the authority IMPORT,"
            + " deduplicated, contradiction-checked and judged by the write policy, so a second"
            + " import of the same bundle writes nothing.",
        "Prints the import report: each concept's outcome, and the keys kept only as okf.*"
            + " metadata. Exits 3, with nothing written, when the write policy does not admit"
            + " IMPORT."
      })
  static final class Import extends BackendCommand {

    @Option(
        names = "--okf",
        paramLabel = "DIR",
        required = true,
        description = "Read an OKF bundle from DIR.")
    Path dir;

    @Override
    CliDocument run(Backend backend) {
      var report = backend.importOkf(dir);
      var fields = new LinkedHashMap<String, Object>();
      fields.put("directory", dir.toString());
      fields.putAll(report);
      var text = new StringBuilder();
      text.append("imported ").append(dir).append(": ").append(report.get("counts")).append('\n');
      if (report.get("items") instanceof List<?> items) {
        for (var item : items) {
          if (item instanceof Map<?, ?> row) {
            text.append(row.get("outcome"))
                .append("  ")
                .append(row.get("conceptId"))
                .append(row.get("detail") == null || "".equals(row.get("detail")) ? "" : "  ")
                .append(row.get("detail") == null ? "" : row.get("detail"))
                .append('\n');
          }
        }
      }
      return CliDocument.of("imported", fields, text.toString());
    }
  }

  /** {@code memory forget}: a scoped forget, previewed, then applied against that preview. */
  @Command(
      name = "forget",
      mixinStandardHelpOptions = true,
      versionProvider = MemoryCli.Version.class,
      description = {
        "Forget the user's current memories a selector matches. Without --apply it is a dry run:"
            + " it lists what would be forgotten (at most 100 ids) and the segment's state hash,"
            + " and retires nothing.",
        "With --apply and --expect-state STATE, the state of the dry run you reviewed, it"
            + " retires them, only if the segment is still in that state (exit 4 otherwise), and"
            + " prints the certificate. A forget retires, it never deletes; erase removes bytes."
      })
  static final class Forget extends BackendCommand {

    @Option(
        names = {"-t", "--type"},
        paramLabel = "TYPE",
        description = "Memories of this type.")
    String type;

    @Option(
        names = "--predicate",
        paramLabel = "PREDICATE",
        description = "Claims with this predicate, as stored.")
    String predicate;

    @Option(names = "--from", paramLabel = "TIME", description = "Recorded at or after TIME.")
    String from;

    @Option(names = "--to", paramLabel = "TIME", description = "Recorded at or before TIME.")
    String to;

    @Option(
        names = "--query",
        paramLabel = "TEXT",
        description = "What recall answers for TEXT (read without recording an access).")
    String query;

    @Option(
        names = "--limit",
        paramLabel = "N",
        description = "With --query: how many of recall's answers it takes, 1 to 100 (default 10).")
    Integer limit;

    @Option(names = "--apply", description = "Retire what the dry run lists.")
    boolean apply;

    @Option(
        names = "--expect-state",
        paramLabel = "STATE",
        description = "With --apply: the state hash of the dry run you reviewed.")
    String expectState;

    @Option(
        names = "--ids",
        paramLabel = "ID",
        split = ",",
        description = "With --apply: retire only these ids of the dry run (comma-separated).")
    List<String> ids;

    @Option(
        names = "--authority",
        paramLabel = "AUTHORITY",
        defaultValue = "HUMAN",
        completionCandidates = BackendCommand.Authorities.class,
        description =
            "With --apply: the write authority: ${COMPLETION-CANDIDATES} (default"
                + " ${DEFAULT-VALUE}).")
    String authority;

    @Option(
        names = "--reason",
        paramLabel = "TEXT",
        description = "With --apply: why, journalled and certified.")
    String reason;

    @Override
    CliDocument run(Backend backend) {
      requireUser(invocation(), "forget");
      if (type == null && predicate == null && from == null && to == null && query == null) {
        throw CliException.usage(
            "name what to forget: --type, --predicate, --from, --to or --query (any combination)");
      }
      if (limit != null && query == null) {
        throw CliException.usage("--limit is given with --query");
      }
      if (!apply && (expectState != null || ids != null || reason != null)) {
        throw CliException.usage("--expect-state, --ids and --reason are given with --apply");
      }
      if (apply && expectState == null) {
        throw CliException.usage(
            "--apply needs --expect-state STATE: the state hash of the dry run you reviewed");
      }
      var chosen = authority(authority);
      var preview =
          backend.forgetPreview(
              new Backend.ForgetQuery(
                  Optional.ofNullable(type),
                  Optional.ofNullable(predicate),
                  instant("--from", from),
                  instant("--to", to),
                  Optional.ofNullable(query),
                  Optional.ofNullable(limit)));
      if (!apply) {
        return CliDocument.of(
            "forget-preview",
            preview,
            preview.get("total")
                + " matched, "
                + ((List<?>) preview.get("ids")).size()
                + " listed; nothing retired\nstate "
                + preview.get("state")
                + "\n"
                + String.join("\n", strings(preview.get("ids"))));
      }
      if (!expectState.equals(preview.get("state"))) {
        throw new CliException(
            ExitCode.CONFLICT,
            "the segment moved since the dry run you reviewed: its state is now "
                + preview.get("state")
                + ", not "
                + expectState
                + "; nothing was forgotten. Preview again");
      }
      var certificate =
          backend.forgetApply(
              (String) preview.get("previewId"),
              Optional.ofNullable(ids),
              chosen,
              Optional.ofNullable(reason));
      var fields = new LinkedHashMap<String, Object>();
      fields.put("preview", preview);
      fields.put("certificate", certificate);
      return CliDocument.of(
          "forgotten",
          fields,
          "forgot "
              + ((List<?>) certificate.get("forgotten")).size()
              + " memories under "
              + certificate.get("previewId")
              + "\n"
              + String.join("\n", strings(certificate.get("forgotten"))));
    }
  }

  /** {@code memory erase}: the user's whole segment removed, on the record. */
  @Command(
      name = "erase",
      mixinStandardHelpOptions = true,
      versionProvider = MemoryCli.Version.class,
      description = {
        "Erase the user's whole segment: every memory, its indexes and its journal lines leave"
            + " the store. Irreversible; --dry-run reports what would go.",
        "Off unless enabled (remote: memory.server.erasure.enabled; embedded:"
            + " MEMORY_ERASURE_ENABLED=true), exit 6 otherwise. Authorised by an erasure"
            + " authority that denies by default (exit 3), shown the credential in"
            + " MEMORY_ERASURE_CREDENTIAL. --confirm-segment must restate TENANT/USER."
      })
  static final class Erase extends BackendCommand {

    @Option(
        names = "--request-id",
        paramLabel = "ID",
        required = true,
        description = "The erasure request being fulfilled, from the privacy process.")
    String requestId;

    @Option(
        names = "--issued-by",
        paramLabel = "WHO",
        description = "Who is performing the erasure, for the certificate (required to erase).")
    String issuedBy;

    @Option(
        names = "--confirm-segment",
        paramLabel = "TENANT/USER",
        description = "The segment being erased, restated by hand (required to erase).")
    String confirmSegment;

    @Option(names = "--dry-run", description = "Report what would be erased; erase nothing.")
    boolean dryRun;

    @Option(
        names = "--status",
        description =
            "Report where the erasure made under --request-id stands (PENDING until its bytes are"
                + " purged, then PURGED); erase nothing.")
    boolean status;

    @Override
    CliDocument run(Backend backend) {
      requireUser(invocation(), "erase");
      if (status) {
        if (issuedBy != null || confirmSegment != null || dryRun) {
          throw CliException.usage(
              "--status takes only --request-id, not --issued-by, --confirm-segment or --dry-run");
        }
        var found = backend.erasureStatus(requestId);
        return CliDocument.of(
            "erasure-status",
            found,
            found.get("segment")
                + " "
                + found.get("requestId")
                + ": "
                + found.get("purgeStatus")
                + " (deadline "
                + found.get("purgeDeadline")
                + ")");
      }
      if (issuedBy == null || confirmSegment == null) {
        throw CliException.usage("erase needs --issued-by and --confirm-segment");
      }
      var body = backend.erase(new Backend.Erase(requestId, issuedBy, confirmSegment, dryRun));
      if (dryRun) {
        return CliDocument.of(
            "erase-dry-run",
            body,
            "would erase " + body.get("wouldEraseRecords") + " memories of " + body.get("segment"));
      }
      return CliDocument.of(
          "erased",
          body,
          "erased "
              + body.get("recordsErased")
              + " memories of "
              + body.get("segment")
              + "; purge "
              + body.get("purgeStatus"));
    }
  }

  /** Forget and erasure act for the user's segment, as memory-server's routes do: no agent. */
  private static void requireUser(Invocation invocation, String command) {
    if (invocation.settings().agent().isPresent()) {
      throw CliException.usage(
          command + " acts for the user's whole segment and takes no --agent (MEMORY_AGENT)");
    }
  }

  private static List<String> strings(Object list) {
    var out = new ArrayList<String>();
    if (list instanceof List<?> items) {
      items.forEach(item -> out.add(String.valueOf(item)));
    }
    return out;
  }
}
