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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.store.DocumentStore;
import com.integrallis.memory.api.temporal.ResourceDescriptor;
import com.integrallis.memory.api.temporal.ScopedTemporalQuery;
import com.integrallis.memory.api.temporal.StructuredGuardContract;
import com.integrallis.memory.api.temporal.TemporalQuery;
import com.integrallis.memory.core.codec.StructuredCodec;
import com.integrallis.memory.store.embedded.FileDocumentStore;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GuardedMemorySessionTest {
  private static final MemoryScope SCOPE = MemoryScope.of("tenant", "subject");
  private static final Principal OWNER = Principal.agent("owner", "tenant", "subject");
  private static final Principal REVIEWER = Principal.agent("reviewer", "tenant", "subject");
  private static final ResourceDescriptor DB =
      new ResourceDescriptor("entity", "database", "prod", "owner");
  private static final ResourceDescriptor WEB =
      new ResourceDescriptor("entity", "website", "prod", "owner");
  private static final Map<String, Object> POLICY =
      Map.of("writers", List.of("owner"), "resolvers", List.of("reviewer"), "cardinality", "one");
  private static final Map<String, Object> POLICIES = Map.of("db", POLICY, "web", POLICY);

  static StructuredGuardContract contract() {
    return new StructuredGuardContract(
        "cantor-guard-contract-v1",
        "catalog-1",
        LocalDate.of(2026, 1, 1),
        Set.of("owner", "reviewer"),
        Map.of("db", DB, "web", WEB));
  }

  static Map<String, Object> event(String id, String value) {
    var result =
        new LinkedHashMap<String, Object>(
            Map.of(
                "id",
                id,
                "source",
                "owner",
                "key",
                "db",
                "value",
                value,
                "text",
                "Use " + value,
                "recorded_at",
                0L,
                "valid_from",
                0L,
                "metadata_status",
                "verified",
                "supersedes",
                List.of()));
    result.put("valid_to", null);
    result.put(
        "temporal_basis",
        Map.of(
            "valid_from",
            Map.of("kind", "writer_attested"),
            "valid_to",
            Map.of("kind", "open_end")));
    return result;
  }

  static ScopedTemporalQuery query(ResourceDescriptor resource, long valid, long known) {
    return new ScopedTemporalQuery(
        new TemporalQuery("Owner?", valid, known, 1, 2, "alias"), "catalog-1", resource);
  }

  static GuardedMemorySession session(DocumentStore store) {
    return new GuardedMemorySession(
        SCOPE, new GuardedJournal(store, POLICIES, contract()), text -> new float[] {1, 0});
  }

  @Test
  void acknowledgedHistoryAndBoundedResolutionReopenExactly(@TempDir Path directory) {
    Path log = directory.resolve("structured.log");
    Map<String, Object> before;
    try (var store = FileDocumentStore.strict(log)) {
      store.syncEveryWrite(true);
      var session = session(store);
      var pending = event("pending", "Birch");
      pending.put("recorded_at", 5L);
      pending.put("valid_from", 500L);
      pending.remove("temporal_basis");
      session.ingestEvents(OWNER, List.of(event("old", "Alder"), pending));
      var resolution = new LinkedHashMap<String, Object>();
      resolution.putAll(
          Map.of(
              "id",
              "dismiss",
              "key",
              "db",
              "source",
              "reviewer",
              "recorded_at",
              10L,
              "valid_from",
              5L,
              "valid_to",
              15L,
              "decision",
              "dismiss",
              "pending_ids",
              List.of("pending"),
              "replacement_ids",
              List.of()));
      resolution.put(
          "temporal_basis",
          Map.of(
              "valid_from",
              Map.of("kind", "writer_attested"),
              "valid_to",
              Map.of("kind", "writer_attested")));
      assertThat(session.resolvePending(REVIEWER, List.of(resolution)).getFirst().get("status"))
          .isEqualTo("accepted");
      before = session.snapshot(OWNER);
      int count = store.size();
      assertThat(
              session
                  .ingestEvents(OWNER, List.of(event("old", "Alder")))
                  .getFirst()
                  .get("replayed"))
          .isEqualTo(true);
      assertThat(store.size()).isEqualTo(count);
    }
    try (var store = FileDocumentStore.strict(log)) {
      var reopened = session(store);
      assertThat(reopened.snapshot(OWNER)).isEqualTo(before);
      assertThat(reopened.retrieveScoped(OWNER, query(DB, 8, 8)).get("status"))
          .isEqualTo("needs_review");
      assertThat(reopened.retrieveScoped(OWNER, query(DB, 8, 11)).get("hits"))
          .isEqualTo(List.of("old"));
      assertThat(reopened.retrieveScoped(OWNER, query(DB, 16, 20)).get("status"))
          .isEqualTo("needs_review");
    }
  }

  @Test
  void legacyFacadeRefusesTheSameGuardedScopeAndGuardedJournalRefusesLegacyStorage() {
    try (var store = new InMemoryDocumentStore()) {
      session(store).ingestEvents(OWNER, List.of(event("new", "Alder")));
      int size = store.size();
      assertThatThrownBy(
              () -> new StructuredMemorySession(SCOPE, POLICIES, store, text -> new float[] {1, 0}))
          .isInstanceOf(IllegalStateException.class);
      assertThat(store.size()).isEqualTo(size);
      assertThat(store.get("structured-server-policy").orElseThrow())
          .isNotEqualTo(StructuredCodec.encode(POLICIES));
    }
    try (var store = new InMemoryDocumentStore()) {
      new StructuredMemorySession(SCOPE, POLICIES, store, text -> new float[] {1, 0});
      int size = store.size();
      assertThatThrownBy(() -> new GuardedJournal(store, POLICIES, contract()))
          .isInstanceOf(IllegalStateException.class);
      assertThat(store.size()).isEqualTo(size);
    }
  }

  @Test
  void sourceAndScopeChecksPrecedeAnyBatchWriteAndEmbedding() {
    try (var store = new InMemoryDocumentStore()) {
      var journal = new GuardedJournal(store, POLICIES, contract());
      var calls = new ArrayList<String>();
      var session =
          new GuardedMemorySession(
              SCOPE,
              journal,
              text -> {
                calls.add(text);
                return new float[] {1, 0};
              });
      var forged = event("forged", "Birch");
      forged.put("source", "reviewer");
      assertThatThrownBy(
              () -> session.ingestEvents(OWNER, List.of(event("valid", "Alder"), forged)))
          .isInstanceOf(SecurityException.class);
      assertThat(session.snapshot(OWNER).get("operations")).isEqualTo(List.of());
      var stranger = Principal.agent("owner", "other", "subject");
      assertThatThrownBy(() -> session.retrieveScoped(stranger, query(DB, 0, 0)))
          .isInstanceOf(SecurityException.class);
      assertThatThrownBy(() -> session.snapshot(stranger)).isInstanceOf(SecurityException.class);
      var other = event("web", "Birch");
      other.put("key", "web");
      var future = event("future", "Cedar");
      future.put("recorded_at", 20L);
      session.ingestEvents(OWNER, List.of(event("db", "Alder"), other, future));
      assertThat(session.retrieveScoped(OWNER, query(DB, 0, 0)).get("hits"))
          .isEqualTo(List.of("db"));
      assertThat(calls).containsExactly("Use Alder", "Owner?");
      calls.clear();
      session.retrieveScoped(
          OWNER, query(new ResourceDescriptor("entity", "missing", "prod", "owner"), 0, 0));
      assertThat(calls).isEmpty();
    }
  }

  @Test
  void changedContractHeaderAndPersistedReceiptAreRejected() {
    try (var store = new InMemoryDocumentStore()) {
      var session = session(store);
      session.ingestEvents(OWNER, List.of(event("old", "Alder")));
      var changed =
          new StructuredGuardContract(
              "cantor-guard-contract-v1",
              "catalog-2",
              contract().epoch(),
              contract().dateAttestors(),
              contract().descriptors());
      assertThatThrownBy(() -> new GuardedJournal(store, POLICIES, changed))
          .isInstanceOf(IllegalStateException.class);
      String key = store.keysWithPrefix("structured-guarded:v1:").getFirst();
      var record = new LinkedHashMap<>(StructuredCodec.decode(store.get(key).orElseThrow()));
      record.put("receipts", List.of());
      store.put(key, StructuredCodec.encode(record));
      assertThatThrownBy(() -> session.snapshot(OWNER)).isInstanceOf(IllegalStateException.class);
    }
    try (var store = new InMemoryDocumentStore()) {
      var session = session(store);
      store.put("structured-server-policy", "changed");
      assertThatThrownBy(() -> session.snapshot(OWNER)).isInstanceOf(IllegalStateException.class);
    }
  }

  @Test
  void uncertainWritePoisonsEverySessionUntilBackingStoreIsClosedAndReopened(
      @TempDir Path directory) {
    Path log = directory.resolve("structured.log");
    try (var backing = FileDocumentStore.strict(log)) {
      backing.syncEveryWrite(true);
      var fail = new AtomicBoolean();
      DocumentStore flaky =
          (DocumentStore)
              Proxy.newProxyInstance(
                  DocumentStore.class.getClassLoader(),
                  new Class<?>[] {DocumentStore.class},
                  (proxy, method, args) -> {
                    try {
                      Object result = method.invoke(backing, args);
                      if (method.getName().equals("putIfAbsent") && fail.get())
                        throw new UncheckedIOException(
                            new IOException("acknowledgment lost after commit"));
                      return result;
                    } catch (InvocationTargetException error) {
                      throw error.getCause();
                    }
                  });
      var journal = new GuardedJournal(flaky, POLICIES, contract());
      var first = new GuardedMemorySession(SCOPE, journal, text -> new float[] {1, 0});
      var second =
          new GuardedMemorySession(
              MemoryScope.of("tenant", "second"), journal, text -> new float[] {1, 0});
      fail.set(true);
      assertThatThrownBy(() -> first.ingestEvents(OWNER, List.of(event("saved", "Alder"))))
          .isInstanceOf(UncheckedIOException.class);
      assertThatThrownBy(() -> first.snapshot(OWNER)).isInstanceOf(IllegalStateException.class);
      assertThatThrownBy(() -> second.snapshot(Principal.agent("owner", "tenant", "second")))
          .isInstanceOf(IllegalStateException.class);
      assertThatThrownBy(
              () ->
                  new GuardedMemorySession(
                      MemoryScope.of("tenant", "third"), journal, text -> new float[] {1, 0}))
          .isInstanceOf(IllegalStateException.class);
    }
    // This injected failure occurred after a real fsync; a fresh store replays those durable bytes.
    try (var reopened = FileDocumentStore.strict(log)) {
      assertThat(
              session(reopened)
                  .ingestEvents(OWNER, List.of(event("saved", "Alder")))
                  .getFirst()
                  .get("replayed"))
          .isEqualTo(true);
    }
  }

  @Test
  void replayRejectsWrongVersionExtraFieldsUnknownKindsAndSequenceGaps() {
    List<Consumer<Map<String, Object>>> changes =
        List.of(
            row -> row.put("format", "future-version"),
            row -> row.put("configuration_sha256", "0".repeat(64)),
            row -> row.put("type", "promote"),
            row -> row.put("events", "not-a-list"),
            row -> row.put("events", List.of("not-an-event")),
            row -> row.put("ignored", true));
    for (var change : changes) {
      try (var store = new InMemoryDocumentStore()) {
        var session = session(store);
        session.ingestEvents(OWNER, List.of(event("saved", "Alder")));
        String key = store.keysWithPrefix("structured-guarded:v1:").getFirst();
        var row = new LinkedHashMap<>(StructuredCodec.decode(store.get(key).orElseThrow()));
        change.accept(row);
        store.put(key, StructuredCodec.encode(row));
        assertThatThrownBy(() -> session.snapshot(OWNER)).isInstanceOf(IllegalStateException.class);
      }
    }
    try (var store = new InMemoryDocumentStore()) {
      var session = session(store);
      session.ingestEvents(OWNER, List.of(event("saved", "Alder")));
      String key = store.keysWithPrefix("structured-guarded:v1:").getFirst();
      store.put(key.substring(0, key.length() - 1) + "1", store.get(key).orElseThrow());
      store.delete(key);
      assertThatThrownBy(() -> session.snapshot(OWNER)).isInstanceOf(IllegalStateException.class);
    }
  }

  @Test
  void incompatibleEpochAuthorityAndScopeHeadersCannotBeReopened() {
    List<StructuredGuardContract> changes =
        List.of(
            new StructuredGuardContract(
                "cantor-guard-contract-v1",
                "catalog-1",
                LocalDate.of(2020, 1, 1),
                contract().dateAttestors(),
                contract().descriptors()),
            new StructuredGuardContract(
                "cantor-guard-contract-v1",
                "catalog-1",
                contract().epoch(),
                Set.of("owner"),
                contract().descriptors()),
            new StructuredGuardContract(
                "cantor-guard-contract-v1",
                "catalog-1",
                contract().epoch(),
                contract().dateAttestors(),
                Map.of(
                    "db",
                    new ResourceDescriptor("entity", "database", "test", "owner"),
                    "web",
                    WEB)));
    for (var change : changes) {
      try (var store = new InMemoryDocumentStore()) {
        session(store);
        assertThatThrownBy(() -> new GuardedJournal(store, POLICIES, change))
            .isInstanceOf(IllegalStateException.class);
      }
    }
    try (var store = new InMemoryDocumentStore()) {
      var session = session(store);
      String policy = store.keysWithPrefix("structured-temporal:").getFirst();
      store.put(
          policy,
          StructuredCodec.encode(Map.of("scope", Map.of("tenant", "other", "subject", "subject"))));
      assertThatThrownBy(() -> session.snapshot(OWNER)).isInstanceOf(IllegalStateException.class);
      assertThatThrownBy(() -> new GuardedJournal(store, POLICIES, contract()))
          .isInstanceOf(IllegalStateException.class);
    }
  }

  @Test
  void orphanOperationsUnknownKeysAndLegacyRecordsCannotBeAdopted() {
    for (String kind : List.of("orphan", "unknown", "legacy")) {
      try (var store = new InMemoryDocumentStore()) {
        var session = session(store);
        session.ingestEvents(OWNER, List.of(event("saved", "Alder")));
        String operation = store.keysWithPrefix("structured-guarded:v1:").getFirst();
        String policy = store.keysWithPrefix("structured-temporal:").getFirst();
        if (kind.equals("orphan")) store.delete(policy);
        else if (kind.equals("unknown")) store.put("future-schema", "retained");
        else
          store.put(
              policy.substring(0, policy.length() - "policy".length())
                  + "operation:00000000000000000000",
              store.get(operation).orElseThrow());
        assertThatThrownBy(() -> new GuardedJournal(store, POLICIES, contract()))
            .isInstanceOf(IllegalStateException.class);
      }
    }
  }

  @Test
  void malformedBatchAndResolutionSourceCannotPartiallyWrite() {
    try (var store = new InMemoryDocumentStore()) {
      var session = session(store);
      var malformed = event("bad", "Birch");
      malformed.remove("id");
      assertThatThrownBy(
              () -> session.ingestEvents(OWNER, List.of(event("good", "Alder"), malformed)))
          .isInstanceOf(IllegalArgumentException.class);
      assertThat(session.snapshot(OWNER).get("operations")).isEqualTo(List.of());
      var forged = event("resolution", "unused");
      forged.put("source", "reviewer");
      assertThatThrownBy(() -> session.resolvePending(OWNER, List.of(forged)))
          .isInstanceOf(SecurityException.class);
      session.ingestEvents(OWNER, List.of(event("good", "Alder")));
      var changed = event("good", "Alder");
      changed.remove("temporal_basis");
      assertThatThrownBy(() -> session.ingestEvents(OWNER, List.of(changed)))
          .isInstanceOf(IllegalArgumentException.class);
      assertThat(session.retrieveScoped(OWNER, query(DB, 0, 0)).get("hits"))
          .isEqualTo(List.of("good"));
    }
  }

  @Test
  void concurrentExactCommitIsReportedAndOnlyExplicitRetryReusesIt() {
    try (var backing = new InMemoryDocumentStore()) {
      var collide = new AtomicBoolean();
      DocumentStore competing =
          (DocumentStore)
              Proxy.newProxyInstance(
                  DocumentStore.class.getClassLoader(),
                  new Class<?>[] {DocumentStore.class},
                  (proxy, method, args) -> {
                    try {
                      Object result = method.invoke(backing, args);
                      if (method.getName().equals("putIfAbsent")
                          && collide.get()
                          && ((String) args[0]).startsWith("structured-guarded:")) return false;
                      return result;
                    } catch (InvocationTargetException error) {
                      throw error.getCause();
                    }
                  });
      var session = session(competing);
      collide.set(true);
      assertThatThrownBy(() -> session.ingestEvents(OWNER, List.of(event("saved", "Alder"))))
          .isInstanceOf(IllegalStateException.class);
      collide.set(false);
      assertThat(
              session
                  .ingestEvents(OWNER, List.of(event("saved", "Alder")))
                  .getFirst()
                  .get("replayed"))
          .isEqualTo(true);
      assertThat(backing.keysWithPrefix("structured-guarded:v1:")).hasSize(1);
    }
  }
}
