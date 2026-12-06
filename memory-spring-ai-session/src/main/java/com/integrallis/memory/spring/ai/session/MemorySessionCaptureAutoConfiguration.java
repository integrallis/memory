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
package com.integrallis.memory.spring.ai.session;

import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.spring.ai.MemoryProperties;
import java.time.Clock;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;

/**
 * Captures conversations from Spring AI Session's event log instead of the advisor chain (#446):
 * registers {@link SessionEventCapture}, which Spring AI's {@code SessionServiceAutoConfiguration}
 * applies to the {@code SessionService} it builds, and which the capture advisor consults, call by
 * call, so that a call is captured by one path. Nothing happens unless the module is enabled
 * ({@code integrallis.memory.session.enabled=true}); within an enabled module capture is on.
 * Present only where that auto-configuration's decorator type is on the classpath, and with a
 * {@code Memory} and a {@link MemorySessionRepository}. {@code
 * integrallis.memory.session.capture.enabled=false} turns it off, and capture stays with the
 * advisor.
 */
@AutoConfiguration(
    after = MemorySessionAutoConfiguration.class,
    beforeName =
        "org.springframework.ai.model.session.autoconfigure.SessionServiceAutoConfiguration")
@ConditionalOnClass(
    name = "org.springframework.ai.model.session.autoconfigure.SessionServiceDecorator")
@ConditionalOnProperty(
    name = "integrallis.memory.enabled",
    havingValue = "true",
    matchIfMissing = true)
@ConditionalOnProperty(name = "integrallis.memory.session.enabled", havingValue = "true")
@ConditionalOnProperty(
    name = "integrallis.memory.session.capture.enabled",
    havingValue = "true",
    matchIfMissing = true)
public class MemorySessionCaptureAutoConfiguration {

  /** The decorator that captures from the log, and tells the advisor which calls it captures. */
  @Bean
  @ConditionalOnBean({Memory.class, MemorySessionRepository.class})
  @ConditionalOnMissingBean
  public SessionEventCapture sessionEventCapture(
      Memory memory, MemorySessionRepository repository, MemoryProperties properties) {
    return new SessionEventCapture(memory, repository, properties.getSubject(), Clock.systemUTC());
  }
}
