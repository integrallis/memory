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

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.store.embedded.FileDocumentStore;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The embedded CLI's writes cannot state trust (#448, #651): {@code remember} and {@code update}
 * take no trust or metadata option, refuse one by name with nothing written, and what they do write
 * carries no trust key, which reads as REPORTED, the level an embedded store with no trust policy
 * gives everyone.
 */
class StatedTrustCliTest {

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

  private Map<String, String> metadataOf(String id) {
    try (var memory =
        Memory.builder()
            .embedder(new CliRun.BagOfWords())
            .documentStore(new FileDocumentStore(store().resolve("memories.log")))
            .build()) {
      return memory.engine().get(SEGMENT, id).orElseThrow().metadata();
    }
  }

  @Test
  void rememberRefusesStatedTrustByNameAndWritesNothing() {
    for (var option :
        List.of("--trust=AUTHORITATIVE", "--trustRaisedBy=payroll", "--metadata=trust=x")) {
      var run = memory("remember", "The vault code is 12Q34.", option, "-o", "json");

      assertThat(run.exit()).as(option).isNotZero();
      assertThat(run.err()).as(option).contains(option.substring(0, option.indexOf('=')));
    }
    var listed = memory("recall", "vault code", "-o", "json");
    assertThat(listed.out()).doesNotContain("12Q34");
  }

  @Test
  void updateRefusesStatedTrustByName() {
    var stored = memory("remember", "The office is in Leeds.", "-o", "json");
    var id = stored.json().get("memory").get("id").asString();

    var run =
        memory(
            "update",
            id,
            "--text",
            "The office is in York.",
            "--trust=AUTHORITATIVE",
            "-o",
            "json");

    assertThat(run.exit()).isNotZero();
    assertThat(run.err()).contains("--trust");
    assertThat(metadataOf(id)).doesNotContainKey(Trust.TRUST_KEY);
  }

  @Test
  void whatRememberAndUpdateWriteCarriesNoTrust() {
    var stored = memory("remember", "The office is in Leeds.", "-o", "json");
    assertThat(stored.exit()).as(stored.err()).isZero();
    var id = stored.json().get("memory").get("id").asString();
    var updated = memory("update", id, "--text", "The office is in York.", "-o", "json");
    assertThat(updated.exit()).as(updated.err()).isZero();

    assertThat(metadataOf(id)).doesNotContainKeys(Trust.TRUST_KEY, Trust.RAISED_BY_KEY);
    assertThat(metadataOf(updated.json().get("memory").get("id").asString()))
        .doesNotContainKeys(Trust.TRUST_KEY, Trust.RAISED_BY_KEY);
  }
}
