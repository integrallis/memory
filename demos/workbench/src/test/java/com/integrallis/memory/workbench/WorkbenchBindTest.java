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
package com.integrallis.memory.workbench;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetAddress;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

/**
 * The workbench serves its unauthenticated pages and its reset, chat and proposal routes on
 * loopback unless {@code WORKBENCH_BIND} says otherwise (#250): secure by default, as memory-server
 * is since #187. Read from the shipped {@code application.yml}, resolved as Spring resolves it.
 */
class WorkbenchBindTest {

  @Test
  void theShippedConfigurationListensOnLoopbackOnly() throws Exception {
    var environment = new StandardEnvironment();
    for (var source :
        new YamlPropertySourceLoader()
            .load("application.yml", new ClassPathResource("application.yml"))) {
      environment.getPropertySources().addLast(source);
    }
    var address = environment.getProperty("server.address");
    assertThat(address).as("server.address in the workbench's application.yml").isNotBlank();
    assertThat(InetAddress.getByName(address).isLoopbackAddress())
        .as("server.address %s is loopback", address)
        .isTrue();
  }
}
