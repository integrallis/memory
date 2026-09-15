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
package com.integrallis.memory.server.structured;

import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.security.PrincipalType;
import com.integrallis.memory.api.security.Sensitivity;
import com.integrallis.memory.api.temporal.StructuredData;
import com.integrallis.memory.core.temporal.StructuredTemporalMemory;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Deployment-owned policy, storage and bearer-digest accounts; never populated from a request. */
public record StructuredServerSettings(
    String dataDirectory, Map<String, Object> policies, List<Account> credentials) {
  public StructuredServerSettings {
    if (dataDirectory == null || dataDirectory.isBlank() || !Path.of(dataDirectory).isAbsolute()) {
      throw new IllegalArgumentException("Structured dataDirectory must be an absolute path");
    }
    policies = StructuredData.copyMap(policies);
    new StructuredTemporalMemory(policies);
    credentials = List.copyOf(credentials);
    if (credentials.isEmpty()
        || credentials.stream().map(Account::tokenSha256).distinct().count()
            != credentials.size()) {
      throw new IllegalArgumentException(
          "Structured credentials must be nonempty with unique token digests");
    }
  }

  public record Account(
      String tokenSha256, String principalId, String tenantId, Set<String> subjects) {
    public Account {
      if (tokenSha256 == null || !tokenSha256.matches("[0-9a-f]{64}")) {
        throw new IllegalArgumentException("Bearer token digest must be lowercase SHA256");
      }
      subjects = Set.copyOf(subjects);
      if (subjects.stream().anyMatch(value -> value == null || value.isBlank()))
        throw new IllegalArgumentException("Subject must be nonblank");
      new Principal(principalId, PrincipalType.AGENT, tenantId, subjects, Sensitivity.INTERNAL);
    }

    Principal principal() {
      return new Principal(
          principalId, PrincipalType.AGENT, tenantId, subjects, Sensitivity.INTERNAL);
    }
  }
}
