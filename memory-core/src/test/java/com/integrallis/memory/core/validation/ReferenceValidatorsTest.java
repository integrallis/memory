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

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.provenance.Validation;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** #25: the two reference validators, each on all three outcomes. */
class ReferenceValidatorsTest {

  private static final MemoryScope SCOPE = MemoryScope.of("acme", "repo");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  private static MemoryRecord cited(String path, String lines, String text) {
    return MemoryRecord.create(
        "m",
        SCOPE,
        MemoryType.SEMANTIC,
        "The retry limit is three.",
        Map.of(
            "citation.path",
            path,
            "citation.lines",
            lines,
            "citation.text",
            text,
            "authority",
            "AGENT"),
        T0);
  }

  @Test
  void aCitationStillPresentAtItsLinesIsConfirmed(@TempDir Path root) throws Exception {
    Files.writeString(
        root.resolve("Retry.java"), "class Retry {\n  static final int LIMIT = 3;\n}\n");
    var validator = new FileCitationValidator(root);

    var result = validator.validate(cited("Retry.java", "2-2", "LIMIT = 3"), T0);

    assertThat(result.outcome()).isEqualTo(Validation.Outcome.CONFIRMED);
    assertThat(validator.id()).isEqualTo("file-citation");
  }

  @Test
  void aCitationWhoseLinesNoLongerSayItIsRefuted(@TempDir Path root) throws Exception {
    Files.writeString(
        root.resolve("Retry.java"), "class Retry {\n  static final int LIMIT = 5;\n}\n");

    var result =
        new FileCitationValidator(root).validate(cited("Retry.java", "2-2", "LIMIT = 3"), T0);

    assertThat(result.outcome()).isEqualTo(Validation.Outcome.REFUTED);
    assertThat(result.evidence()).contains("Retry.java:2-2");
  }

  @Test
  void aMissingFileOrNoCitationIsUnresolvableNotRefuted(@TempDir Path root) {
    var validator = new FileCitationValidator(root);
    assertThat(validator.validate(cited("Gone.java", "1-1", "x"), T0).outcome())
        .isEqualTo(Validation.Outcome.UNRESOLVABLE);
    var uncited =
        MemoryRecord.create("u", SCOPE, MemoryType.SEMANTIC, "No citation.", Map.of(), T0);
    assertThat(validator.validate(uncited, T0).outcome())
        .isEqualTo(Validation.Outcome.UNRESOLVABLE);
  }

  @Test
  void aCitationCannotEscapeTheRoot(@TempDir Path root) {
    assertThat(
            new FileCitationValidator(root)
                .validate(cited("../../etc/passwd", "1-1", "root"), T0)
                .outcome())
        .isEqualTo(Validation.Outcome.UNRESOLVABLE);
  }

  @Test
  void aFileSymlinkCannotConfirmTextOutsideTheRoot(@TempDir Path directory) throws Exception {
    var root = Files.createDirectory(directory.resolve("repo"));
    var outside = Files.writeString(directory.resolve("outside.txt"), "external text\n");
    Files.createSymbolicLink(root.resolve("linked.txt"), outside);

    assertThat(
            new FileCitationValidator(root)
                .validate(cited("linked.txt", "1", "external text"), T0)
                .outcome())
        .isEqualTo(Validation.Outcome.UNRESOLVABLE);
  }

  @Test
  void aDirectorySymlinkCannotConfirmTextOutsideTheRoot(@TempDir Path directory) throws Exception {
    var root = Files.createDirectory(directory.resolve("repo"));
    var outside = Files.createDirectory(directory.resolve("outside"));
    Files.writeString(outside.resolve("file.txt"), "external text\n");
    Files.createSymbolicLink(root.resolve("linked"), outside);

    assertThat(
            new FileCitationValidator(root)
                .validate(cited("linked/file.txt", "1", "external text"), T0)
                .outcome())
        .isEqualTo(Validation.Outcome.UNRESOLVABLE);
  }

  @Test
  void linksWithinTheConfiguredRootStillResolve(@TempDir Path directory) throws Exception {
    var root = Files.createDirectory(directory.resolve("repo"));
    var source = Files.writeString(root.resolve("source.txt"), "cited text\n");
    Files.createSymbolicLink(root.resolve("linked.txt"), source);
    var configured = Files.createSymbolicLink(directory.resolve("configured"), root);

    assertThat(
            new FileCitationValidator(configured)
                .validate(cited("linked.txt", "1", "cited text"), T0)
                .outcome())
        .isEqualTo(Validation.Outcome.CONFIRMED);
  }

  @Test
  void anInvalidPathIsUnresolvableInsteadOfAbortingRecall(@TempDir Path root) {
    assertThat(
            new FileCitationValidator(root)
                .validate(cited("invalid\u0000path", "1", "text"), T0)
                .outcome())
        .isEqualTo(Validation.Outcome.UNRESOLVABLE);
  }

  @Test
  void aKeyValueValidatorConfirmsRefutesOrCannotResolveAClaim() {
    var systemOfRecord = Map.of("jordan.manager", "Riley");
    var validator =
        new KeyValueValidator("hr-directory", key -> Optional.ofNullable(systemOfRecord.get(key)));

    assertThat(validator.validate(claim("Riley"), T0).outcome())
        .isEqualTo(Validation.Outcome.CONFIRMED);
    assertThat(validator.validate(claim("Kim"), T0).outcome())
        .isEqualTo(Validation.Outcome.REFUTED);
    var unknown =
        MemoryRecord.create(
            "x",
            SCOPE,
            MemoryType.SEMANTIC,
            "Jordan's desk is 4B.",
            Map.of("subject", "jordan", "predicate", "desk", "object", "4B"),
            T0);
    assertThat(validator.validate(unknown, T0).outcome())
        .isEqualTo(Validation.Outcome.UNRESOLVABLE);
    assertThat(validator.id()).isEqualTo("hr-directory");
  }

  private static MemoryRecord claim(String manager) {
    return MemoryRecord.create(
        "c",
        SCOPE,
        MemoryType.SEMANTIC,
        "Jordan reports to " + manager + ".",
        Map.of("subject", "jordan", "predicate", "manager", "object", manager),
        T0);
  }
}
