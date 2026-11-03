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

import com.integrallis.memory.api.model.MemoryScope;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * The write policy in force for each scope (#22): one default, and overrides keyed by the scope's
 * segment key. Reported whole in {@code /api/v1/config}, so an arm can say which policy it ran
 * under.
 */
public record WritePolicies(WritePolicy defaults, Map<String, WritePolicy> byScope) {

  public WritePolicies {
    Objects.requireNonNull(defaults, "defaults");
    byScope = Map.copyOf(Objects.requireNonNull(byScope, "byScope"));
  }

  public static WritePolicies of(WritePolicy defaults, Map<String, WritePolicy> byScope) {
    return new WritePolicies(defaults, byScope);
  }

  /** Every authority may do everything, everywhere. */
  public static WritePolicies permissive() {
    return new WritePolicies(WritePolicy.permissive(), Map.of());
  }

  /** The policy for one scope: its override, else the default. */
  public WritePolicy forScope(MemoryScope scope) {
    return byScope.getOrDefault(scope.segmentKey(), defaults);
  }

  /**
   * The configuration form: defaults as two authority lists, and overrides as {@code
   * tenant/scope=ADMIT/SUPERSEDE} entries separated by {@code ;}, for example {@code
   * acme/jordan=HUMAN,PIPELINE/HUMAN}. A malformed entry or an unknown authority is refused: a
   * policy that silently dropped a scope would read as configured while governing nothing.
   */
  public static WritePolicies parse(
      String defaultAdmit, String defaultSupersede, String overrides) {
    var defaults = WritePolicy.of(defaultAdmit, defaultSupersede);
    var byScope = new java.util.HashMap<String, WritePolicy>();
    if (overrides != null) {
      for (var entry : overrides.split(";")) {
        if (entry.isBlank()) {
          continue;
        }
        var eq = entry.indexOf('=');
        var slash = eq < 0 ? -1 : entry.indexOf('/', eq);
        var scopeSlash = entry.indexOf('/');
        if (eq < 0 || slash < 0 || scopeSlash < 0 || scopeSlash > eq) {
          throw new IllegalArgumentException(
              "write policy entry '" + entry.trim() + "' is not tenant/scope=ADMIT/SUPERSEDE");
        }
        var scope =
            MemoryScope.of(
                entry.substring(0, scopeSlash).trim(), entry.substring(scopeSlash + 1, eq).trim());
        byScope.put(
            scope.segmentKey(),
            WritePolicy.of(entry.substring(eq + 1, slash), entry.substring(slash + 1)));
      }
    }
    return new WritePolicies(defaults, byScope);
  }

  /** {@code default: admit=ALL supersede=ALL; acme/jordan: admit=HUMAN supersede=HUMAN}. */
  public String describe() {
    var out = new StringBuilder("default: ").append(defaults.describe());
    new TreeMap<>(byScope)
        .forEach(
            (key, policy) ->
                out.append("; ")
                    .append(key.replace((char) 0x1F, '/'))
                    .append(": ")
                    .append(policy.describe()));
    return out.toString();
  }
}
