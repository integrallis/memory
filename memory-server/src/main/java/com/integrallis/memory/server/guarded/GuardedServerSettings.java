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
package com.integrallis.memory.server.guarded;

import com.integrallis.memory.api.temporal.StructuredData;
import com.integrallis.memory.api.temporal.StructuredGuardContract;
import com.integrallis.memory.core.temporal.GuardedTemporalMemory;
import com.integrallis.memory.server.structured.StructuredServerSettings;
import java.util.List;
import java.util.Map;

/** Deployment-owned guard contract, credentials and physical journal directory. */
public record GuardedServerSettings(
    String dataDirectory,
    Map<String, Object> policies,
    StructuredGuardContract contract,
    List<StructuredServerSettings.Account> credentials) {
  public GuardedServerSettings {
    policies = StructuredData.copyMap(policies);
    credentials = List.copyOf(credentials);
    new StructuredServerSettings(dataDirectory, policies, credentials);
    new GuardedTemporalMemory(policies, contract);
  }

  public StructuredServerSettings authenticationSettings() {
    return new StructuredServerSettings(dataDirectory, policies, credentials);
  }
}
