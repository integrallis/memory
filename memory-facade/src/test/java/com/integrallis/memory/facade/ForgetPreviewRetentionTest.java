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

import com.integrallis.memory.api.erasure.ForgetSelector;
import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.provenance.WriteAuthority;
import com.integrallis.memory.api.security.Principal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ForgetPreviewRetentionTest {
  private static final Embedder EMBEDDER =
      new Embedder() {
        public float[] embed(String text) {
          return new float[] {1, 0};
        }

        public int dimension() {
          return 2;
        }
      };

  private static final class Time extends Clock {
    Instant now = Instant.parse("2026-12-01T00:00:00Z");

    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    public Clock withZone(ZoneId zone) {
      return this;
    }

    public Instant instant() {
      return now;
    }
  }

  @Test
  void onlyTheOwnerInThePreviewedSegmentCanDiscardAPreview() {
    var scope = MemoryScope.of("acme", "alice");
    var who = Principal.user("alice", "acme");
    try (var memory = Memory.builder().embedder(EMBEDDER).build()) {
      var previews = new java.util.ArrayList<String>();
      for (int i = 0; i < 128; i++) {
        previews.add(
            memory.forgetPreview(who, scope, ForgetSelector.ofType("semantic")).previewId());
      }
      memory.discardForgetPreview(
          Principal.service("bob", "acme", "alice"), scope, previews.getFirst());
      memory.discardForgetPreview(
          Principal.user("alice", "globex"),
          MemoryScope.of("globex", "alice"),
          previews.getFirst());
      memory.discardForgetPreview(
          Principal.service("alice", "acme", "other"),
          MemoryScope.of("acme", "other"),
          previews.getFirst());
      assertThatThrownBy(() -> memory.forgetPreview(who, scope, ForgetSelector.ofType("semantic")))
          .isInstanceOf(
              com.integrallis.memory.core.PreviewRegistry.CapacityExceededException.class);
      memory.discardForgetPreview(who, scope, previews.getFirst());
      assertThat(memory.forgetPreview(who, scope, ForgetSelector.ofType("semantic")).previewId())
          .isNotIn(previews);
    }
  }

  @Test
  void anExpiredPreviewCannotRetireClaimsButAFreshOneStillCan() {
    var time = new Time();
    var scope = MemoryScope.of("acme", "alice");
    var who = Principal.user("alice", "acme");
    try (var memory =
        Memory.builder()
            .clock(time)
            .embedder(
                new Embedder() {
                  public float[] embed(String text) {
                    return new float[] {1, 0};
                  }

                  public int dimension() {
                    return 2;
                  }
                })
            .build()) {
      memory.remember(
          who,
          MemoryRecord.create(
              "note",
              scope,
              "semantic",
              "Alice likes tea.",
              Map.of("authority", "HUMAN"),
              time.now));
      var old = memory.forgetPreview(who, scope, ForgetSelector.ofType("semantic"));
      time.now = time.now.plus(Duration.ofMinutes(10));
      assertThatThrownBy(
              () ->
                  memory.forgetApply(
                      who, scope, old.previewId(), null, WriteAuthority.HUMAN, "expired"))
          .isInstanceOf(IllegalStateException.class);
      assertThat(memory.engine().get(scope, "note").orElseThrow().validity().isOpenValidity())
          .isTrue();
      var fresh = memory.forgetPreview(who, scope, ForgetSelector.ofType("semantic"));
      memory.forgetApply(who, scope, fresh.previewId(), null, WriteAuthority.HUMAN, "fresh");
      assertThat(memory.engine().get(scope, "note").orElseThrow().validity().isOpenValidity())
          .isFalse();
    }
  }
}
