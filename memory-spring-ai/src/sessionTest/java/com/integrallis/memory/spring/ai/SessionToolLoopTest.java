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
package com.integrallis.memory.spring.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.spring.ai.ToolLoopFixtures.Outcome;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.ai.session.DefaultSessionService;
import org.springframework.ai.session.InMemorySessionRepository;
import org.springframework.ai.session.advisor.SessionAdvisors;

/**
 * {@link ToolLoopTest}'s tool loop driven through the Spring AI 2.1 session recipe ({@code
 * SessionAdvisors}, which exists only on 2.1, so this source set compiles only there). Everything
 * {@link ToolLoopTest} asserts, plus: the recalled memory never enters the session's own history.
 */
class SessionToolLoopTest {

  @ParameterizedTest(name = "Boot beans={0}, {1}")
  @MethodSource("com.integrallis.memory.spring.ai.ToolLoopTest#configurations")
  void defaultsCaptureAndRecallOnceAcrossTheWholeToolLoop(boolean beans, Outcome outcome) {
    var spring =
        DefaultSessionService.builder()
            .sessionRepository(InMemorySessionRepository.builder().build())
            .build();
    ToolLoopTest.run(
        beans,
        outcome,
        client -> client.defaultAdvisors(SessionAdvisors.builder(spring).build()),
        request -> request.advisors(SessionAdvisors.session("demo")),
        () ->
            assertThat(spring.getActiveMessages("demo"))
                .noneMatch(
                    message ->
                        message.getText() != null
                            && message
                                .getText()
                                .contains("Jordan prefers cooperative board games.")));
  }
}
