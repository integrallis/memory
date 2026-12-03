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
import com.integrallis.memory.api.store.DocumentStore;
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
 *
 * <p>Held in memory unless given a {@link DocumentStore}, in which case every attachment is written
 * through to it and replayed when the next instance opens it, so a restart cannot widen a read-only
 * attachment either (#222).
 */
public final class Attachments {

  /** The key prefix attachments are stored under in their document store. */
  static final String KEY_PREFIX = "attachment:";

  private final Map<String, Map<String, AccessMode>> byPrincipal = new ConcurrentHashMap<>();
  private final DocumentStore store;

  /** Attachments held for the life of this instance only. */
  public Attachments() {
    this.store = null;
  }

  /**
   * Attachments kept in {@code store}: those it already holds are in force now, and each new one is
   * written to it before {@link #attach} returns.
   *
   * @throws IllegalStateException if the store holds an attachment this class cannot read
   */
  public Attachments(DocumentStore store) {
    this.store = java.util.Objects.requireNonNull(store, "store");
    for (var key : store.keysWithPrefix(KEY_PREFIX)) {
      var mode = store.get(key).map(AccessMode::valueOf).orElse(null);
      if (mode == null) {
        continue;
      }
      var encoded = key.substring(KEY_PREFIX.length());
      var colon = encoded.indexOf(':');
      int length;
      try {
        length = Integer.parseInt(encoded.substring(0, Math.max(colon, 0)));
      } catch (NumberFormatException e) {
        throw new IllegalStateException("unreadable stored attachment " + key, e);
      }
      var principal = encoded.substring(colon + 1, colon + 1 + length);
      var segment = encoded.substring(colon + 1 + length);
      byPrincipal.computeIfAbsent(principal, k -> new ConcurrentHashMap<>()).put(segment, mode);
    }
  }

  /** Whether attachments are written to a store and survive this instance. */
  public boolean persisted() {
    return store != null;
  }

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
          if (store != null && existing != mode) {
            // Written while the entry is locked, so the stored order is the order applied.
            var who = keyOf(principal);
            store.put(KEY_PREFIX + who.length() + ":" + who + k, mode.name());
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

  /**
   * The attachments that concern {@code caller}, in the form {@link #describe} uses: those of the
   * caller, and those onto the caller's own segment (who may read it, and how). Nothing about
   * another principal's attachment to another segment, in this tenant or another.
   */
  public String describeFor(Principal caller) {
    var self = keyOf(caller);
    var lines = new TreeMap<String, String>();
    byPrincipal.forEach(
        (who, attached) ->
            attached.forEach(
                (segment, mode) -> {
                  if (who.equals(self) || segment.equals(self)) {
                    lines.put(
                        readable(who) + " -> " + readable(segment),
                        readable(who) + " -> " + readable(segment) + ": " + mode);
                  }
                }));
    return lines.isEmpty() ? "none" : String.join("; ", lines.values());
  }

  private static String keyOf(Principal principal) {
    return principal.tenantId() + (char) 0x1F + principal.id();
  }

  private static String readable(String key) {
    return key.replace((char) 0x1F, '/');
  }
}
