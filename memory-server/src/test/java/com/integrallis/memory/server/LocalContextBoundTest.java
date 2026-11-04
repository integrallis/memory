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

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Properties;
import org.junit.jupiter.api.Test;

/**
 * The server bounds a local model's context when the operator has not (models#357, #201), and never
 * overrides an operator's own bound. Against a private {@link Properties}, so the test changes
 * nothing global.
 */
class LocalContextBoundTest {

  @Test
  void anUnsetBoundIsSetToTheValueS1RanWith() {
    var properties = new Properties();
    var setting = LocalContextBound.applyDefault(properties);
    assertThat(properties.getProperty("models.purejava.maxContextLength")).isEqualTo("8192");
    assertThat(setting.value()).isEqualTo("8192");
    assertThat(setting.setByServer()).isTrue();
    assertThat(setting.source()).isEqualTo("server-default (models#357)");
  }

  @Test
  void anOperatorsBoundIsLeftAlone() {
    var properties = new Properties();
    properties.setProperty("models.purejava.maxContextLength", "4096");
    var setting = LocalContextBound.applyDefault(properties);
    assertThat(properties.getProperty("models.purejava.maxContextLength")).isEqualTo("4096");
    assertThat(setting.value()).isEqualTo("4096");
    assertThat(setting.setByServer()).isFalse();
    assertThat(setting.source()).isEqualTo("operator");
  }

  @Test
  void thePropertyIsTheOneTheRuntimeReads() {
    // models v0.5.12 PureJavaPlanConfiguration.MAX_CONTEXT_LENGTH_PROPERTY.
    assertThat(LocalContextBound.PROPERTY).isEqualTo("models.purejava.maxContextLength");
  }

  @Test
  void anUnsetPropertyWithNothingInstalledReportsUnset() {
    assertThat(new LocalContextBound.Setting("", false).source()).isEqualTo("unset");
  }

  @Test
  void theServerHasInstalledItsBoundInThisJvmBeforeAnyContextOpensAModel() {
    // The post-processor ran when the first application context in this JVM was prepared, or
    // runs now: either way the JVM holds a bound afterwards, which is what the runtime reads.
    new org.springframework.boot.builder.SpringApplicationBuilder(LocalContextBoundTest.class)
        .web(org.springframework.boot.WebApplicationType.NONE)
        .run()
        .close();
    assertThat(System.getProperty("models.purejava.maxContextLength")).isNotBlank();
    assertThat(LocalContextBound.current().value())
        .isEqualTo(System.getProperty("models.purejava.maxContextLength"));
  }
}
