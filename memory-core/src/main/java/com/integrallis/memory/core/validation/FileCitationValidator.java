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
package com.integrallis.memory.core.validation;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.provenance.Validation;
import com.integrallis.memory.api.provenance.Validator;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Objects;

/**
 * Confirms a memory that cites a file location still says what it cites (#25): metadata {@code
 * citation.path} (relative to the root), {@code citation.lines} ({@code from-to}, 1-based,
 * inclusive) and {@code citation.text}. The cited lines containing the text confirm it; the file
 * present and the lines not containing it refute it; no citation, a missing file, lines out of
 * range or a path outside the root (including through symbolic links) are unresolvable — a check
 * that cannot be made is not evidence against the memory. The configured root and its ancestors
 * must be managed by trusted host processes; resolving paths is not a filesystem sandbox against
 * concurrent directory replacement.
 */
public final class FileCitationValidator implements Validator {

  private final Path root;

  public FileCitationValidator(Path root) {
    this.root = Objects.requireNonNull(root, "root").toAbsolutePath().normalize();
  }

  @Override
  public String id() {
    return "file-citation";
  }

  @Override
  public Validation validate(MemoryRecord record, Instant now) {
    var path = record.metadata().get("citation.path");
    var lines = record.metadata().get("citation.lines");
    var text = record.metadata().get("citation.text");
    if (path == null || lines == null || text == null) {
      return unresolvable("no citation");
    }
    Path file;
    try {
      file = root.resolve(path).normalize();
    } catch (InvalidPathException invalid) {
      return unresolvable("invalid citation path");
    }
    if (!file.startsWith(root)) {
      return unresolvable("citation " + path + " is outside the root");
    }
    int from;
    int to;
    try {
      var dash = lines.indexOf('-');
      from = Integer.parseInt((dash < 0 ? lines : lines.substring(0, dash)).trim());
      to = dash < 0 ? from : Integer.parseInt(lines.substring(dash + 1).trim());
    } catch (NumberFormatException e) {
      return unresolvable("citation lines '" + lines + "' are not from-to");
    }
    var where = path + ":" + from + "-" + to;
    try {
      var realRoot = root.toRealPath();
      var realFile = file.toRealPath();
      if (!realFile.startsWith(realRoot)) {
        return unresolvable(where + " is outside the root");
      }
      if (!Files.isRegularFile(realFile, LinkOption.NOFOLLOW_LINKS)) {
        return unresolvable(where + " is not a regular file");
      }
      java.util.List<String> all;
      // Read the resolved target and refuse a final-component symlink substituted after the
      // boundary check. The decoder reports invalid UTF-8, as Files.readAllLines does.
      try (var reader =
          new BufferedReader(
              new InputStreamReader(
                  Files.newInputStream(
                      realFile, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS),
                  StandardCharsets.UTF_8.newDecoder()))) {
        all = reader.lines().toList();
      }
      if (from < 1 || to < from || to > all.size()) {
        return unresolvable(where + " is out of range (" + all.size() + " lines)");
      }
      var cited = String.join("\n", all.subList(from - 1, to));
      return cited.contains(text)
          ? new Validation(Validation.Outcome.CONFIRMED, where + " contains the cited text")
          : new Validation(
              Validation.Outcome.REFUTED, where + " no longer contains '" + text + "'");
    } catch (IOException | UncheckedIOException e) {
      return unresolvable(where + " could not be read");
    }
  }

  private static Validation unresolvable(String why) {
    return new Validation(Validation.Outcome.UNRESOLVABLE, why);
  }
}
