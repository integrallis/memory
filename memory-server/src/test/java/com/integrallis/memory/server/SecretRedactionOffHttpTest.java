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

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * {@code memory.server.secrets.redact=false} switches secret redaction off (#463): a pasted key is
 * stored as written, and {@code /api/v1/config} says the switch is off and counts nothing.
 */
@SpringBootTest(properties = "memory.server.secrets.redact=false")
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(SecretRedactionHttpTest.Toys.class)
class SecretRedactionOffHttpTest {

  @Autowired private MockMvc mvc;

  @Test
  void switchedOffAKeyIsStoredAsWrittenAndConfigSaysOff() throws Exception {
    var user = "secrets-off-" + UUID.randomUUID();
    var text = "The production API key is " + SecretRedactionHttpTest.OPENAI_KEY + ".";
    var id = SecretRedactionHttpTest.create(mvc, user, text);

    mvc.perform(get("/api/v1/memories/semantic/" + id).param("userId", user))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.text").value(text));
    mvc.perform(get("/api/v1/config"))
        .andExpect(jsonPath("$.data.credentialRedaction").value("off"))
        .andExpect(jsonPath("$.data.credentialsRedacted").value("0"));
  }
}
