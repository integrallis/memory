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

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Optional;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

/**
 * The writing verbs: {@code remember}, {@code update}, {@code retract}. Each goes through admission
 * and the write policy as the settings' principal, carries a write authority, and never deletes: an
 * update supersedes and a retraction closes valid time.
 */
final class WriteCommands {

  private WriteCommands() {}

  /** {@code memory remember TEXT}: stores a memory through admission. */
  @Command(
      name = "remember",
      mixinStandardHelpOptions = true,
      versionProvider = MemoryCli.Version.class,
      description = {
        "Store a memory through admission: deduplicated, contradiction-checked, and judged by the"
            + " write policy.",
        "Prints the admission decision and the memory it left in place. A refusal exits 3."
      })
  static final class Remember extends BackendCommand {

    @Parameters(index = "0", paramLabel = "TEXT", description = "What to remember.")
    String text;

    @Option(
        names = {"-t", "--type"},
        paramLabel = "TYPE",
        defaultValue = "semantic",
        description = "The memory type (default ${DEFAULT-VALUE}).")
    String type;

    @Option(
        names = "--authority",
        paramLabel = "AUTHORITY",
        defaultValue = "HUMAN",
        completionCandidates = BackendCommand.Authorities.class,
        description = "The write authority: ${COMPLETION-CANDIDATES} (default ${DEFAULT-VALUE}).")
    String authority;

    @Option(
        names = "--valid-from",
        paramLabel = "TIME",
        description =
            "When it became true, if not now: a backdated fact. It is still recorded as known"
                + " from now.")
    String validFrom;

    @Option(
        names = "--subject",
        paramLabel = "SUBJECT",
        description = "The claim's subject; with a predicate, a later claim about both supersedes.")
    String subject;

    @Option(
        names = "--predicate",
        paramLabel = "PREDICATE",
        description = "The claim's relation, given with a subject.")
    String predicate;

    @Override
    CliDocument run(Backend backend) {
      if ((subject == null) != (predicate == null)) {
        throw CliException.usage("--subject and --predicate are given together or not at all");
      }
      var request =
          new Backend.Remember(
              text,
              type,
              authority(authority),
              instant("--valid-from", validFrom),
              Optional.ofNullable(subject),
              Optional.ofNullable(predicate));
      var written = backend.remember(request);
      var now = Instant.now();
      var fields = new LinkedHashMap<String, Object>();
      fields.put("decision", written.decision());
      fields.put("memory", written.record().fields(now));
      return CliDocument.of(
          "remembered", fields, written.decision() + "  " + written.record().line(now));
    }
  }

  /** {@code memory update ID --text TEXT}: replaces a memory with a new version. */
  @Command(
      name = "update",
      mixinStandardHelpOptions = true,
      versionProvider = MemoryCli.Version.class,
      description = {
        "Replace a memory with a new version. The old version is closed, never overwritten, and"
            + " stays readable by id and in history.",
        "With --if-match the update happens only if the memory is still at that content hash;"
            + " otherwise it exits 4 and nothing is written."
      })
  static final class Update extends BackendCommand {

    @Parameters(index = "0", paramLabel = "ID", description = "The memory to replace.")
    String id;

    @Option(
        names = "--text",
        paramLabel = "TEXT",
        required = true,
        description = "The new version's text.")
    String text;

    @Option(
        names = "--if-match",
        paramLabel = "HASH",
        description = "Only if the memory's content hash is still HASH (from get or list).")
    String ifMatch;

    @Option(
        names = "--authority",
        paramLabel = "AUTHORITY",
        defaultValue = "HUMAN",
        completionCandidates = BackendCommand.Authorities.class,
        description = "The write authority: ${COMPLETION-CANDIDATES} (default ${DEFAULT-VALUE}).")
    String authority;

    @Override
    CliDocument run(Backend backend) {
      var written = backend.update(id, text, authority(authority), Optional.ofNullable(ifMatch));
      var now = Instant.now();
      var fields = new LinkedHashMap<String, Object>();
      fields.put("decision", written.decision());
      fields.put("replaced", id);
      fields.put("memory", written.record().fields(now));
      return CliDocument.of(
          "updated", fields, written.decision() + "  " + written.record().line(now));
    }
  }

  /** {@code memory retract ID}: closes a memory's valid time; nothing is deleted. */
  @Command(
      name = "retract",
      mixinStandardHelpOptions = true,
      versionProvider = MemoryCli.Version.class,
      description = {
        "Retract a memory: its valid time closes now under a RETRACTED claim. Nothing is deleted;"
            + " it stays readable by id, in history, and as of earlier times.",
        "With --if-match the retraction happens only if the memory is still at that content"
            + " hash; otherwise it exits 4."
      })
  static final class Retract extends BackendCommand {

    @Parameters(index = "0", paramLabel = "ID", description = "The memory to retract.")
    String id;

    @Option(
        names = "--if-match",
        paramLabel = "HASH",
        description = "Only if the memory's content hash is still HASH.")
    String ifMatch;

    @Override
    CliDocument run(Backend backend) {
      var retracted = backend.retract(id, Optional.ofNullable(ifMatch));
      var now = Instant.now();
      var fields = new LinkedHashMap<String, Object>();
      fields.put("memory", retracted.fields(now));
      return CliDocument.of("retracted", fields, "RETRACTED  " + retracted.line(now));
    }
  }
}
