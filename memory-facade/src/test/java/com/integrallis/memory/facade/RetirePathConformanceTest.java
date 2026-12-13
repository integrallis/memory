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

import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.security.SecuredMemoryStore;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.instruction.InvokeInstruction;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.jar.JarFile;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * The guard for #268's class of defect: a path that retires records without the write policy, the
 * trust gate or pins. #268 was compaction calling {@link MemoryStore#invalidate}, which checks none
 * of them, while supersession and a scoped forget checked the policy; the setting meant one thing
 * on one path and another on the next.
 *
 * <p>This test enumerates, from the compiled bytecode of memory-core, memory-security and
 * memory-facade, every call from outside {@code MemoryStore} to one of its retiring methods ({@code
 * invalidate}, {@code supersede}, {@code retireSelected}, {@code retireByCompaction}, {@code
 * applyEvent}, {@code resolve}). Each call site is in {@link #RETIRE_PATHS} with the gate it goes
 * through. A new call site fails the test until someone states its gate; a removed one fails it
 * until its entry is deleted.
 *
 * <p>The gates a machine pass may rely on, and what each covers:
 *
 * <ul>
 *   <li><b>compaction gate</b>: {@code MemoryStore.compactionRefusal} (the write policy under
 *       {@code CONSOLIDATION}, the check supersession and a forget make) before any retirement, and
 *       {@code MemoryStore.retireByCompaction} (the trust gate and the pin) for each one;
 *   <li><b>own derivation</b>: a pass retiring only records it derived itself (a consolidation
 *       tier's summaries, a claim trunk), never a record a person or an agent wrote;
 *   <li><b>lifecycle</b>: expiry by the type's TTL or decay, or the author's own {@code
 *       staleAfter}, which a pin exempts from (#268 item 3 keeps that separate from compaction);
 *   <li><b>caller</b>: a retirement a caller asked for, checked against its principal (and the
 *       write policy where the path is a supersession or a forget) before the call.
 * </ul>
 */
class RetirePathConformanceTest {

  private static final String STORE = "com/integrallis/memory/core/MemoryStore";
  private static final Set<String> RETIRING =
      Set.of(
          "invalidate",
          "supersede",
          "retireSelected",
          "retireByCompaction",
          "retireByCompactionOnce",
          "applyEvent",
          "resolve",
          "retireInFavourOf",
          "supersedeReading",
          "settleSupersession",
          "retireAsCaller");

  private static final Map<String, String> RETIRE_PATHS = retirePaths();

  private static Map<String, String> retirePaths() {
    var paths = new TreeMap<String, String>();
    // Machine passes.
    paths.put(
        "Compaction#deduplicate -> MemoryStore#retireByCompaction",
        "compaction gate: compactionRefusal under CONSOLIDATION first, then the survivor's trust"
            + " and the pin per record (#268)");
    paths.put(
        "Memory#rebuildLegacySummaries -> MemoryStore#retireByCompactionOnce",
        "compaction gate: requireMayConsolidate and compactionRefusal under CONSOLIDATION first,"
            + " then the trust of the summary's sources and the pin per summary (#488)");
    paths.put(
        "Compaction#foldOwner -> MemoryStore#retireByCompaction",
        "compaction gate: compactionRefusal (and the summary's admission check) first, over the"
            + " pass's scope and, folding per owner, the owner's (#574); then the summary's trust"
            + " ceiling and the pin per record (#268)");
    paths.put(
        "Compaction#narrowWideSummaries -> MemoryStore#retireByCompaction",
        "compaction gate: compactionRefusal under CONSOLIDATION before the first wide summary is"
            + " re-derived, then the trust of what it folds and the pin per summary, checked before"
            + " anything is written (#629)");
    paths.put(
        "Consolidation$1#invalidate -> MemoryStore#invalidate",
        "own derivation: the store-backed tier's backend, called only for summaries the tier"
            + " derived (re-derived or every source retired), never for a source");
    paths.put(
        "Consolidation#retireCiting -> MemoryStore#invalidate",
        "own derivation: current tier summaries (sections, arcs, globals) restating a removed"
            + " record, closed after a removal no live tier was told of (#657), never a source");
    paths.put(
        "ClaimTrunk#retire -> MemoryStore#invalidate",
        "own derivation: a trunk the compactor derived, re-derived after a claim it cites was"
            + " removed or superseded (#267)");
    paths.put(
        "LifecycleMaintenance#applyTtl -> MemoryStore#invalidate",
        "lifecycle: the type's TTL, which a pin bypasses where the type says so");
    paths.put(
        "LifecycleMaintenance#retire -> MemoryStore#invalidate",
        "lifecycle: eviction over the type's capacity or decay floor, pinned records exempt");
    paths.put(
        "LifecycleMaintenance#applyStaleness -> MemoryStore#invalidate",
        "lifecycle: the author's own staleAfter date on the record (#58)");
    // Caller-initiated.
    paths.put(
        "SecuredMemoryStore#invalidate -> MemoryStore#invalidate",
        "caller: tenant, read-only attachment, WRITE permission on the record and ownership"
            + " checked against the principal first");
    paths.put(
        "SecuredMemoryStore#supersede -> MemoryStore#supersede",
        "caller: principal-checked here, and the write policy checked inside supersede");
    paths.put(
        "SecuredMemoryStore#applyEvent -> MemoryStore#applyEvent",
        "caller: tenant, read-only attachment, acts-for and agent isolation checked first (#26)");
    paths.put(
        "Memory#lambda$applyEvent$2 -> MemoryStore#applyEvent",
        "caller: every partition and matching claim preflighted through SecuredMemoryStore.previewEvent"
            + " and compared with its preview state under this same store write-lock hold (#461);"
            + " no claim is retired until all checks pass");
    paths.put(
        "Memory#retireAll -> MemoryStore#retireSelected",
        "caller: a forget's apply, after requireMayForget (the write policy) and the preview's"
            + " state hash");
    paths.put(
        "Memory#resolve -> MemoryStore#resolve",
        "caller: a review resolution, after acts-for, the attachment and ownership checks");
    paths.put(
        "ProjectionWriteBack#edit -> MemoryStore#supersede",
        "caller: a file edit, admitted as its write authority through supersede, which checks the"
            + " write policy");
    paths.put(
        "ProjectionWriteBack#retract -> MemoryStore#retireAsCaller",
        "caller: a deleted projection file, conditional on the record's content hash, through"
            + " retireAsCaller: the write policy for the editor's authority (retirementRefusal, as"
            + " supersession and a forget), then the pin and the trust gate against the editor's"
            + " REPORTED trust (compactionKeeps); a refusal is journalled REFUSED (#490)");
    paths.put(
        "SecuredMemoryStore#retireInFavourOf -> MemoryStore#retireInFavourOf",
        "caller and compaction's rule: an accepted dreamed merge, principal-checked here, and"
            + " retireInFavourOf keeps a pinned target or one above the survivor's trust"
            + " (compactionKeeps; DreamMergeKeepsTest, #489 review)");
    paths.put(
        "OkfImport#importOne -> MemoryStore#supersedeReading",
        "caller: an OKF import as IMPORT, through supersedeReading's trust gate and then the write"
            + " policy (OkfImportPropertyTest#importSequencesKeepTheInvariants asserts both refusals,"
            + " OkfImportTest#aWritePolicyThatRefusesImportsStoresNothing the policy)");
    paths.put(
        "OkfImport#supersedeAll -> MemoryStore#supersedeReading",
        "caller: as importOne, the same gated supersedeReading for every prior reading");
    paths.put(
        "OkfImport#importOne -> MemoryStore#settleSupersession",
        "retires nothing: removes the supersession-pending mark once the gated supersession is"
            + " settled, whatever its outcome");
    paths.put(
        "OkfImport#completePending -> MemoryStore#settleSupersession",
        "retires nothing: as importOne, after completing a pending supersession through the gated"
            + " supersedeReading");
    return paths;
  }

  @Test
  void everyRetirePathOutsideTheStoreNamesItsGate() {
    var sites = new TreeMap<String, String>();
    var ungated = new ArrayList<String>();
    for (var name : classNames()) {
      if (name.equals(STORE) || name.startsWith(STORE + "$")) {
        continue;
      }
      var model = parse(name);
      for (var method : model.methods()) {
        method
            .code()
            .ifPresent(
                code -> {
                  var calls = new TreeSet<String>();
                  for (var element : code) {
                    if (element instanceof InvokeInstruction call
                        && call.owner().asInternalName().equals(STORE)) {
                      calls.add(call.name().stringValue());
                    }
                  }
                  // The compaction gate is two calls, and the retirement is only gated when the
                  // policy check happens in the same pass before it.
                  if (calls.contains("retireByCompaction")
                      && !calls.contains("compactionRefusal")) {
                    ungated.add(simple(name) + "#" + method.methodName().stringValue());
                  }
                  for (var element : code) {
                    var callee = retiringCallee(element);
                    if (callee != null) {
                      sites.put(
                          simple(name)
                              + "#"
                              + method.methodName().stringValue()
                              + " -> MemoryStore#"
                              + callee,
                          name);
                    }
                  }
                });
      }
    }
    assertThat(sites).as("retire call sites found").hasSizeGreaterThanOrEqualTo(5);

    var unstated = new ArrayList<String>();
    sites.keySet().stream().filter(site -> !RETIRE_PATHS.containsKey(site)).forEach(unstated::add);
    var stale = new TreeSet<>(RETIRE_PATHS.keySet());
    stale.removeAll(sites.keySet());

    assertThat(unstated)
        .as(
            "calls that retire records outside MemoryStore with no stated gate; route them through"
                + " compactionRefusal + retireByCompaction, or add them with their gate")
        .isEmpty();
    assertThat(stale).as("stated retire paths that no longer exist; delete them").isEmpty();
    assertThat(ungated)
        .as("passes calling retireByCompaction without compactionRefusal (the write policy)")
        .isEmpty();
  }

  /**
   * The retiring {@code MemoryStore} method an instruction calls, directly or as a method reference
   * handed to an invokedynamic ({@code store::invalidate}); null when it calls none.
   */
  private static String retiringCallee(java.lang.classfile.CodeElement element) {
    if (element instanceof InvokeInstruction call
        && call.owner().asInternalName().equals(STORE)
        && RETIRING.contains(call.name().stringValue())) {
      return call.name().stringValue();
    }
    if (element instanceof java.lang.classfile.instruction.InvokeDynamicInstruction indy) {
      for (var argument : indy.bootstrapArgs()) {
        if (argument instanceof java.lang.constant.DirectMethodHandleDesc handle
            && handle.owner().descriptorString().equals("L" + STORE + ";")
            && RETIRING.contains(handle.methodName())) {
          return handle.methodName();
        }
      }
    }
    return null;
  }

  private static String simple(String internalName) {
    return internalName.substring(internalName.lastIndexOf('/') + 1);
  }

  private static java.lang.classfile.ClassModel parse(String internalName) {
    try (var in =
        RetirePathConformanceTest.class
            .getClassLoader()
            .getResourceAsStream(internalName + ".class")) {
      return ClassFile.of().parse(in.readAllBytes());
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Every class of memory-core, memory-security and memory-facade. */
  private static Set<String> classNames() {
    var names = new TreeSet<String>();
    for (var anchor :
        java.util.List.<Class<?>>of(MemoryStore.class, SecuredMemoryStore.class, Memory.class)) {
      try {
        var location = Path.of(anchor.getProtectionDomain().getCodeSource().getLocation().toURI());
        if (Files.isDirectory(location)) {
          try (Stream<Path> files = Files.walk(location)) {
            files
                .filter(p -> p.toString().endsWith(".class"))
                .map(p -> location.relativize(p).toString().replace('\\', '/'))
                .map(p -> p.substring(0, p.length() - ".class".length()))
                .filter(p -> p.startsWith("com/integrallis/memory/"))
                .forEach(names::add);
          }
        } else {
          try (var jar = new JarFile(location.toFile())) {
            jar.stream()
                .map(java.util.jar.JarEntry::getName)
                .filter(n -> n.endsWith(".class") && n.startsWith("com/integrallis/memory/"))
                .map(n -> n.substring(0, n.length() - ".class".length()))
                .forEach(names::add);
          }
        }
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      } catch (URISyntaxException e) {
        throw new IllegalStateException(e);
      }
    }
    return names;
  }
}
