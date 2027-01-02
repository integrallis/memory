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

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.session.CreateSessionRequest;
import org.springframework.ai.session.DefaultSessionService;
import org.springframework.ai.session.EventFilter;
import org.springframework.ai.session.SessionAttributes;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.SessionService;

/**
 * #872 follow-ups: a write made after an overlay restore and before the restore guards run is a new
 * write and is kept; a capturing service holds no lock while its delegate runs, so an erasure never
 * waits on the delegate's work (Spring AI's compaction summarising with a model inside {@code
 * appendEvent}) and a delegate may append to another session.
 */
class SessionLogFollowupTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final Principal OWNER = Principal.user("jordan", "acme");

  private final InMemoryDocumentStore store = new InMemoryDocumentStore();
  private final MemorySessionRepository repository =
      MemorySessionRepository.builder().documents(store).tenant("acme").build();
  private final Memory memory =
      SessionErasure.register(
              Memory.builder().embedder(SessionFixtures.wordEmbedder()).purgeScheduling(false),
              repository,
              "guest")
          .build();
  private final DefaultSessionService base =
      DefaultSessionService.builder().sessionRepository(repository).build();

  /** What the delegate does inside {@code appendEvent}, after its own append. */
  private final AtomicReference<Runnable> inside = new AtomicReference<>();

  @AfterEach
  void tearDown() {
    memory.close();
    repository.close();
  }

  private static SessionEvent event(String session, String id, String text) {
    return SessionEvent.builder().id(id).sessionId(session).message(new UserMessage(text)).build();
  }

  private void open(SessionService service, String session) {
    service.create(
        CreateSessionRequest.builder()
            .id(session)
            .metadata(SessionAttributes.PRINCIPAL_NAME, "jordan")
            .build());
  }

  /** The application's service: the capture over a delegate that may do more inside an append. */
  private SessionService capturing() {
    var delegate =
        (SessionService)
            java.lang.reflect.Proxy.newProxyInstance(
                SessionService.class.getClassLoader(),
                new Class<?>[] {SessionService.class},
                (proxy, method, args) -> {
                  try {
                    var out = method.invoke(base, args);
                    if (method.getName().equals("appendEvent")) {
                      var work = inside.getAndSet(null);
                      if (work != null) work.run();
                    }
                    return out;
                  } catch (java.lang.reflect.InvocationTargetException failure) {
                    throw failure.getCause();
                  }
                });
    return new SessionEventCapture(memory, repository, "guest", Clock.systemUTC())
        .decorate(delegate);
  }

  private boolean logHolds(String session, String text) {
    return repository.findEvents(session, EventFilter.all()).stream()
        .anyMatch(e -> e.hasMessage() && String.valueOf(e.getMessage().getText()).contains(text));
  }

  private boolean workingMemoryHolds(String session, String text) {
    return memory
        .session(JORDAN.withSession(session))
        .map(m -> m.messages())
        .orElse(List.of())
        .stream()
        .anyMatch(turn -> turn.content().contains(text));
  }

  /**
   * A restore rolls the event counter back while an erasure's watermark survives: a write made
   * before the restore guards run still counts above the watermark, and is kept and captured.
   */
  @Test
  void aWriteAfterAnOverlayRestoreCountsAboveTheWatermark() {
    var service = capturing();
    open(service, "chat-1");
    service.appendEvent(event("chat-1", "e1", "Secret Quillmarsh562"));
    var backup = new LinkedHashMap<String, String>();
    store.keysWithPrefix("").forEach(key -> backup.put(key, store.get(key).orElseThrow()));
    service.appendEvent(event("chat-1", "e2", "More Quillmarsh562"));
    memory.eraseRecords(OWNER, JORDAN, "jordan", Optional.empty(), "e-1");

    backup.forEach(store::put);
    service.appendEvent(event("chat-1", "e3", "After the restore Marigoldpass909"));
    assertThat(workingMemoryHolds("chat-1", "Marigoldpass909")).isTrue();
    memory.erasurePurge().resume();

    assertThat(logHolds("chat-1", "Quillmarsh562")).isFalse();
    assertThat(logHolds("chat-1", "Marigoldpass909")).isTrue();
    assertThat(workingMemoryHolds("chat-1", "Marigoldpass909")).isTrue();
  }

  /**
   * A repository opened over the restored store (another process) reads the highest watermark from
   * the store: its writes count above it too, and the restore guards keep them.
   */
  @Test
  void aRepositoryOpenedAfterARestoreCountsAboveTheWatermark() {
    var service = capturing();
    open(service, "chat-1");
    service.appendEvent(event("chat-1", "e1", "Secret Quillmarsh562"));
    var backup = new LinkedHashMap<String, String>();
    store.keysWithPrefix("").forEach(key -> backup.put(key, store.get(key).orElseThrow()));
    service.appendEvent(event("chat-1", "e2", "More Quillmarsh562"));
    memory.eraseRecords(OWNER, JORDAN, "jordan", Optional.empty(), "e-1");
    backup.forEach(store::put);

    try (var reopened = MemorySessionRepository.builder().documents(store).tenant("acme").build()) {
      reopened.appendEvent(event("chat-1", "e3", "Written elsewhere Marigoldpass909"));
    }
    memory.erasurePurge().resume();

    assertThat(logHolds("chat-1", "Quillmarsh562")).isFalse();
    assertThat(logHolds("chat-1", "Marigoldpass909")).isTrue();
  }

  /**
   * The delegate's work inside an append (Spring AI summarising a compaction with a model) holds no
   * lock an erasure needs: an erasure started meanwhile on another thread finishes without waiting
   * for it.
   */
  @Test
  void anErasureDoesNotWaitOnTheDelegatesWorkInsideAnAppend() {
    var service = capturing();
    open(service, "chat-1");
    service.appendEvent(event("chat-1", "e1", "Hello Willowglass"));
    var erasedMeanwhile = new AtomicBoolean();
    inside.set(
        () -> {
          var erasure =
              new Thread(
                  () -> memory.eraseRecords(OWNER, JORDAN, "jordan", Optional.empty(), "e-1"));
          erasure.start();
          try {
            erasure.join(5_000);
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
          }
          erasedMeanwhile.set(!erasure.isAlive());
        });

    service.appendEvent(event("chat-1", "e2", "Summarised later Brackenford217"));

    assertThat(erasedMeanwhile).isTrue();
    assertThat(logHolds("chat-1", "Willowglass")).isFalse();
  }

  /**
   * A delegate may append to another session inside an append, whichever session's lock orders
   * first: nothing throws, and both are kept. (Sessions hash to lock stripes, so several pairs in
   * both directions meet an inverted order.)
   */
  @Test
  void aDelegateMayAppendToAnotherSessionInsideAnAppend() {
    var service = capturing();
    for (int pair = 0; pair < 8; pair++) {
      var a = "chat-a" + pair;
      var b = "chat-b" + pair;
      open(service, a);
      open(service, b);
      for (var direction : List.of(List.of(a, b), List.of(b, a))) {
        var outer = direction.get(0);
        var nested = direction.get(1);
        var id = outer + "-" + nested;
        inside.set(() -> base.appendEvent(event(nested, id + "-side", "Side note " + id)));

        service.appendEvent(event(outer, id, "Hello " + id));

        assertThat(logHolds(outer, "Hello " + id)).isTrue();
        assertThat(logHolds(nested, "Side note " + id)).isTrue();
        assertThat(workingMemoryHolds(outer, "Hello " + id)).isTrue();
      }
    }
  }
}
