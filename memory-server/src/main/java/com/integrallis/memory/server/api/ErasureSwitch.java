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
package com.integrallis.memory.server.api;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * {@code memory.server.erasure.enabled}, parsed once and strictly (#469 review): exactly {@code
 * true} or {@code false}, anything else refuses to start, naming the property. The controller's
 * registration ({@link Enabled}), {@code /api/v1/config} and the startup line all read this, so
 * they cannot disagree. Before, the registration matched the text "true" while the other two read a
 * Spring boolean, which also takes "on", "yes" and "1": "on" reported erasure enabled on a server
 * with no route. Declared as a bean by {@code MemoryServerConfig}, which reads it for the startup
 * line, so a context built from that configuration alone has it too.
 */
public class ErasureSwitch {

  static final String PROPERTY = "memory.server.erasure.enabled";

  private final boolean enabled;

  public ErasureSwitch(Environment environment) {
    this.enabled = parse(environment);
  }

  /** Whether the erasure route exists on this server. */
  public boolean enabled() {
    return enabled;
  }

  /**
   * The property's value: false when unset, true or false when spelt so, refused otherwise.
   *
   * @throws IllegalStateException for any other spelling
   */
  static boolean parse(Environment environment) {
    var raw = environment.getProperty(PROPERTY, "false");
    return switch (raw) {
      case "true" -> true;
      case "false" -> false;
      default ->
          throw new IllegalStateException(
              PROPERTY + " must be true or false, not '" + raw + "'; the server does not start");
    };
  }

  /** The erasure controller's registration condition: the same parse. */
  public static final class Enabled implements Condition {
    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
      return parse(context.getEnvironment());
    }
  }
}
