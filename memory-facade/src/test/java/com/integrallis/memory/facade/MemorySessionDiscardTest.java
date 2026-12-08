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

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.extraction.ExtractedMemory;
import com.integrallis.memory.api.extraction.WorkingMemoryListener;
import com.integrallis.memory.api.extraction.WorkingMemoryListener.Discard;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.model.WorkingMemory;
import com.integrallis.memory.api.security.Principal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #294 through the facade: the session listener a deployment configures hears staged memories
 * dropped unpromoted, a clear and an expiry each journal them, and {@code expireSessions} finds a
 * session nobody reads again.
 */
class MemorySessionDiscardTest {

  private static final MemoryScope JORDAN = MemoryScope.of("acme", "jordan");
  private static final MemoryScope SESSION = JORDAN.withSession("s-1");
  private static final Principal SELF = Principal.user("jordan", "acme");
  private static final Instant T0 = Instant.parse("2026-03-01T00:00:00Z");

  private static final Embedder EMBEDDER =
      new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[4];
          vector[Math.floorMod(text.hashCode(), 4)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 4;
        }
      };

  private final MovableClock clock = new MovableClock(T0);
  private final List<Discard> heard = Collections.synchronizedList(new ArrayList<>());
  private final List<AdmissionJournal.Entry> lines =
      Collections.synchronizedList(new ArrayList<>());
  private Memory memory;

  @BeforeEach
  void setUp() {
    memory =
        Memory.builder()
            .embedder(EMBEDDER)
            .clock(clock)
            .sessionListener(
                new WorkingMemoryListener() {
                  @Override
                  public void stagedDiscarded(
                      MemoryScope session, Discard reason, List<MemoryRecord> discarded) {
                    heard.add(reason);
                  }
                })
            .build();
    memory.engine().admissionJournal(AdmissionJournal.inMemory(lines));
  }

  @AfterEach
  void tearDown() {
    memory.close();
  }

  /** Two turns, each staged as one candidate. */
  private void stageTwo() {
    memory.append(
        SessionOwner.of(SESSION),
        SESSION,
        MemoryMessage.user("I moved to Lisbon.", clock.instant()));
    memory.append(
        SessionOwner.of(SESSION),
        SESSION,
        MemoryMessage.user("I build with Gradle.", clock.instant()));
    var staged =
        memory.extract(
            SESSION,
            (messages, now) ->
                messages.stream()
                    .map(message -> ExtractedMemory.semantic("User said: " + message.content()))
                    .toList());
    assertThat(staged).hasSize(2);
  }

  private long retiredLines() {
    return lines.stream().filter(l -> l.outcome() == AdmissionJournal.Outcome.RETIRED).count();
  }

  @Test
  void aClearedSessionJournalsItsStagedMemoriesAndTellsTheConfiguredListener() {
    stageTwo();

    memory.clearSession(SELF, SESSION);

    assertThat(retiredLines()).isEqualTo(2);
    assertThat(heard).containsExactly(Discard.CLEARED);
    assertThat(memory.sessionDiscards().stagedCleared()).isEqualTo(2);
    assertThat(memory.recall(SELF, JORDAN, "Lisbon", 5)).isEmpty();
  }

  @Test
  void anAbandonedSessionIsFoundByExpireSessions() {
    stageTwo();
    clock.advance(WorkingMemory.DEFAULT_TTL.plus(Duration.ofSeconds(1)));

    var sweep = memory.expireSessions(SELF, JORDAN);

    assertThat(sweep.sessions()).isEqualTo(1);
    assertThat(sweep.staged()).isEqualTo(2);
    assertThat(retiredLines()).isEqualTo(2);
    assertThat(heard).containsExactly(Discard.EXPIRED);
    assertThat(memory.sessionDiscards().stagedExpired()).isEqualTo(2);
    assertThat(memory.session(SESSION)).isEmpty();
  }

  @Test
  void anExpiredSessionReadThroughTheFacadeIsReportedOnce() {
    stageTwo();
    clock.advance(WorkingMemory.DEFAULT_TTL.plus(Duration.ofSeconds(1)));

    assertThat(memory.session(SELF, SESSION)).isEmpty();
    memory.clearSession(SELF, SESSION);
    assertThat(memory.expireSessions().sessions()).isZero();

    assertThat(retiredLines()).isEqualTo(2);
    assertThat(heard).containsExactly(Discard.EXPIRED);
  }

  private static final class MovableClock extends Clock {
    private Instant now;

    MovableClock(Instant now) {
      this.now = now;
    }

    void advance(Duration by) {
      now = now.plus(by);
    }

    @Override
    public Instant instant() {
      return now;
    }

    @Override
    public ZoneOffset getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }
  }
}
