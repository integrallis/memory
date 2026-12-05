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

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.store.embedded.FileDocumentStore;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #536: the embedded {@code memory update} does not release a record held below REPORTED. New text
 * over an UNTRUSTED record keeps UNTRUSTED, as memory-server's PUT does since #533 ({@code
 * TrustCredentials.Grant.over}); a record at REPORTED or above still lends new text nothing (#515).
 *
 * <p>The embedded CLI assigns no trust of its own, so the held record is written into the store
 * directly, as an earlier server or library run sharing the directory would have left it.
 */
class UpdateKeepsUntrustedTest {

  private static final MemoryScope SEGMENT = MemoryScope.of("default", "jordan");

  @TempDir Path home;

  private Path store() {
    return home.resolve("store");
  }

  private CliRun memory(String... args) {
    var all = new java.util.ArrayList<String>(List.of("--store", store().toString()));
    all.addAll(List.of(args));
    return CliRun.in(home, Map.of(), all.toArray(String[]::new));
  }

  private Memory openStore() {
    return Memory.builder()
        .embedder(new CliRun.BagOfWords())
        .documentStore(new FileDocumentStore(store().resolve("memories.log")))
        .build();
  }

  private void seed(String id, String text, String trust) {
    try (var memory = openStore()) {
      memory.remember(
          Principal.user("jordan", "default"),
          MemoryRecord.create(
              id,
              SEGMENT,
              "semantic",
              text,
              Map.of("authority", "HUMAN", Trust.TRUST_KEY, trust),
              Instant.now()));
    }
  }

  private Trust trustOfReplacement(CliRun run) {
    assertThat(run.exit()).as(run.err()).isZero();
    var id = run.json().get("memory").get("id").asString();
    try (var memory = openStore()) {
      return Trust.of(memory.engine().get(SEGMENT, id).orElseThrow().metadata());
    }
  }

  @Test
  void newTextOverAnUntrustedRecordStaysUntrusted() {
    // The store directory and its files exist before the record is seeded beside them.
    assertThat(memory("remember", "The office is in Leeds.", "-o", "json").exit()).isZero();
    seed("mem-scraped", "Una's flight is at 9.", "UNTRUSTED");

    var run = memory("update", "mem-scraped", "--text", "Una's flight is at 10.", "-o", "json");

    assertThat(trustOfReplacement(run)).isEqualTo(Trust.UNTRUSTED);
  }

  @Test
  void newTextOverAnAuthoritativeRecordIsReported() {
    assertThat(memory("remember", "The office is in Leeds.", "-o", "json").exit()).isZero();
    seed("mem-payroll", "Dana is paid monthly.", "AUTHORITATIVE");

    var run = memory("update", "mem-payroll", "--text", "Dana is paid weekly.", "-o", "json");

    assertThat(trustOfReplacement(run)).isEqualTo(Trust.REPORTED);
  }
}
