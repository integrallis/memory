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
package com.integrallis.memory.spring.ai.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.erasure.ErasureCertificate;
import com.integrallis.memory.api.erasure.PurgeStatus;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.ErasurePurge;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.session.CreateSessionRequest;
import org.springframework.ai.session.DefaultSessionService;
import org.springframework.ai.session.EventFilter;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionAttributes;
import org.springframework.ai.session.SessionEvent;

/**
 * #872 review: the boundary of a selected erasure of the Spring AI session log. Every event is
 * stamped with the principal it was written under and the tenant's event count, and the erasure's
 * watermark is frozen with its selection, so an event logged before the erasure is erased wherever
 * it is (captured late, in a session whose owner changed, in a session deleted and restored) and an
 * event logged after it is kept.
 */
class SessionLogErasureBoundaryTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal OWNER = Principal.user("jordan", "acme");

  private final InMemoryDocumentStore store = new InMemoryDocumentStore();
  private final MemorySessionRepository repository =
      MemorySessionRepository.builder().documents(store).tenant("acme").build();

  /** Runs inside the erasure's guard pass, before the session log's own guard. */
  private final AtomicReference<Runnable> during = new AtomicReference<>();

  private final Memory memory =
      SessionErasure.register(
              Memory.builder()
                  .embedder(SessionFixtures.wordEmbedder())
                  .purgeScheduling(false)
                  .erasureStep(
                      new ErasurePurge.RestoreGuard() {
                        @Override
                        public int eraseRestored(ErasureCertificate certificate) {
                          var run = during.getAndSet(null);
                          if (run != null) run.run();
                          return 0;
                        }

                        @Override
                        public boolean supportsRecordErasure() {
                          return true;
                        }
                      }),
              repository,
              "guest")
          .build();
  private final DefaultSessionService service =
      DefaultSessionService.builder().sessionRepository(repository).build();

  @AfterEach
  void tearDown() {
    memory.close();
    repository.close();
  }

  private static SessionEvent event(String session, String id, String text) {
    return SessionEvent.builder().id(id).sessionId(session).message(new UserMessage(text)).build();
  }

  private void open(String session, String principal) {
    service.create(
        CreateSessionRequest.builder()
            .id(session)
            .metadata(SessionAttributes.PRINCIPAL_NAME, principal)
            .build());
  }

  private void capture(String session, List<SessionEvent> events) {
    new WorkingMemoryTurns(memory, repository, "guest")
        .append(repository.findById(session), events, WorkingMemoryTurns.ids(events));
  }

  private void say(String session, String id, String text) {
    var events = List.of(event(session, id, text));
    events.forEach(service::appendEvent);
    capture(session, events);
  }

  private boolean logHolds(String session, String text) {
    return repository.findEvents(session, EventFilter.all()).stream()
        .anyMatch(e -> e.hasMessage() && String.valueOf(e.getMessage().getText()).contains(text));
  }

  private boolean workingMemoryHolds(MemoryScope segment, String session, String text) {
    return memory
        .session(segment.withSession(session))
        .map(m -> m.messages())
        .orElse(List.of())
        .stream()
        .anyMatch(turn -> turn.content().contains(text));
  }

  private boolean storeHolds(String text) {
    return store.keysWithPrefix("").stream()
        .anyMatch(key -> store.get(key).orElse("").contains(text));
  }

  private PurgeStatus status() {
    return memory.erasureStatus("acme", "e-1").orElseThrow().purgeStatus();
  }

  /** Logged before the erasure, captured after it: refused at capture, erased from the log. */
  @Test
  void anEventLoggedBeforeTheErasureAndCapturedAfterItIsNeverTakenIn() {
    open("chat-1", "jordan");
    say("chat-1", "e1", "Hello Willowglass");
    var inflight = List.of(event("chat-1", "e2", "My code is Quillmarsh562"));
    inflight.forEach(repository::appendEvent);

    var certificate = memory.eraseRecords(OWNER, JORDAN, "jordan", Optional.empty(), "e-1");
    capture("chat-1", inflight);
    memory.purgePending();

    assertThat(certificate.complete()).isTrue();
    assertThat(status()).isEqualTo(PurgeStatus.PURGED);
    assertThat(logHolds("chat-1", "Quillmarsh562")).isFalse();
    assertThat(workingMemoryHolds(JORDAN, "chat-1", "Quillmarsh562")).isFalse();
    assertThat(storeHolds("Quillmarsh562")).isFalse();
  }

  /** Appended after the selection is frozen, before the log's guard runs: a new write, kept. */
  @Test
  void anEventAppendedAfterTheFreezeIsKept() {
    open("chat-1", "jordan");
    say("chat-1", "e1", "Hello Willowglass");
    var late = List.of(event("chat-1", "e2", "New after erasure Brackenford217"));
    during.set(() -> late.forEach(repository::appendEvent));

    memory.eraseRecords(OWNER, JORDAN, "jordan", Optional.empty(), "e-1");
    capture("chat-1", late);

    assertThat(logHolds("chat-1", "Willowglass")).isFalse();
    assertThat(logHolds("chat-1", "Brackenford217")).isTrue();
    assertThat(workingMemoryHolds(JORDAN, "chat-1", "Brackenford217")).isTrue();
  }

  /** A session deleted before the erasure and brought back by a key-level restore is erased. */
  @Test
  void aSessionDeletedBeforeTheErasureAndRestoredIsErased() {
    open("chat-1", "jordan");
    say("chat-1", "e1", "Secret Quillmarsh562");
    var backup = new LinkedHashMap<String, String>();
    store.keysWithPrefix("").forEach(key -> backup.put(key, store.get(key).orElseThrow()));
    repository.delete("chat-1");
    open("chat-2", "jordan");
    // Written after the backup: the restore rolls the event counter back below it.
    say("chat-2", "e5", "Jordan again Willowglass");
    memory.eraseRecords(OWNER, JORDAN, "jordan", Optional.empty(), "e-1");
    memory.purgePending();

    backup.forEach(store::put);
    assertThat(logHolds("chat-1", "Quillmarsh562")).isTrue();
    memory.erasurePurge().resume();

    assertThat(logHolds("chat-1", "Quillmarsh562")).isFalse();
    assertThat(storeHolds("Quillmarsh562")).isFalse();
    // The restore rolled the event counter back below the erasure's mark: a new event must still
    // count above it, so the next re-check keeps it.
    say("chat-2", "e9", "After the restore Marigoldpass909");
    memory.erasurePurge().resume();
    assertThat(logHolds("chat-2", "Marigoldpass909")).isTrue();
  }

  /**
   * A restored event the restore guards have not re-checked yet is still refused by capture: it was
   * written before an erasure of its author.
   */
  @Test
  void aRestoredEventIsRefusedByCaptureBeforeTheRestoreGuardsRun() {
    open("chat-1", "jordan");
    say("chat-1", "e1", "Hello Willowglass");
    var inflight = List.of(event("chat-1", "e2", "My code is Quillmarsh562"));
    inflight.forEach(repository::appendEvent);
    var backup = new LinkedHashMap<String, String>();
    store.keysWithPrefix("").forEach(key -> backup.put(key, store.get(key).orElseThrow()));
    memory.eraseRecords(OWNER, JORDAN, "jordan", Optional.empty(), "e-1");
    backup.forEach(store::put);
    assertThat(logHolds("chat-1", "Quillmarsh562")).isTrue();

    capture("chat-1", inflight);

    assertThat(workingMemoryHolds(JORDAN, "chat-1", "Quillmarsh562")).isFalse();
  }

  /** A whole store restored from before the erasure is erased again. */
  @Test
  void aWholeStoreRestoredFromBeforeTheErasureIsErasedAgain() {
    open("chat-1", "jordan");
    say("chat-1", "e1", "Secret Quillmarsh562");
    var backup = new LinkedHashMap<String, String>();
    store.keysWithPrefix("").forEach(key -> backup.put(key, store.get(key).orElseThrow()));
    memory.eraseRecords(OWNER, JORDAN, "jordan", Optional.empty(), "e-1");
    memory.purgePending();

    store.keysWithPrefix("").forEach(store::delete);
    backup.forEach(store::put);
    memory.erasurePurge().resume();
    open("chat-3", "jordan");
    say("chat-3", "e3", "After the restore Marigoldpass909");
    memory.erasurePurge().resume();

    assertThat(logHolds("chat-1", "Quillmarsh562")).isFalse();
    assertThat(storeHolds("Quillmarsh562")).isFalse();
    assertThat(logHolds("chat-3", "Marigoldpass909")).isTrue();
  }

  /**
   * Jordan spoke in the session before its owner was changed to Dana: Jordan's words are still
   * Jordan's, and go with Jordan's erasure; what Dana says afterwards stays.
   */
  @Test
  void anOwnerChangeKeepsEachEventWithThePrincipalItWasWrittenUnder() {
    open("chat-1", "jordan");
    say("chat-1", "e1", "Jordan secret Quillmarsh562");
    repository.save(
        Session.builder().id("chat-1").metadata(SessionAttributes.PRINCIPAL_NAME, "dana").build());
    say("chat-1", "e2", "Dana says Brackenford217");

    var certificate = memory.eraseRecords(OWNER, JORDAN, "jordan", Optional.empty(), "e-1");
    memory.purgePending();

    assertThat(certificate.complete()).isTrue();
    assertThat(status()).isEqualTo(PurgeStatus.PURGED);
    assertThat(logHolds("chat-1", "Quillmarsh562")).isFalse();
    assertThat(workingMemoryHolds(JORDAN, "chat-1", "Quillmarsh562")).isFalse();
    assertThat(logHolds("chat-1", "Brackenford217")).isTrue();
  }

  /**
   * A log write from another thread waits while an erasure holds the segment: it lands after the
   * erasure, a new write, and is kept.
   */
  @Test
  void aLogWriteFromAnotherThreadWaitsForTheErasure() throws Exception {
    open("chat-1", "jordan");
    say("chat-1", "e1", "Hello Willowglass");
    var writer = new java.util.concurrent.atomic.AtomicReference<Thread>();
    var finishedDuringErasure = new java.util.concurrent.atomic.AtomicBoolean();
    during.set(
        () -> {
          var thread =
              new Thread(
                  () -> repository.appendEvent(event("chat-1", "e2", "Late Brackenford217")));
          writer.set(thread);
          thread.start();
          try {
            thread.join(500);
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
          }
          finishedDuringErasure.set(!thread.isAlive());
        });

    memory.eraseRecords(OWNER, JORDAN, "jordan", Optional.empty(), "e-1");
    writer.get().join(10_000);

    assertThat(finishedDuringErasure).isFalse();
    assertThat(logHolds("chat-1", "Willowglass")).isFalse();
    assertThat(logHolds("chat-1", "Brackenford217")).isTrue();
  }

  /**
   * #873 review: an erasure runs between a capturing service's log write and its capture, and an
   * earlier guard fails, leaving it BEGUN. The watermark was recorded at the freeze, so the capture
   * refuses the event, and the retry erases it from the log and certifies PURGED with nothing left.
   */
  @Test
  void anErasureBetweenALogWriteAndItsCaptureLeavesNothing() throws Exception {
    open("chat-1", "jordan");
    var fire = new java.util.concurrent.atomic.AtomicBoolean(true);
    var first = new AtomicReference<String>("none");
    var delegate =
        (org.springframework.ai.session.SessionService)
            java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {org.springframework.ai.session.SessionService.class},
                (proxy, method, args) -> {
                  Object out;
                  try {
                    out = method.invoke(service, args);
                  } catch (java.lang.reflect.InvocationTargetException failure) {
                    throw failure.getCause();
                  }
                  if (method.getName().equals("appendEvent") && fire.getAndSet(false)) {
                    during.set(
                        () -> {
                          throw new IllegalStateException("structured.log unavailable");
                        });
                    var erasure =
                        new Thread(
                            () -> {
                              try {
                                memory.eraseRecords(
                                    OWNER, JORDAN, "jordan", Optional.empty(), "e-1");
                                first.set("completed");
                              } catch (RuntimeException failed) {
                                first.set("failed");
                              }
                            });
                    erasure.start();
                    erasure.join(30_000);
                  }
                  return out;
                });
    var capturing =
        new SessionEventCapture(memory, repository, "guest", java.time.Clock.systemUTC())
            .decorate(delegate);

    capturing.appendEvent(event("chat-1", "e1", "My code is Quillmarsh562"));

    assertThat(first.get()).isEqualTo("failed");
    assertThat(status()).isEqualTo(PurgeStatus.BEGUN);
    assertThat(workingMemoryHolds(JORDAN, "chat-1", "Quillmarsh562")).isFalse();
    var retry = memory.eraseRecords(OWNER, JORDAN, "jordan", Optional.empty(), "e-1");
    memory.purgePending();
    assertThat(retry.complete()).isTrue();
    assertThat(status()).isEqualTo(PurgeStatus.PURGED);
    assertThat(workingMemoryHolds(JORDAN, "chat-1", "Quillmarsh562")).isFalse();
    assertThat(logHolds("chat-1", "Quillmarsh562")).isFalse();
    assertThat(storeHolds("Quillmarsh562")).isFalse();
  }

  /**
   * A turn of the author's, logged before the erasure, that enters working memory inside the
   * erasure (after its selection was frozen) is held but not selected: the log's erasure refuses it
   * rather than keep it and certify the erasure.
   */
  @Test
  void aTurnHeldAfterTheFreezeBelowTheWatermarkRefuses() {
    open("chat-1", "jordan");
    say("chat-1", "e1", "Hello Willowglass");
    repository.appendEvent(event("chat-1", "e2", "My code is Quillmarsh562"));
    during.set(
        () ->
            memory.append(
                OWNER,
                JORDAN.withSession("chat-1"),
                com.integrallis.memory.api.model.MemoryMessage.user(
                        "My code is Quillmarsh562", java.time.Instant.now())
                    .withId("e2")));

    assertThatThrownBy(() -> memory.eraseRecords(OWNER, JORDAN, "jordan", Optional.empty(), "e-1"))
        .hasMessageContaining("held in working memory but not in its selection");
    assertThat(status()).isNotEqualTo(PurgeStatus.PURGED);
  }

  /**
   * A repository opened before the erasure (another writer over the store) reads the floor the
   * erasure stored: after a restore rolls the counter back, its writes still count above the
   * watermark and the restore guards keep them.
   */
  @Test
  void aRepositoryOpenedBeforeTheErasureReadsTheStoredFloor() {
    open("chat-1", "jordan");
    say("chat-1", "e1", "Secret Quillmarsh562");
    var backup = new LinkedHashMap<String, String>();
    store.keysWithPrefix("").forEach(key -> backup.put(key, store.get(key).orElseThrow()));
    say("chat-1", "e2", "More Quillmarsh562");
    try (var other = MemorySessionRepository.builder().documents(store).tenant("acme").build()) {
      memory.eraseRecords(OWNER, JORDAN, "jordan", Optional.empty(), "e-1");
      backup.forEach(store::put);
      other.appendEvent(event("chat-1", "e3", "Written elsewhere Marigoldpass909"));
    }
    memory.erasurePurge().resume();

    assertThat(logHolds("chat-1", "Quillmarsh562")).isFalse();
    assertThat(logHolds("chat-1", "Marigoldpass909")).isTrue();
  }

  /** Another principal's session stays, even when it quotes the author. */
  @Test
  void anotherPrincipalsSessionStays() {
    open("chat-1", "jordan");
    say("chat-1", "e1", "Jordan Quillmarsh562");
    open("chat-d", "dana");
    say("chat-d", "d1", "Dana quoting jordan: Quillmarsh562 Brackenford217");

    memory.eraseRecords(OWNER, JORDAN, "jordan", Optional.empty(), "e-1");
    memory.purgePending();

    assertThat(logHolds("chat-1", "Quillmarsh562")).isFalse();
    assertThat(logHolds("chat-d", "Brackenford217")).isTrue();
  }

  /** An erased event's id stays taken in the tenant: another session cannot reuse it. */
  @Test
  void anErasedEventsIdCannotBeReusedInAnotherSession() {
    open("chat-1", "jordan");
    say("chat-1", "e1", "Jordan Quillmarsh562");
    memory.eraseRecords(OWNER, JORDAN, "jordan", Optional.empty(), "e-1");
    open("chat-2", "jordan");

    assertThatThrownBy(() -> service.appendEvent(event("chat-2", "e1", "fresh text")))
        .isInstanceOf(RuntimeException.class);
    assertThat(logHolds("chat-2", "fresh text")).isFalse();
  }
}
