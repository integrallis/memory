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

import com.integrallis.memory.api.model.MemoryScope;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * The subjects this server has written for, so id-only endpoints can resolve a segment.
 *
 * <p>The reference addressed memories by id in a global keyspace; this engine keys by {@code
 * (tenant, subject)} segment. The reference's own workbench reset had the same problem and scanned
 * key patterns — until the library exposes segment listing, the server tracks what it has seen,
 * exactly as the workbench rig does.
 */
@Component
public class SubjectDirectory {

  private final Map<String, Set<String>> subjectsByTenant = new ConcurrentHashMap<>();

  public void note(String tenantId, String subjectId) {
    subjectsByTenant.computeIfAbsent(tenantId, key -> ConcurrentHashMap.newKeySet()).add(subjectId);
  }

  /** Every segment seen so far, in no particular order. */
  public List<MemoryScope> knownScopes() {
    var scopes = new ArrayList<MemoryScope>();
    subjectsByTenant.forEach(
        (tenant, subjects) ->
            new LinkedHashSet<>(subjects)
                .forEach(subject -> scopes.add(MemoryScope.of(tenant, subject))));
    return scopes;
  }
}
