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
package com.integrallis.memory.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.admission.AdmissionJournal;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * #50: the v1 line format, pinned by a committed fixture (documented in docs/journal-format.md).
 * Every fixture line parses and re-encodes byte for byte, so any change to the encoding fails here
 * until the format version is bumped and a new fixture is written.
 */
class JournalFormatV1Test {

  @Test
  void theCommittedV1FixtureRoundTripsByteForByte() throws Exception {
    String fixture;
    try (var in = JournalFormatV1Test.class.getResourceAsStream("/journal/v1-fixture.ndjson")) {
      fixture = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
    var lines = fixture.lines().filter(l -> !l.isBlank()).toList();
    assertThat(lines).hasSize(4);
    for (var line : lines) {
      assertThat(AdmissionJournal.Entry.parse(line).toJsonLine()).isEqualTo(line);
    }
    assertThat(AdmissionJournal.Entry.FORMAT_VERSION).isEqualTo(1);
  }
}
