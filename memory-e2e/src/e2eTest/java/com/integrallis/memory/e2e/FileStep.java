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
package com.integrallis.memory.e2e;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * The {@code file} step: a file under the scenario's {@code ${cliDir}}, read or changed the way a
 * person or a coding agent at the shell changes it, between {@code cli} steps (#15: an edit to a
 * projected file, then {@code memory sync}).
 *
 * <p>{@code file: {path: P, write: TEXT}} writes the file (and its directories); {@code replace:
 * {from: A, to: B}} replaces every A in it, and fails the step when the file holds no A, so an edit
 * that would change nothing cannot pass silently; {@code delete: true} deletes it, failing when it
 * is absent; with none of these the file is only read. The answer's status is 0, its raw text the
 * file's text after the step (empty once deleted), so {@code contains} and {@code excludes} read
 * it. A path outside {@code ${cliDir}} is refused: a scenario edits its own files only.
 */
final class FileStep {

  private final Path root;

  FileStep(Path root) {
    this.root = root.toAbsolutePath().normalize();
  }

  ServerClient.Response run(JsonNode args) {
    var path = Path.of(args.path("path").asText()).toAbsolutePath().normalize();
    if (!path.startsWith(root) || path.equals(root)) {
      throw new IllegalArgumentException(
          "a file step names a file under " + root + ", not " + args.path("path").asText());
    }
    try {
      if (args.has("write")) {
        Files.createDirectories(path.getParent());
        Files.writeString(path, args.get("write").asText(), StandardCharsets.UTF_8);
      } else if (args.has("replace")) {
        var from = args.path("replace").path("from").asText();
        var to = args.path("replace").path("to").asText();
        var text = Files.readString(path, StandardCharsets.UTF_8);
        if (from.isEmpty() || !text.contains(from)) {
          throw new AssertionError(path + " does not contain '" + from + "'");
        }
        Files.writeString(path, text.replace(from, to), StandardCharsets.UTF_8);
      } else if (args.path("delete").asBoolean(false)) {
        if (!Files.deleteIfExists(path)) {
          throw new AssertionError(path + " does not exist, so it cannot be deleted");
        }
      } else if (!Files.exists(path)) {
        throw new AssertionError(path + " does not exist");
      }
      var text = Files.exists(path) ? Files.readString(path, StandardCharsets.UTF_8) : "";
      System.out.printf("[e2e] file %s:%n%s%n", path, text.strip());
      return new ServerClient.Response(
          0,
          text,
          MissingNode.getInstance(),
          java.net.http.HttpHeaders.of(Map.of(), (name, value) -> true));
    } catch (IOException e) {
      throw new UncheckedIOException("cannot change " + path, e);
    }
  }
}
