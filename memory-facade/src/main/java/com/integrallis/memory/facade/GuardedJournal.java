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
package com.integrallis.memory.facade;

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.store.DocumentStore;
import com.integrallis.memory.api.temporal.StructuredData;
import com.integrallis.memory.api.temporal.StructuredGuardContract;
import com.integrallis.memory.core.codec.StructuredCodec;
import com.integrallis.memory.core.temporal.GuardedTemporalMemory;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * One guarded journal and shared failure fence over an application-owned document store.
 *
 * <p>The store must be dedicated to this format. Server deployments own the process lease and fsync
 * policy. This class never closes the store, authenticates principals, or claims protection against
 * malicious storage replacement. A write exception makes this instance unusable until the
 * application closes the failed backing store, inspects its durable bytes, and reopens both store
 * and journal. Wrapping the same failed store in a new journal is not recovery: the store may
 * retain an in-memory mutation that never reached durable storage.
 *
 * <p>The global compatibility header makes an old structured server reject this journal. The
 * per-scope header makes the old direct facade reject each already-bound guarded scope; it cannot
 * prevent old facade code from creating an unrelated, previously unbound scope in the same store.
 */
public final class GuardedJournal {
  /** Persisted format, deliberately incompatible with the legacy policy envelope. */
  public static final String FORMAT = "cantor-guarded-journal-v1";

  private static final String HEADER = "structured-server-policy";
  private static final String OPERATIONS = "structured-guarded:v1:";
  private static final String LEGACY = "structured-temporal:";
  private final DocumentStore documents;
  private final Map<String, Object> policies;
  private final StructuredGuardContract contract;
  private final String configuration;
  private final String configurationSha256;
  private boolean failed;

  /**
   * Verified replay state per scope with the exact persisted bytes it was built from. The state is
   * reused only while every stored operation still equals those bytes and no operation was added or
   * removed; otherwise the scope is fully replayed and verified again. Only this journal's own
   * successful appends advance a cached state, and any failed append discards it.
   */
  private final Map<String, Replay> replays = new java.util.HashMap<>();

  private final Map<String, List<String>> replayedBytes = new java.util.HashMap<>();

  /**
   * Opens a dedicated store under an immutable policy and guard contract. Only an empty store may
   * acquire a first header; an existing journal must match exactly. Store ownership stays with the
   * caller, including closing and reopening it after a storage failure.
   */
  public GuardedJournal(
      DocumentStore documents, Map<String, Object> policies, StructuredGuardContract contract) {
    this.documents = Objects.requireNonNull(documents, "documents");
    this.policies = StructuredData.copyMap(policies);
    this.contract = Objects.requireNonNull(contract, "contract");
    var empty = new GuardedTemporalMemory(this.policies, contract).snapshot();
    configuration =
        StructuredCodec.encode(
            Map.of(
                "format",
                FORMAT,
                "policies",
                this.policies,
                "guard_contract",
                contract.asData(),
                "guard_contract_sha256",
                empty.get("guard_contract_sha256")));
    configurationSha256 = hash(configuration);
    if (documents.get(HEADER).isEmpty()) {
      if (documents.size() != 0)
        throw new IllegalStateException("Guarded storage must start empty; migration is explicit");
      putAbsent(HEADER, configuration);
    }
    checkHeader();
    checkInventory();
  }

  /** Returns the immutable catalog and temporal provenance contract used by every replay. */
  public StructuredGuardContract contract() {
    return contract;
  }

  /** Identifies the canonical persisted configuration; this digest is not a storage signature. */
  public String configurationSha256() {
    return configurationSha256;
  }

  /** Fence all sessions sharing this journal after an uncertain storage outcome. */
  public synchronized void storageFailure() {
    failed = true;
  }

  /**
   * Erases one scope (#309): deletes its scope header and every operation it holds, and drops its
   * cached replay, so nothing of the scope is served or replayed afterwards. The journal header,
   * which names no scope, stays. A session bound before the erasure is refused on its next call,
   * since its scope header is gone; a session opened afterwards binds the scope afresh. The caller
   * owns physical removal from durable storage: a file-backed store keeps deleted values in its log
   * until {@link com.integrallis.memory.api.store.DocumentStore#compact()} runs.
   *
   * @param scope the tenant/subject to erase; any agent or session narrowing is ignored
   * @return the number of stored entries deleted
   */
  public synchronized int erase(MemoryScope scope) {
    Objects.requireNonNull(scope, "scope");
    checkHeader();
    var segment = scope.segment();
    var deleted = 0;
    for (String key : documents.keysWithPrefix(operationPrefix(segment))) {
      if (delete(key)) {
        deleted++;
      }
    }
    if (delete(policyKey(segment))) {
      deleted++;
    }
    replays.remove(scopeId(segment));
    replayedBytes.remove(scopeId(segment));
    return deleted;
  }

