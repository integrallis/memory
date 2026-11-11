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
package com.integrallis.memory.core.okf;

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.WritePolicies;
import com.integrallis.memory.api.admission.WritePolicy;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.provenance.Verification;
import com.integrallis.memory.core.MemoryStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #367 review round 5: a randomized guard over sequences of imports of one concept, so the class of
 * defect each review round found (a rule that holds on the path a probe exercised and breaks on the
 * next one) is searched for rather than waited for.
 *
 * <p>Each case is a seeded {@link Random}; a failure names its seed and step, and {@link #replay}
 * re-runs one seed. Each case is two to six imports of the concept {@code me}, varying its body,
 * title, {@code generated.at} (earlier, later, absent; offset spellings), {@code verified} entries
 * (before and after), an unknown key with an odd name or value, CRLF line endings, the write policy
 * (IMPORT may or may not supersede), and, between imports, a trust raise, an invalidation, or an
 * injected write failure. After every step:
 *
 * <ol>
 *   <li>a carried verification records the fingerprint of the reading it sits on, never vouches for
 *       two contents, and, first carried onto content no earlier reading held, is not older than
 *       that content's {@code generated.at} (rule (c));
 *   <li>at most one reading is current, unless a gate refusal was reported or the step failed; a
 *       reading a gate left current is never retired by a later import (rights never grow here);
 *   <li>exporting the scope and importing it into a fresh store gives back the current readings'
 *       content and {@code okf.*} metadata (aside from {@code okf.path});
 *   <li>no exception escapes a bundle import, and the concept gets one item with an outcome.
 * </ol>
 */
class OkfImportPropertyTest {

  /** Cases run in CI. Seeds are {@code FIRST_SEED} to {@code FIRST_SEED + CASES - 1}. */
  static final int CASES = 2_000;

  static final long FIRST_SEED = 0x367_0000L;

  static final Instant BASE = Instant.parse("2026-11-10T00:00:00Z");

  static final List<String> BODIES =
      List.of("Ana works in Lisbon.", "Ana works in Porto.", "Ana works in Faro.");

  static final List<Instant> GENERATED =
      List.of(
          Instant.parse("2026-06-10T08:00:00Z"),
          Instant.parse("2026-06-20T12:30:00Z"),
          Instant.parse("2026-07-20T18:45:00Z"));

  static final List<String[]> CHECKS =
      List.of(
          new String[] {"human:ana", "2026-06-15T09:00:00Z"},
          new String[] {"human:bob", "2026-06-25T10:15:00Z"},
          new String[] {"human:cy", "2026-08-01T07:00:00Z"});

  static final List<String> KEY_NAMES =
      List.of("owner", "\"owner team\"", "$schema", "x/y", "\"a:b\"", "descripci\u00f3n", "\"#h\"");

  static final List<String> KEY_VALUES =
      List.of(
          "plain",
          "\"quoted text\"",
          "\"C:\\\\new\\\\table\"",
          "\"line one\\nline two\"",
          "[a, b]",
          "{k: v}",
          "'single'",
          "yes",
          "\"\\uZZZZ\"",
          "\"\"");

  @TempDir Path dir;

  @Test
  void importSequencesKeepTheInvariants() throws IOException {
    for (var c = 0; c < Integer.getInteger("okf.property.cases", CASES); c++) {
      replay(FIRST_SEED + c);
    }
  }

  @Test
  void repairHistoryDoesNotMisclassifyTheNewCurrentReading() throws IOException {
    for (long seed : new long[] {57085341L, 57086281L, 57086552L}) {
      replay(seed);
    }
  }

  /** One case. */
  void replay(long seed) throws IOException {
    var random = new Random(seed);
    var documents = new OkfReimportTest.FailingDocuments();
    var log = new ArrayList<String>();
    try (var store = OkfReimportTest.storeOn(documents)) {
      var deny = random.nextInt(4) == 0;
      if (deny) {
        store.writePolicies(WritePolicies.of(WritePolicy.of("ALL", "HUMAN"), Map.of()));
      }
      log.add("seed " + seed + (deny ? ", IMPORT may not supersede" : ""));
      var protectedIds = new HashSet<String>();
      var gateKept = new HashSet<String>();
      var allowed = new HashSet<String>();
      var observed = new HashMap<String, String>();
      var steps = 2 + random.nextInt(5);
      for (var step = 0; step < steps; step++) {
        var now = BASE.plusSeconds(86_400L * step + 3_600L);
        // Between imports: a trust raise, an invalidation, or a write failure to come.
        var current = current(store);
        var action = random.nextInt(10);
        if (action == 0 && !current.isEmpty()) {
          var target = current.get(random.nextInt(current.size()));
          store.verify(
              OkfReimportTest.SCOPE,
              target.id(),
              Verification.by("human:boss", now, Trust.AUTHORITATIVE));
          log.add("trust raised on " + target.id());
        } else if (action == 1 && !current.isEmpty()) {
          var target = current.get(random.nextInt(current.size()));
          store.invalidate(
              OkfReimportTest.SCOPE, target.id(), target.validity().validFrom().plusSeconds(60));
          protectedIds.remove(target.id());
          log.add("invalidated " + target.id());
        } else if (action == 2) {
          documents.failAt = documents.puts + 1 + random.nextInt(6);
          log.add("write " + (documents.failAt - documents.puts) + " of the next import fails");
        }

        var generated = random.nextInt(4) == 0 ? null : GENERATED.get(random.nextInt(3));
        var checks = new ArrayList<String[]>();
        for (var check : CHECKS) {
          if (random.nextInt(3) == 0) {
            checks.add(check);
          }
        }
        var text = bundleText(random, generated, checks);
        var bundle = dir.resolve("s" + seed + "-" + step);
        Files.createDirectories(bundle);
        Files.writeString(bundle.resolve("me.md"), text);
        log.add("step " + step + ":\n" + text);

        var before = new HashSet<String>();
        store
            .history(OkfReimportTest.SCOPE, "okf:me", OkfImport.PREDICATE)
            .forEach(r -> before.add(OkfImport.fingerprint(r)));
        var concept = OkfBundle.load(bundle).concepts().get("me");
        var stepFingerprint =
            OkfImport.fingerprint(OkfImport.map(concept, OkfReimportTest.SCOPE, now).record());

        // (iv) No exception escapes; the concept gets one item with an outcome.
        OkfImport.Report report;
        try {
          report =
              OkfImport.importBundle(
                  store,
                  OkfReimportTest.SCOPE,
                  bundle,
                  OkfReimportTest.EMBEDDER,
                  AdmissionSettings.defaults(),
                  now);
        } catch (RuntimeException e) {
          throw failure(log, "(iv) the import threw " + e, e);
        }
        documents.failAt = -1;
        if (report.items().size() != 1 || report.items().getFirst().outcome() == null) {
          throw failure(log, "(iv) items " + report.items(), null);
        }
        var item = report.items().getFirst();
        log.add("  -> " + item);
        var failed = item.outcome() == OkfImport.Outcome.FAILED;
        current = current(store);
        log.add(
            "  current: "
                + current.stream()
                    .map(
                        r ->
                            r.id()
                                + (r.metadata().containsKey(MemoryStore.SUPERSESSION_PENDING_KEY)
                                    ? " (pending)"
                                    : ""))
                    .toList()
                + " all: "
                + store.records(OkfReimportTest.SCOPE).stream()
                    .map(
                        r ->
                            r.id()
                                + (r.validity().isOpenValidity() ? "" : " closed")
                                + (r.validity().isCurrentRecord() ? "" : " expired")
                                + " "
                                + r.metadata().get("subject"))
                    .toList());

        // (ii) One current reading, unless a gate refused; a gate-protected reading stays.
        var refused =
            item.detail().contains("SupersessionDenied")
                || item.detail().contains("ContradictsUntrusted");
        if (refused && !failed) {
          // The readings a gate kept are the ones the refusal names.
          var named =
              java.util.regex.Pattern.compile("may not (?:supersede|retire) ([^\\s;]+)")
                  .matcher(item.detail());
          while (named.find()) {
            protectedIds.add(named.group(1));
          }
          // The refused reading itself is current because of the same refusal, though no gate
          // protects it from a later import that may retire it.
          gateKept.add(item.recordId());
          // So is a reading a repair tried to finish and a gate refused ("repaired: <id> ...").
          var repairedRefused =
              java.util.regex.Pattern.compile(
                      "([^\\s;,:]+--[0-9a-f]{12}) (?:SupersessionDenied|ContradictsUntrusted)")
                  .matcher(item.detail());
          while (repairedRefused.find()) {
            gateKept.add(repairedRefused.group(1));
          }
        }
        // Every current reading but the one this import stored or kept (or, when the new reading
        // arrived late and became history, the one that bounds it) is one a gate kept.
        // The readings that may be current now: the one this import stored or kept, the one that
        // bounds it when it arrived late as history, and, when the import wrote no new current
        // reading (a duplicate of history, a refusal, a skip), whatever was allowed before.
        var kept = new HashSet<String>();
        var currentIds = new HashSet<String>();
        current.forEach(r -> currentIds.add(r.id()));
        var bounding =
            java.util.regex.Pattern.compile("bounded by ([^\\s;,]+)").matcher(item.detail());

        while (bounding.find()) {
          kept.add(bounding.group(1));
        }
        if (!currentIds.contains(item.recordId())) {
          kept.addAll(allowed);
        } else {
          kept.add(item.recordId());
        }
        if (!failed) {
          for (var r : current) {
            if (!kept.contains(r.id())
                && !protectedIds.contains(r.id())
                && !gateKept.contains(r.id())) {
              throw failure(
                  log,
                  "(ii) "
                      + r.id()
                      + " is current beside "
                      + item.recordId()
                      + " and no gate kept it",
                  null);
            }
          }
        }
        // After a failed step, an orphan of the failed write (marked pending) is not allowed: the
        // next import must finish it (close it, bound it, or have a gate refuse it by name).
        allowed.clear();
        for (var r : current) {
          if (!r.metadata().containsKey(MemoryStore.SUPERSESSION_PENDING_KEY)) {
            allowed.add(r.id());
          }
        }
        for (var id : protectedIds) {
          var found = store.get(OkfReimportTest.SCOPE, id);
          if (found.isEmpty()) {
            throw failure(log, "(ii) " + id + ", left current by a gate, is gone", null);
          }
          var r = found.get();
          if (!r.validity().isOpenValidity()) {
            throw failure(
                log, "(ii) " + id + ", left current by a gate, was retired by an import", null);
          }
        }

        // (i) Each carried verification vouches for exactly the content it sits on.
        for (var r : store.history(OkfReimportTest.SCOPE, "okf:me", OkfImport.PREDICATE)) {
          var fingerprint = OkfImport.fingerprint(r);
          for (var v : Verification.allOf(r.metadata())) {
            var note = v.note().orElse("");
            if (!note.startsWith(OkfImport.VERIFIED_CONTENT)) {
              continue;
            }
            var vouched = note.substring(OkfImport.VERIFIED_CONTENT.length());
            if (!vouched.equals(fingerprint)) {
              throw failure(log, "(i) " + v + " on " + r.id() + " notes other content", null);
            }
            var key = v.by() + "|" + v.at();
            var first = observed.putIfAbsent(key, fingerprint);
            if (first != null && !first.equals(fingerprint)) {
              throw failure(log, "(i) " + key + " vouches for two contents", null);
            }
            var changed = !before.isEmpty() && !before.contains(fingerprint);
            if (first == null
                && changed
                && fingerprint.equals(stepFingerprint)
                && generated != null
                && v.at().isBefore(generated)) {
              throw failure(log, "(i) " + key + " older than changed content was carried", null);
            }
          }
        }

        // (iii) Export, then import into a fresh store: the same current content and okf.* keys.
        assertRoundTrip(store, current, log, seed, step);
      }
    }
  }

  private String bundleText(Random random, Instant generated, List<String[]> checks) {
    var fm = new StringBuilder("type: identity\n");
    if (random.nextBoolean()) {
      fm.append("title: ").append(random.nextBoolean() ? "A" : "B").append('\n');
    }
    if (generated != null) {
      fm.append("generated: { by: agent:x, at: ").append(spell(random, generated)).append(" }\n");
    }
    if (!checks.isEmpty()) {
      fm.append("verified:\n");
      for (var check : checks) {
        fm.append("  - { by: ")
            .append(check[0])
            .append(", at: ")
            .append(spell(random, Instant.parse(check[1])))
            .append(" }\n");
      }
    }
    if (random.nextBoolean()) {
      fm.append(KEY_NAMES.get(random.nextInt(KEY_NAMES.size())))
          .append(": ")
          .append(KEY_VALUES.get(random.nextInt(KEY_VALUES.size())))
          .append('\n');
    }
    var text = "---\n" + fm + "---\n" + BODIES.get(random.nextInt(BODIES.size())) + "\n";
    return random.nextInt(4) == 0 ? text.replace("\n", "\r\n") : text;
  }

  /** One instant in one of the spellings Iso8601 reads. */
  private static String spell(Random random, Instant instant) {
    return switch (random.nextInt(4)) {
      case 0 -> instant.toString();
      case 1 ->
          DateTimeFormatter.ISO_OFFSET_DATE_TIME
              .format(instant.atOffset(ZoneOffset.UTC))
              .replace("Z", "+00:00");
      case 2 ->
          DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(
              instant.atOffset(ZoneOffset.ofHoursMinutes(5, 30)));
      default ->
          DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmssxx")
              .format(instant.atOffset(ZoneOffset.ofHours(-7)));
    };
  }

  private void assertRoundTrip(
      MemoryStore store, List<MemoryRecord> current, List<String> log, long seed, int step)
      throws IOException {
    var out = dir.resolve("export-" + seed + "-" + step);
    OkfExport.exportScope(store, OkfReimportTest.SCOPE, out);
    try (var fresh = OkfReimportTest.store()) {
      OkfImport.importBundle(
          fresh,
          OkfReimportTest.SCOPE,
          out,
          OkfReimportTest.EMBEDDER,
          AdmissionSettings.defaults(),
          BASE);
      var back =
          fresh.records(OkfReimportTest.SCOPE).stream()
              .filter(r -> r.validity().isOpenValidity() && r.validity().isCurrentRecord())
              .filter(r -> !r.metadata().getOrDefault("okf.path", "").startsWith("history/"))
              .map(OkfImportPropertyTest::said)
              .sorted()
              .toList();
      var expected = current.stream().map(OkfImportPropertyTest::said).sorted().toList();
      if (!back.equals(expected)) {
        throw failure(log, "(iii) export then import gave\n" + back + "\nfor\n" + expected, null);
      }
    } finally {
      try (Stream<Path> walk = Files.walk(out)) {
        walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
      }
    }
  }

  /** A reading's content and okf.* metadata, without okf.path. */
  private static String said(MemoryRecord r) {
    var keys = new TreeMap<String, String>();
    r.metadata()
        .forEach(
            (k, v) -> {
              if (k.startsWith("okf.") && !k.equals("okf.path")) {
                keys.put(k, v);
              }
            });
    return r.content() + " " + keys;
  }

  private static List<MemoryRecord> current(MemoryStore store) {
    return OkfReimportTest.current(store);
  }

  private static AssertionError failure(List<String> log, String message, Throwable cause) {
    var error =
        new AssertionError(
            message
                + "\n--- replay with replay("
                + log.getFirst().split(",")[0].substring(5)
                + "L) ---\n"
                + String.join("\n", log));
    if (cause != null) {
      error.initCause(cause);
    }
    return error;
  }
}
