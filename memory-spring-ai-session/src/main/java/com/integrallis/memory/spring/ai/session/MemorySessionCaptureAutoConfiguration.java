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
import com.integrallis.memory.spring.ai.MemoryAutoConfiguration;
import com.integrallis.memory.spring.ai.MemoryProperties;
import java.time.Clock;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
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
      Memory memory,
      MemorySessionRepository repository,
      MemoryProperties properties,
      ConfigurableListableBeanFactory beans) {
    requireWriterTrustReaches(memory, properties, beans);
    return new SessionEventCapture(memory, repository, properties.getSubject(), Clock.systemUTC());
  }

  /**
   * Refuses to start when {@code integrallis.memory.writer-trust=untrusted} cannot hold what this
   * capture appends (#663): the turns go through {@code memory}, and the property reaches only the
   * {@code Memory} {@link MemoryAutoConfiguration} builds. An application's own bean keeps its own
   * {@code Memory.Builder.writerTrust}, which {@code Memory} does not expose, so whether its
   * captured turns are held at UNTRUSTED cannot be confirmed. Only the {@code Memory} this capture
   * appends through is checked. The message names only the remedies that clear the refusal.
   */
  static void requireWriterTrustReaches(
      Memory memory, MemoryProperties properties, ConfigurableListableBeanFactory beans) {
    // getWriterTrust is normalised when bound: "reported" or "untrusted".
    if (!"untrusted".equals(properties.getWriterTrust())) {
      return;
    }
    // By definition, never by getBean (review): looking a bean up would create a prototype Memory
    // nobody closes, and fail for a request-scoped one outside a request. A singleton is matched
    // by the instance already registered; a non-singleton Memory cannot be compared without
    // creating one, and is never the auto-configured one, so it counts as the one captured into.
    for (var name :
        org.springframework.beans.factory.BeanFactoryUtils.beanNamesForTypeIncludingAncestors(
            beans, Memory.class, true, false)) {
      var owner = beans;
      while (!owner.containsLocalBean(name)
          && owner.getParentBeanFactory() instanceof ConfigurableListableBeanFactory parent) {
        owner = parent;
      }
      var appendsThrough = !owner.containsSingleton(name) || owner.getSingleton(name) == memory;
      if (!appendsThrough || autoConfigured(name, owner)) {
        continue;
      }
      throw new IllegalStateException(
          "integrallis.memory.writer-trust=untrusted cannot be confirmed for Memory bean '"
              + name
              + "', which the application defines itself and through which Spring AI Session"
              + " capture appends turns: the property reaches only the auto-configured Memory,"
              + " and the writer trust an application's own bean was built with cannot be read."
              + " Remove integrallis.memory.writer-trust=untrusted, or turn session capture off"
              + " with integrallis.memory.session.capture.enabled=false. Removing the property"
              + " also returns the turns the capture advisor captures to REPORTED; they are no"
              + " longer held at UNTRUSTED");
    }
  }

  /** Whether bean {@code name} is the {@code Memory} that {@link MemoryAutoConfiguration} built. */
  private static boolean autoConfigured(String name, ConfigurableListableBeanFactory beans) {
    if (!beans.containsBeanDefinition(name)) {
      return false;
    }
    var definition = beans.getMergedBeanDefinition(name);
    var factory = definition.getFactoryBeanName();
    if (factory == null || !"memory".equals(definition.getFactoryMethodName())) {
      return false;
    }
    var type = beans.getType(factory);
    return type != null && MemoryAutoConfiguration.class.isAssignableFrom(type);
  }
}
