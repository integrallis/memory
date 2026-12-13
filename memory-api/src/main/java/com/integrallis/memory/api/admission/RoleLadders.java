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
package com.integrallis.memory.api.admission;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.provenance.Authorship;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalInt;

/** Operator-configured author roles, highest first, independently for each tenant (#464). */
public final class RoleLadders {
  private final Map<String, List<String>> tenants;

  /** Parses {@code vp > lead > engineer}; empty configuration disables role precedence. */
  public RoleLadders(Map<String, String> configuration) {
    var parsed = new LinkedHashMap<String, List<String>>();
    Objects.requireNonNull(configuration, "configuration")
        .forEach(
            (tenant, ladder) -> {
              if (tenant.isBlank())
                throw new IllegalArgumentException("role ladder needs a tenant");
              var roles = Arrays.stream(ladder.split(">", -1)).map(String::trim).toList();
              if (roles.stream().anyMatch(r -> r.isBlank() || r.contains(","))
                  || roles.stream().distinct().count() != roles.size()) {
                throw new IllegalArgumentException("role ladder needs distinct, non-empty roles");
              }
              parsed.put(tenant, roles);
            });
    tenants = Map.copyOf(parsed);
  }

  /**
   * Zero is highest. Unrecognised roles, including all roles in an unconfigured tenant, have no
   * rank.
   */
  public OptionalInt rank(String tenant, Collection<String> roles) {
    var ladder = tenants.getOrDefault(tenant, List.of());
    for (int i = 0; i < ladder.size(); i++) {
      if (roles.contains(ladder.get(i))) return OptionalInt.of(i);
    }
    return OptionalInt.empty();
  }

  /** Only authenticated authorship carries rank; asserted and pre-authorship records do not. */
  public OptionalInt rank(MemoryRecord record) {
    if (!tenants.containsKey(record.scope().tenantId())) return OptionalInt.empty();
    var metadata = record.metadata();
    if (metadata.containsKey(Authorship.AUTHOR_ASSERTED)
        || !metadata.containsKey(Authorship.AUTHOR)) return OptionalInt.empty();
    return rank(
        record.scope().tenantId(),
        Arrays.asList(metadata.getOrDefault(Authorship.AUTHOR_ROLES, "").split(",")));
  }

  /** Number of configured tenants, for an operator report that discloses no tenant names. */
  public int size() {
    return tenants.size();
  }
}