  private boolean delete(String key) {
    try {
      return documents.delete(key);
    } catch (RuntimeException error) {
      failed = true;
      throw error;
    }
  }

  /** Claims the legacy compatibility slot before the new scope can acquire any operations. */
  synchronized void bind(MemoryScope scope) {
    checkHeader();
    String key = policyKey(scope);
    String expected = scopeConfiguration(scope);
    if (documents.get(key).isEmpty()) {
      if (!documents.keysWithPrefix(operationPrefix(scope)).isEmpty())
        throw new IllegalStateException("Guarded operations have no scope header");
      putAbsent(key, expected);
    }
    checkScope(scope);
  }

  /** Reconstructs one consistent scope, comparing every derived receipt to its persisted value. */
  synchronized Replay replay(MemoryScope scope) {
    checkHeader();
    checkScope(scope);
    var cached = replays.get(scopeId(scope));
    var bytes = replayedBytes.get(scopeId(scope));
    if (cached != null && bytes != null && unchanged(scope, bytes)) {
      return cached;
    }
    var raw = new ArrayList<String>();
    var fresh = fullReplay(scope, raw);
    replays.put(scopeId(scope), fresh);
    replayedBytes.put(scopeId(scope), raw);
    return fresh;
  }

  private boolean unchanged(MemoryScope scope, List<String> bytes) {
    var keys = documents.keysWithPrefix(operationPrefix(scope));
    if (keys.size() != bytes.size()) return false;
    int position = 0;
    for (String key : keys) {
      if (!key.equals(operationKey(scope, position))
          || !documents.get(key).orElse("").equals(bytes.get(position))) return false;
      position++;
    }
    return true;
  }

  private Replay fullReplay(MemoryScope scope, List<String> raw) {
    var memory = new GuardedTemporalMemory(policies, contract);
    long next = 0;
    for (String key : documents.keysWithPrefix(operationPrefix(scope))) {
      if (!key.equals(operationKey(scope, next)))
        throw new IllegalStateException("Guarded journal has a gap or invalid ordering");
      String stored = documents.get(key).orElseThrow();
      raw.add(stored);
      var record = StructuredCodec.decode(stored);
      if (!record
              .keySet()
              .equals(Set.of("format", "configuration_sha256", "type", "events", "receipts"))
          || !"cantor-guarded-operation-v1".equals(record.get("format"))
          || !hash(scopeConfiguration(scope)).equals(record.get("configuration_sha256")))
        throw new IllegalStateException("Unknown or mismatched guarded operation format");
      var receipts = apply(memory, maps(record.get("events")), record.get("type"));
      if (!receipts.equals(record.get("receipts")))
        throw new IllegalStateException("Guarded replay differs from persisted receipts");
      next++;
    }
    return new Replay(memory, next);
  }

  /** Stages the complete batch, then atomically claims one journal position for its exact bytes. */
  synchronized List<Map<String, Object>> append(
      MemoryScope scope, List<Map<String, Object>> events, String type) {
    var state = replay(scope);
    try {
      return appendTo(scope, state, events, type);
    } catch (RuntimeException error) {
      replays.remove(scopeId(scope));
      replayedBytes.remove(scopeId(scope));
      throw error;
    }
  }

  private List<Map<String, Object>> appendTo(
      MemoryScope scope, Replay state, List<Map<String, Object>> supplied, String type) {
    // Apply events in their canonical persisted form, so a cached state is byte-identical to the
    // state a later full replay reconstructs from the stored record.
    var events =
        maps(
            StructuredCodec.decode(StructuredCodec.encode(Map.of("events", supplied)))
                .get("events"));
    var receipts = apply(state.memory(), events, type);
    if (receipts.stream().allMatch(receipt -> Boolean.TRUE.equals(receipt.get("replayed"))))
      return receipts;
    String value =
        StructuredCodec.encode(
            Map.of(
                "format",
                "cantor-guarded-operation-v1",
                "configuration_sha256",
                hash(scopeConfiguration(scope)),
                "type",
                type,
                "events",
                events,
                "receipts",
                receipts));
    if (!putAbsent(operationKey(scope, state.next()), value))
      throw new IllegalStateException(
          "Concurrent guarded writer won this position; inspect before retrying");
    replays.put(scopeId(scope), new Replay(state.memory(), state.next() + 1));
    replayedBytes.get(scopeId(scope)).add(value);
    return receipts;
  }

