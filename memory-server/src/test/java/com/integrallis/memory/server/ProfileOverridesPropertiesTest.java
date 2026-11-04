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

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;

/**
 * A deployment profile supplies every policy setting, and the individual properties are then not
 * read. A property set beside a profile is therefore a setting that does nothing; the server should
 * refuse the combination rather than start with the profile's value while the operator believes
 * theirs applies.
 */
@Disabled(
    "#245: refusing or reporting a property set beside a profile changes start-up; owner decision")
class ProfileOverridesPropertiesTest {

  @Test
  void aPolicyPropertySetBesideAProfileIsRefused() {
    assertThatThrownBy(
            () ->
                new SpringApplicationBuilder(
                        MemoryServerApplication.class,
                        StructuredServerIntegrationTest.DeterministicInference.class)
                    .profiles("test")
                    .run(
                        "--server.port=0",
                        "--memory.server.index=brute",
                        "--memory.server.profile=harness",
                        "--memory.server.review.enabled=true")
                    .close())
        .hasStackTraceContaining("memory.server.review.enabled");
  }
}
