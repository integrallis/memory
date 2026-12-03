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

import org.junit.jupiter.api.Test;

/** {@link RunningServer} retries a start only when its log shows its own port was taken. */
class PortRetryTest {

  private static final String TAKEN =
      "Description:\n\nWeb server failed to start. Port 49215 was already in use.\n";

  @Test
  void aTakenPortIsRecognisedForThatPortOnly() {
    assertThat(RunningServer.portTakenIn(TAKEN, 49215)).isTrue();
    assertThat(RunningServer.portTakenIn(TAKEN, 49216)).isFalse();
  }

  @Test
  void anyOtherStartupFailureIsNotRetried() {
    assertThat(
            RunningServer.portTakenIn(
                "APPLICATION FAILED TO START\nmemory.server.testing.enabled is required", 49215))
        .isFalse();
  }
}
