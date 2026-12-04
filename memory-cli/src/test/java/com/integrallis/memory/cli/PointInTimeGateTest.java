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
package com.integrallis.memory.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.facade.Memory;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #128 C1 gate, first half: point-in-time recall and get agree with {@code TemporalValidity} on a
 * fixture with backdated, superseded and retracted facts. The expected answer for every instant is
 * computed from the records themselves, read back through the facade, with the library's own {@code
 * isValidAt} and {@code wasKnownAt}; the command line must return exactly that set.
 */
class PointInTimeGateTest {

  @TempDir Path home;

  private CliRun memory(String... args) {
    var all = new ArrayList<>(List.of("--store", home.resolve("store").toString()));
    all.addAll(List.of(args));
    return CliRun.in(home, all.toArray(String[]::new));
  }

  private String id(CliRun run) {
    assertThat(run.exit()).as(run.err()).isZero();
    return run.json().get("memory").get("id").asString();
  }

  private static Instant mark() throws InterruptedException {
    Thread.sleep(3);
    var at = Instant.now();
    Thread.sleep(3);
    return at;
  }

  @Test
  void pointInTimeReadsAgreeWithTemporalValidity() throws Exception {
    var marks = new ArrayList<Instant>();
    marks.add(mark());
    // Backdated: true since 2020, recorded now.
    id(memory("remember", "The office is in Leeds.", "--valid-from", "2020-01-01", "-o", "json"));
    marks.add(mark());
    // Backdated, later: a second fact that became true in 2022.
    id(memory("remember", "The office has a cafe.", "--valid-from", "2022-06-01", "-o", "json"));
    marks.add(mark());
    // Retracted.
    var retracted = id(memory("remember", "The office closes on Fridays.", "-o", "json"));
    marks.add(mark());
    assertThat(memory("retract", retracted).exit()).isZero();
    marks.add(mark());
    // Superseded.
    var edited = id(memory("remember", "The office manager is Sam.", "-o", "json"));
    marks.add(mark());
    var replacement =
        memory("update", edited, "--text", "The office manager is Alex.", "-o", "json");
    assertThat(replacement.exit()).isZero();
    marks.add(mark());

    List<MemoryRecord> records;
    try (var direct =
        Memory.builder()
            .embedder(new CliRun.BagOfWords())
            .persistentIn(home.resolve("store"))
            .build()) {
      records =
          direct.since(
              Principal.user("jordan", "default"),
              MemoryScope.of("default", "jordan"),
              Instant.MIN);
    }
    assertThat(records).hasSize(5);

    var instants = new ArrayList<Instant>();
    instants.add(Instant.parse("2019-01-01T00:00:00Z"));
    instants.add(Instant.parse("2021-01-01T00:00:00Z"));
    instants.add(Instant.parse("2023-01-01T00:00:00Z"));
    instants.addAll(marks);
    var checked = 0;
    for (var asOf : instants) {
      // Valid time alone.
      assertThat(recalled("--as-of", asOf.toString()))
          .as("recall --as-of " + asOf)
          .isEqualTo(expected(records, asOf, Optional.empty()));
      // Transaction time alone, which also sets the valid time.
      assertThat(recalled("--known-at", asOf.toString()))
          .as("recall --known-at " + asOf)
          .isEqualTo(expected(records, asOf, Optional.of(asOf)));
      for (var knownAt : marks) {
        assertThat(recalled("--as-of", asOf.toString(), "--known-at", knownAt.toString()))
            .as("recall --as-of " + asOf + " --known-at " + knownAt)
            .isEqualTo(expected(records, asOf, Optional.of(knownAt)));
        checked++;
      }
      // get --as-of, from every version's id, names the version that held then, or exits 6.
      for (var record : records) {
        var run = memory("get", record.id(), "--as-of", asOf.toString(), "-o", "json");
        var holding =
            records.stream()
                .filter(r -> lineageOf(records, record.id()).contains(r.id()))
                .filter(r -> r.validity().isValidAt(asOf))
                .map(MemoryRecord::id)
                .toList();
        if (holding.isEmpty()) {
          assertThat(run.exit()).as("get " + record.id() + " --as-of " + asOf).isEqualTo(6);
        } else {
          assertThat(run.exit()).as(run.err()).isZero();
          assertThat(holding).contains(run.json().get("id").asString());
        }
      }
    }
    assertThat(checked).isEqualTo(instants.size() * marks.size());

    // Hand-built, independent of the oracle's formula (#293 re-review): after the retraction, the
    // retracted fact still held as the store knew it before the retraction, and not as it knows
    // it after.
    var afterRetraction = marks.get(4);
    var beforeRetraction = marks.get(3);
    assertThat(
            recalled(
                "--as-of", afterRetraction.toString(), "--known-at", beforeRetraction.toString()))
        .as("as known before the retraction, the fact still held")
        .contains(retracted);
    assertThat(
            recalled(
                "--as-of", afterRetraction.toString(), "--known-at", afterRetraction.toString()))
        .as("as known after the retraction, it did not")
        .doesNotContain(retracted);
  }

  private TreeSet<String> recalled(String... options) {
    var args = new ArrayList<>(List.of("recall", "office", "-k", "50", "-o", "json"));
    args.addAll(List.of(options));
    var run = memory(args.toArray(String[]::new));
    assertThat(run.exit()).as(run.err()).isZero();
    var ids = new TreeSet<String>();
    run.json().get("items").forEach(item -> ids.add(item.get("id").asString()));
    return ids;
  }

  /** What TemporalValidity says held at {@code asOf}, as known at {@code knownAt} if given. */
  private static TreeSet<String> expected(
      List<MemoryRecord> records, Instant asOf, Optional<Instant> knownAt) {
    var ids = new TreeSet<String>();
    for (var record : records) {
      // With a known-time, validity is read as known then: a claim recorded later does not count
      // (#293 re-review; the oracle used to count it, which is the defect recall had).
      if (knownAt
          .map(k -> record.validity().wasKnownAt(k) && record.validity().isValidAt(asOf, k))
          .orElseGet(() -> record.validity().isValidAt(asOf))) {
        ids.add(record.id());
      }
    }
    return ids;
  }

  /** The ids linked to {@code id} by supersession, either way. */
  private static List<String> lineageOf(List<MemoryRecord> records, String id) {
    var lineage = new TreeSet<String>();
    lineage.add(id);
    var grew = true;
    while (grew) {
      grew = false;
      for (var record : records) {
        var next = record.metadata().get("supersededBy");
        if (next != null
            && (lineage.contains(record.id()) || lineage.contains(next))
            && (lineage.add(record.id()) | lineage.add(next))) {
          grew = true;
        }
      }
    }
    return List.copyOf(lineage);
  }
}
