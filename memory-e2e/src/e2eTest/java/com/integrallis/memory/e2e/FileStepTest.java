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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The {@code file} step itself, with no server: each operation, and what it refuses. */
class FileStepTest {

  @TempDir Path dir;

  private ServerClient.Response run(String json) throws IOException {
    return new FileStep(dir).run(ServerClient.JSON.readTree(json));
  }

  @Test
  void writeReplaceReadAndDeleteChangeTheFileAndAnswerItsText() throws IOException {
    var file = dir.resolve("p/note.md").toString();

    var written = run("{\"path\": \"" + file + "\", \"write\": \"Deploys on Tuesdays.\"}");
    var replaced =
        run(
            "{\"path\": \""
                + file
                + "\", \"replace\": {\"from\": \"Tuesdays\", \"to\": \"Wednesdays\"}}");
    var read = run("{\"path\": \"" + file + "\"}");
    var deleted = run("{\"path\": \"" + file + "\", \"delete\": true}");

    assertThat(written.status()).isZero();
    assertThat(written.raw()).isEqualTo("Deploys on Tuesdays.");
    assertThat(replaced.raw()).isEqualTo("Deploys on Wednesdays.");
    assertThat(read.raw()).isEqualTo("Deploys on Wednesdays.");
    assertThat(deleted.raw()).isEmpty();
    assertThat(Files.exists(Path.of(file))).isFalse();
  }

  @Test
  void aReplaceThatFindsNothingAndADeleteOfNothingFailTheStep() throws IOException {
    var file = dir.resolve("note.md");
    Files.writeString(file, "Deploys on Tuesdays.");

    assertThatThrownBy(
            () ->
                run(
                    "{\"path\": \""
                        + file
                        + "\", \"replace\": {\"from\": \"Fridays\", \"to\": \"Mondays\"}}"))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("Fridays");
    assertThatThrownBy(
            () -> run("{\"path\": \"" + dir.resolve("gone.md") + "\", \"delete\": true}"))
        .isInstanceOf(AssertionError.class);
  }

  @Test
  void aPathOutsideTheScenariosDirectoryIsRefused() {
    assertThatThrownBy(
            () ->
                run("{\"path\": \"" + dir.resolveSibling("elsewhere.md") + "\", \"write\": \"x\"}"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(dir.resolveSibling("elsewhere.md")).doesNotExist();
  }
}
