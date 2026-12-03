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

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Review of #454: an embedded erase whose immediate purge pass fails after the erasure succeeded
 * has still erased: the segment is hidden and the ledger holds the obligation, which the next
 * command's resume or pass completes. So it reports "erased, purge pending" with exit 0 and a
 * warning, not a failure, and running the same erase again is harmless.
 */
class ErasePurgeFailureTest {

  @TempDir Path home;

  @Test
  void aPurgeThatThrowsIsAWarningAndThePurgeStaysPending() {
    var err = new ByteArrayOutputStream();
    var purged =
        EmbeddedBackend.purgeOrWarn(
            () -> {
              throw new IllegalStateException("disk full");
            },
            new PrintStream(err, true, StandardCharsets.UTF_8));

    assertThat(purged).isFalse();
    assertThat(err.toString(StandardCharsets.UTF_8))
        .contains("purge pending")
        .contains("disk full");
    assertThat(EmbeddedBackend.purgeOrWarn(() -> {}, new PrintStream(new ByteArrayOutputStream())))
        .isTrue();
  }

  @Test
  void theSameEraseRunTwiceSucceedsBothTimes() {
    var store = home.resolve("store");
    var env =
        Map.of(
            "MEMORY_ERASURE_ENABLED", "true",
            "MEMORY_ERASURE_SHARED_SECRET", "s3cret",
            "MEMORY_ERASURE_CREDENTIAL", "s3cret");
    CliRun.in(home, Map.of(), "--store", store.toString(), "remember", "The vault code is 4417.");
    String[] erase = {
      "--store",
      store.toString(),
      "erase",
      "--request-id",
      "dsar-1",
      "--issued-by",
      "dpo",
      "--confirm-segment",
      "default/jordan",
      "-o",
      "json"
    };

    var first = CliRun.in(home, env, erase);
    var again = CliRun.in(home, env, erase);

    assertThat(first.exit()).as(first.err()).isZero();
    assertThat(again.exit()).as(again.err()).isZero();
    assertThat(again.json().get("requestId").asString()).isEqualTo("dsar-1");
  }
}
