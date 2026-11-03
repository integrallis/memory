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
package com.integrallis.memory.security;

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.AccessMode;
import com.integrallis.memory.api.security.Principal;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Which scopes each principal is attached to, and in which mode (#23).
 *
 * <p>An attachment only ever narrows: a principal with no attachment to a scope is governed by the
 * access policy exactly as before, and a read-only attachment refuses that principal's writes to
 * the scope. A read-only attachment cannot be widened by a later call — the point of fixing the
 * mode when a session starts is that nothing the session does afterwards can undo it.
 */
public final class Attachments {

  private final Map<String, Map<String, AccessMode>> byPrincipal = new ConcurrentHashMap<>();

  /**
   * Attaches a principal to a scope.
   *
   * @throws SecuredMemoryStore.AttachmentWideningException if the scope is already attached
   *     read-only and the call asks for read-write
   */
  public void attach(Principal principal, MemoryScope scope, AccessMode mode) {
    var attached = byPrincipal.computeIfAbsent(keyOf(principal), k -> new ConcurrentHashMap<>());
    attached.compute(
        scope.segmentKey(),
        (k, existing) -> {
          if (existing == AccessMode.READ_ONLY && mode == AccessMode.READ_WRITE) {
            throw new SecuredMemoryStore.AttachmentWideningException(principal, scope);
          }
          return mode;
        });
  }

  /** The principal's mode on the scope, or empty when it is not attached to it. */
  public Optional<AccessMode> modeFor(Principal principal, MemoryScope scope) {
    var attached = byPrincipal.get(keyOf(principal));
    return attached == null
        ? Optional.empty()
        : Optional.ofNullable(attached.get(scope.segmentKey()));
  }

  /** {@code acme/ops-agent -> acme/runbook: READ_ONLY; ...}, sorted; {@code none} when empty. */
  public String describe() {
    var lines = new TreeMap<String, String>();
    byPrincipal.forEach(
        (who, attached) ->
            attached.forEach(
                (segment, mode) ->
                    lines.put(
                        readable(who) + " -> " + readable(segment),
                        readable(who) + " -> " + readable(segment) + ": " + mode)));
    return lines.isEmpty() ? "none" : String.join("; ", lines.values());
  }

  private static String keyOf(Principal principal) {
    return principal.tenantId() + (char) 0x1F + principal.id();
  }

  private static String readable(String key) {
    return key.replace((char) 0x1F, '/');
  }
}
