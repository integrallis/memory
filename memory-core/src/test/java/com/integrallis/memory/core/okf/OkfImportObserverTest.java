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

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.admission.AdmissionDecision;
import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.admission.MemoryGovernor;
import com.integrallis.memory.api.admission.WritePolicies;
import com.integrallis.memory.api.admission.WritePolicy;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.core.MemoryStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Import observers see committed decisions outside the store lock, including refused corrections.
 */
class OkfImportObserverTest {
  @TempDir Path dir;

  private OkfImport.Report importWith(MemoryStore store, Path bundle, MemoryGovernor governor) {
    return OkfImport.importBundle(
        store,
        OkfReimportTest.SCOPE,
        bundle,
        OkfReimportTest.EMBEDDER,
        AdmissionSettings.defaults(),
        OkfReimportTest.LATER,
        new OkfImport.Access(
            record -> record, OkfImport.Access.UNCHECKED.view(), Trust.REPORTED, governor));
  }

  @Test
  void observerCanTakeTheStoreLockOnAnotherThreadAndUnchangedImportsDoNotOfferAgain()
      throws Exception {
    var bundle =
        OkfReimportTest.write(
            dir.resolve("first"), "type: Note\ntitle: Release\n", "Friday release.");
    var decisions = new ArrayList<AdmissionDecision>();
    try (var store = OkfReimportTest.store()) {
      MemoryGovernor observer =
          decision -> {
            try {
              var read =
                  CompletableFuture.supplyAsync(
                      () ->
                          store.atomically(
                              OkfReimportTest.SCOPE,
                              snapshot ->
                                  store
                                      .get(OkfReimportTest.SCOPE, decision.candidate().id())
                                      .orElseThrow()));
              assertThat(read.get(5, TimeUnit.SECONDS).id()).isEqualTo(decision.candidate().id());
              decisions.add(decision);
            } catch (Exception failure) {
              throw new AssertionError(
                  "observer must run after the import releases the store lock", failure);
            }
          };
      assertThat(importWith(store, bundle, observer).items().getFirst().outcome())
          .isEqualTo(OkfImport.Outcome.ADMITTED);
      assertThat(decisions).hasSize(1).allMatch(d -> d instanceof AdmissionDecision.Admitted);
      decisions.clear();
      assertThat(importWith(store, bundle, observer).items().getFirst().outcome())
          .isEqualTo(OkfImport.Outcome.DUPLICATE);
      assertThat(decisions).isEmpty();
    }
  }

  @Test
  void settlingAnOrphanWithNoRemainingIncumbentOffersTheRecoveredReading() throws Exception {
    var bundle =
        OkfReimportTest.write(
            dir.resolve("orphan"), "type: Note\ntitle: Release\n", "Friday release.");
    var decisions = new ArrayList<AdmissionDecision>();
    try (var reference = OkfReimportTest.store();
        var store = OkfReimportTest.store()) {
      var id = importWith(reference, bundle, decision -> {}).items().getFirst().recordId();
      var record = reference.get(OkfReimportTest.SCOPE, id).orElseThrow();
      store.admitForSupersession(
          record,
          OkfReimportTest.EMBEDDER.embed(record.content()),
          AdmissionSettings.defaults(),
          OkfReimportTest.LATER,
          store.erasureEpoch(OkfReimportTest.SCOPE),
          OkfImport.Access.UNCHECKED.view());
      assertThat(store.get(OkfReimportTest.SCOPE, id).orElseThrow().metadata())
          .containsKey(MemoryStore.SUPERSESSION_PENDING_KEY);

      importWith(store, bundle, decisions::add);

      assertThat(store.get(OkfReimportTest.SCOPE, id).orElseThrow().metadata())
          .doesNotContainKey(MemoryStore.SUPERSESSION_PENDING_KEY);
      assertThat(decisions).singleElement().isInstanceOf(AdmissionDecision.Admitted.class);
      assertThat(decisions.getFirst().candidate().id()).isEqualTo(id);
    }
  }

  @Test
  void refusedSupersessionIsNeverReportedAsAnAdmittedReplacement() throws Exception {
    var first =
        OkfReimportTest.write(
            dir.resolve("first"), "type: Note\ntitle: Release\n", "Friday release.");
    var changed =
        OkfReimportTest.write(
            dir.resolve("changed"), "type: Note\ntitle: Release\n", "Monday release.");
    var decisions = new ArrayList<AdmissionDecision>();
    try (var store = OkfReimportTest.store()) {
      store.writePolicies(WritePolicies.of(WritePolicy.of("ALL", "HUMAN"), Map.of()));
      var original = importWith(store, first, decisions::add).items().getFirst().recordId();
      decisions.clear();
      importWith(store, changed, decisions::add);
      assertThat(decisions)
          .isNotEmpty()
          .allMatch(d -> d instanceof AdmissionDecision.SupersessionDenied);
      assertThat(
              store.get(OkfReimportTest.SCOPE, original).orElseThrow().validity().isOpenValidity())
          .isTrue();
    }
  }

  @Test
  void aBrokenObserverDoesNotTurnCommittedConceptsIntoFailuresOrStopTheBundle() throws Exception {
    var bundle = Files.createDirectory(dir.resolve("bundle"));
    Files.writeString(bundle.resolve("alpha.md"), "---\ntype: Note\n---\nFriday release.\n");
    Files.writeString(bundle.resolve("beta.md"), "---\ntype: Note\n---\nMonday workshop.\n");
    var observed = new ArrayList<String>();
    try (var store = OkfReimportTest.store()) {
      var report =
          importWith(
              store,
              bundle,
              decision -> {
                observed.add(decision.candidate().id());
                throw new IllegalStateException("injected observer failure");
              });
      assertThat(report.items())
          .hasSize(2)
          .allMatch(i -> i.outcome() == OkfImport.Outcome.ADMITTED);
      assertThat(observed).hasSize(2);
      for (var id : observed) {
        assertThat(store.get(OkfReimportTest.SCOPE, id)).isPresent();
      }
    }
  }
}
