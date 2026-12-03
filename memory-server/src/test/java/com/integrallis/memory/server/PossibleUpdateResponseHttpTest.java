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
package com.integrallis.memory.server;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

/**
 * #64 over HTTP, the one decision {@link AdmissionResponseConformanceHttpTest} cannot reach in its
 * configuration: with the update gate on, a claim on an incumbent's key is held beside it as a
 * POSSIBLE_UPDATE, and the response names the record that holds the posted text.
 */
@SpringBootTest(properties = {"memory.server.admission.update-gate=0.5"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@org.springframework.context.annotation.Import(AdmissionResponseConformanceHttpTest.Toys.class)
class PossibleUpdateResponseHttpTest {

  @Autowired private MockMvc mvc;
  private final ObjectMapper json = new ObjectMapper();

  @Test
  void aPossibleUpdateNamesTheRecordItWroteBesideTheIncumbent() throws Exception {
    AdmissionResponseConformanceHttpTest.store(
        mvc,
        json,
        AdmissionResponseConformanceHttpTest.claim(
            "c-possible", "Jordan prefers email.", "email", "2026-01-01T00:00:00Z", "HUMAN"));
    var text = "Jordan prefers letters.";
    AdmissionResponseConformanceHttpTest.assertHolds(
        mvc,
        json,
        AdmissionResponseConformanceHttpTest.store(
            mvc,
            json,
            AdmissionResponseConformanceHttpTest.claim(
                "c-possible", text, "letters", "2026-02-01T00:00:00Z", "HUMAN")),
        "POSSIBLE_UPDATE",
        "c-possible",
        text);
  }
}
