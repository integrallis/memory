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
package com.integrallis.memory.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import com.integrallis.memory.api.extraction.WorkingMemoryListener;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.MemoryType;
import com.integrallis.memory.api.model.WorkingMemory;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.store.embedded.BruteForceVectorIndex;
import com.integrallis.memory.store.embedded.InMemoryDocumentStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #305's helper, {@link WorkingMemorySessions#serialized}, on the properties the race test relies
 * on but cannot see: listener calls wait until the thread holds no session lock, a read never
 * blocks on a writer, nested calls cannot take locks out of order, and {@link
 * WorkingMemorySessions#update} keeps what it did not change.
 */
class SessionSerializationTest {

  private static final MemoryScope SEGMENT = MemoryScope.of("acme", "jordan");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  private final List<String> heard = new ArrayList<>();
  private MemoryStore longTerm;
  private WorkingMemorySessions sessions;

  @BeforeEach
  void setUp() {
    longTerm =
        new MemoryStore(
            new InMemoryDocumentStore(),
            new BruteForceVectorIndex(4),
            null,
            RetrievalSettings.defaults().semanticOnly());
    sessions =
        new WorkingMemorySessions(
            new InMemoryDocumentStore(),
            longTerm,
            new WorkingMemoryListener() {
              @Override
              public void messageAppended(MemoryScope session, MemoryMessage message) {
                heard.add(message.content());
              }
            });
  }

  @AfterEach
  void tearDown() {
    longTerm.close();
  }

  @Test
  void aListenerCallMadeInsideSerializedRunsOnlyAfterTheOutermostCallReturns() {
    var session = SEGMENT.withSession("s");
    var heardInside =
        sessions.serialized(
            session,
            () -> {
              sessions.append(
                  session,
                  MemoryMessage.user("one", T0),
                  T0,
                  com.integrallis.memory.api.provenance.Trust.REPORTED);
              sessions.append(
                  session,
                  MemoryMessage.user("two", T0),
                  T0,
                  com.integrallis.memory.api.provenance.Trust.REPORTED);
              return List.copyOf(heard);
            });

    assertThat(heardInside).isEmpty();
    assertThat(heard).containsExactly("one", "two");
  }

  @Test
  void aReadDoesNotWaitForAWriterHoldingTheSessionLock() throws Exception {
    var session = SEGMENT.withSession("s");
    sessions.append(
        session,
        MemoryMessage.user("hello", T0),
        T0,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    var held = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    try (var pool = Executors.newSingleThreadExecutor()) {
      var writer =
          pool.submit(
              () ->
                  sessions.serialized(
                      session,
                      () -> {
                        held.countDown();
                        try {
                          release.await();
                        } catch (InterruptedException e) {
                          Thread.currentThread().interrupt();
                        }
                        return null;
                      }));
      held.await();
      // Live: read straight from the store. Expired: reported absent, removal left to the holder.
      assertThat(sessions.get(session, T0)).isPresent();
      assertThat(sessions.get(session, T0.plus(WorkingMemory.DEFAULT_TTL).plusSeconds(1)))
          .isEmpty();
      release.countDown();
      writer.get(10, TimeUnit.SECONDS);
    }
    // Still stored: the read that found it expired could not take the lock, so it removed nothing.
    assertThat(sessions.listSessions(SEGMENT)).containsExactly("s");
  }

  @Test
  void nestedCallsThatWouldTakeLocksOutOfOrderAreRefused() {
    // Two sessions on different stripes; the one on the higher stripe is held first.
    var sessionsByStripe = new ArrayList<MemoryScope>();
    for (var i = 0; sessionsByStripe.size() < 2; i++) {
      var candidate = SEGMENT.withSession("s" + i);
      if (sessionsByStripe.isEmpty() || stripe(candidate) != stripe(sessionsByStripe.getFirst())) {
        sessionsByStripe.add(candidate);
      }
    }
    sessionsByStripe.sort(java.util.Comparator.comparingInt(SessionSerializationTest::stripe));
    var low = sessionsByStripe.get(0);
    var high = sessionsByStripe.get(1);

    assertThatIllegalStateException()
        .isThrownBy(() -> sessions.serialized(high, () -> sessions.serialized(low, () -> null)))
        .withMessageContaining("session lock order");
    // Named together, they are taken in order.
    assertThat(sessions.serialized(List.of(high, low), () -> "ran")).isEqualTo("ran");
    // And the other way round nests fine.
    assertThat(sessions.serialized(low, () -> sessions.serialized(high, () -> "ran")))
        .isEqualTo("ran");
  }

  @Test
  void excludingASegmentWaitsForItsSessionCallsAndCannotBeEnteredFromOne() throws Exception {
    var session = SEGMENT.withSession("s");
    // Inside a session call, the segment cannot be excluded: that would invert the lock order.
    assertThatIllegalStateException()
        .isThrownBy(() -> sessions.serialized(session, () -> sessions.exclusive(SEGMENT, () -> 1)))
        .withMessageContaining("session lock order");
    // Inside an exclusion, session calls on the segment run.
    sessions.exclusive(
        SEGMENT,
        () ->
            sessions.append(
                session,
                MemoryMessage.user("inside", T0),
                T0,
                com.integrallis.memory.api.provenance.Trust.REPORTED));
    assertThat(heard).containsExactly("inside");

    // A session call waits for the exclusion to end.
    var excluded = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var holder =
          pool.submit(
              () ->
                  sessions.exclusive(
                      SEGMENT,
                      () -> {
                        excluded.countDown();
                        try {
                          release.await();
                        } catch (InterruptedException e) {
                          Thread.currentThread().interrupt();
                        }
                        return null;
                      }));
      excluded.await();
      var writer =
          pool.submit(
              () ->
                  sessions.append(
                      session,
                      MemoryMessage.user("after", T0),
                      T0,
                      com.integrallis.memory.api.provenance.Trust.REPORTED));
      Thread.sleep(100);
      assertThat(writer.isDone())
          .as("a session call waits while the segment is excluded")
          .isFalse();
      release.countDown();
      holder.get(10, TimeUnit.SECONDS);
      writer.get(10, TimeUnit.SECONDS);
    }
    assertThat(heard).containsExactly("inside", "after");
  }

  @Test
  void updateKeepsWhatTheChangeDidNotTouchAndRefusesToMoveTheSession() {
    var session = SEGMENT.withSession("s");
    sessions.append(
        session,
        MemoryMessage.user("hello", T0),
        T0,
        com.integrallis.memory.api.provenance.Trust.REPORTED);
    sessions.stage(
        session,
        MemoryRecord.create("n-1", session, MemoryType.SEMANTIC, "A note.", Map.of(), T0),
        T0,
        java.util.Map.of());

    var updated = sessions.update(session, T0, stored -> stored.withMaxTokens(1234));

    assertThat(updated).isPresent();
    var stored = sessions.get(session, T0).orElseThrow();
    assertThat(stored.maxTokens()).isEqualTo(1234);
    assertThat(stored.messages()).extracting(MemoryMessage::content).containsExactly("hello");
    assertThat(stored.staged()).extracting(MemoryRecord::id).containsExactly("n-1");
    assertThat(sessions.update(SEGMENT.withSession("absent"), T0, s -> s)).isEmpty();
    assertThatIllegalArgumentException()
        .isThrownBy(
            () ->
                sessions.update(
                    session, T0, s -> WorkingMemory.create(SEGMENT.withSession("elsewhere"), T0)));
  }

  /** The stripe {@link WorkingMemorySessions} locks a session on, by the same rule. */
  private static int stripe(MemoryScope session) {
    var key =
        "wm" + (char) 0x1F + session.segmentKey() + (char) 0x1F + session.sessionId().orElseThrow();
    return Math.floorMod(key.hashCode(), 64);
  }
}
