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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The {@code cli} step itself, against a stand-in launcher (a shell script that prints what it was
 * given and exits with a chosen code), so the step's plumbing is checked without a server: the
 * command line it builds, the environment it passes, and how exit code and output become the
 * response a scenario's expectations read.
 */
class CliStepTest {

  @TempDir Path dir;

  private Path launcher(String body) throws IOException {
    var script = dir.resolve("memory");
    Files.writeString(script, "#!/bin/sh\n" + body + "\n");
    Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"));
    return script;
  }

  private CliStep step(Path launcher) {
    return new CliStep(
        launcher, "http://127.0.0.1:1234", Optional.of("tok-123"), dir.resolve("home"));
  }

  @Test
  void theCommandNamesTheServerTheUserAndTheArgumentsInOrder() throws IOException {
    var args =
        ServerClient.JSON.readTree(
            "{\"user\": \"gale\", \"tenant\": \"acme\", \"args\": [\"import\", \"--okf\", \"/b\"]}");

    assertThat(step(launcher("exit 0")).command(args))
        .containsExactly(
            dir.resolve("memory").toString(),
            "--server",
            "http://127.0.0.1:1234",
            "--user",
            "gale",
            "--tenant",
            "acme",
            "import",
            "--okf",
            "/b");
  }

  @Test
  void theExitCodeIsTheStatusAndStdoutIsTheBody() throws IOException {
    var script =
        launcher(
            "printf '{\"args\":\"%s\",\"token\":\"%s\",\"home\":\"%s\",\"extra\":\"%s\"}' "
                + "\"$*\" \"$MEMORY_TOKEN\" \"$MEMORY_HOME\" \"$MEMORY_ERASURE_CREDENTIAL\"; exit 3");
    var args =
        ServerClient.JSON.readTree(
            "{\"args\": [\"erase\"], \"env\": {\"MEMORY_ERASURE_CREDENTIAL\": \"s3cret\"}}");

    var response = step(script).run(args);

    assertThat(response.status()).isEqualTo(3);
    assertThat(response.body().path("args").asText())
        .isEqualTo("--server http://127.0.0.1:1234 erase");
    assertThat(response.body().path("token").asText()).isEqualTo("tok-123");
    assertThat(response.body().path("home").asText()).isEqualTo(dir.resolve("home").toString());
    assertThat(response.body().path("extra").asText()).isEqualTo("s3cret");
  }

  @Test
  void withNothingOnStdoutTheBodyIsStderrsErrorDocumentAndRawHasBoth() throws IOException {
    var script = launcher("printf '{\"kind\":\"error\",\"exit\":6}' >&2; exit 6");

    var response = step(script).run(ServerClient.JSON.readTree("{\"args\": []}"));

    assertThat(response.status()).isEqualTo(6);
    assertThat(response.body().path("kind").asText()).isEqualTo("error");
    assertThat(response.raw()).contains("\"exit\":6");
  }
}
