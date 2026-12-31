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
package com.integrallis.memory.bench.reader;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Every option {@code LocalReader} reads is one its parser accepts (#390). {@code --max-context}
 * was read by {@code main} and passed by the harness's reader, yet refused by the parser, so the
 * reader exited at startup on every launch that bounded its context.
 */
class LocalReaderOptionsTest {

  private static final Path SOURCE =
      Path.of("src/main/java/com/integrallis/memory/bench/reader/LocalReader.java");

  @Test
  void everyOptionMainReadsIsAccepted() throws IOException {
    var read = new TreeSet<String>();
    var matcher =
        Pattern.compile("options\\.get(?:OrDefault)?\\(\"([a-z-]+)\"")
            .matcher(Files.readString(SOURCE));
    while (matcher.find()) {
      read.add(matcher.group(1));
    }
    assertThat(read).contains("model", "max-context", "default-max-tokens");
    for (var name : read) {
      assertThat(LocalReader.parse(new String[] {"--" + name, "1"})).containsEntry(name, "1");
    }
  }

  @Test
  void theHarnessReaderCommandLineParses() {
    var options =
        LocalReader.parse(
            new String[] {
              "--model",
              "org.example:model:1",
              "--host",
              "127.0.0.1",
              "--port",
              "0",
              "--default-max-tokens",
              "64",
              "--max-context",
              "8192"
            });
    assertThat(options).containsEntry("max-context", "8192");
  }

  @Test
  void anUnknownOptionIsStillRefused() {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> LocalReader.parse(new String[] {"--max-contxt", "1"}))
        .withMessageContaining("unknown option --max-contxt");
  }
}