  private boolean putAbsent(String key, String value) {
    try {
      return documents.putIfAbsent(key, value);
    } catch (RuntimeException error) {
      failed = true;
      throw error;
    }
  }

  private void checkHeader() {
    if (failed) throw new IllegalStateException("Guarded storage requires inspection and reopen");
    if (!documents.get(HEADER).orElse("").equals(configuration))
      throw new IllegalStateException("Guarded journal configuration changed or is legacy");
  }

  private void checkScope(MemoryScope scope) {
    if (!documents.get(policyKey(scope)).orElse("").equals(scopeConfiguration(scope)))
      throw new IllegalStateException("Guarded scope configuration changed or is legacy");
    if (!documents.keysWithPrefix(LEGACY + scopeId(scope) + ":operation:").isEmpty())
      throw new IllegalStateException("Legacy operations cannot be mixed into a guarded scope");
  }

  private void checkInventory() {
    for (String key : documents.keysWithPrefix("")) {
      if (key.equals(HEADER)) continue;
      if (key.matches("structured-temporal:[0-9a-f]{64}:policy")) {
        var value = StructuredCodec.decode(documents.get(key).orElseThrow());
        var scope = scope(value.get("scope"));
        if (!key.equals(policyKey(scope))
            || !documents.get(key).orElseThrow().equals(scopeConfiguration(scope)))
          throw new IllegalStateException("Guarded scope header does not match its identity");
      } else if (key.matches("structured-guarded:v1:[0-9a-f]{64}:operation:[0-9]{20}")) {
        String id = key.substring(OPERATIONS.length(), OPERATIONS.length() + 64);
        if (documents.get(LEGACY + id + ":policy").isEmpty())
          throw new IllegalStateException("Guarded operation is missing its scope header");
      } else {
        throw new IllegalStateException("Unknown or legacy record in guarded journal");
      }
    }
  }

  private String scopeConfiguration(MemoryScope scope) {
    return StructuredCodec.encode(
        Map.of(
            "format",
            FORMAT,
            "configuration_sha256",
            configurationSha256,
            "scope",
            identity(scope)));
  }

  private static Map<String, Object> identity(MemoryScope scope) {
    return Map.of("tenant", scope.tenantId(), "subject", scope.scopeId());
  }

  private static MemoryScope scope(Object value) {
    if (!(value instanceof Map<?, ?> fields)
        || !fields.keySet().equals(Set.of("tenant", "subject"))
        || !(fields.get("tenant") instanceof String tenant)
        || !(fields.get("subject") instanceof String subject))
      throw new IllegalStateException("Malformed guarded scope identity");
    return MemoryScope.of(tenant, subject);
  }

  private static String scopeId(MemoryScope scope) {
    return hash(StructuredCodec.encode(identity(scope)));
  }

  private static String policyKey(MemoryScope scope) {
    return LEGACY + scopeId(scope) + ":policy";
  }

  private static String operationPrefix(MemoryScope scope) {
    return OPERATIONS + scopeId(scope) + ":operation:";
  }

  private static String operationKey(MemoryScope scope, long next) {
    return operationPrefix(scope) + String.format(Locale.ROOT, "%020d", next);
  }

  private static List<Map<String, Object>> apply(
      GuardedTemporalMemory memory, List<Map<String, Object>> events, Object type) {
    if ("evidence".equals(type)) return memory.ingestEvents(events);
    if ("resolution".equals(type)) return memory.resolvePending(events);
    throw new IllegalStateException("Unknown guarded operation type");
  }

  private static List<Map<String, Object>> maps(Object value) {
    if (!(value instanceof List<?> values))
      throw new IllegalStateException("Guarded operation requires an event list");
    var result = new ArrayList<Map<String, Object>>();
    for (Object item : values) {
      if (!(item instanceof Map<?, ?> map))
        throw new IllegalStateException("Guarded event must be an object");
      var fields = new LinkedHashMap<String, Object>();
      for (var entry : map.entrySet()) {
        if (!(entry.getKey() instanceof String key))
          throw new IllegalStateException("Guarded event field must be text");
        fields.put(key, entry.getValue());
      }
      result.add(StructuredData.copyMap(fields));
    }
    return List.copyOf(result);
  }

  private static String hash(String value) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException error) {
      throw new IllegalStateException("JVM lacks SHA-256", error);
    }
  }

  record Replay(GuardedTemporalMemory memory, long next) {}
}
