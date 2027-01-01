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
import java.lang.classfile.ClassModel;
import java.lang.classfile.instruction.InvokeInstruction;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.jar.JarFile;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * The guard for #493's class: a record a caller may read naming, in its metadata, a record the
 * caller may not read. Two tables, both checked against the compiled library:
 *
 * <ul>
 *   <li>every metadata key constant ({@code static final String *KEY}) in memory-api, memory-core,
 *       memory-security and memory-facade is either in {@link SecuredMemoryStore#RECORD_ID_KEYS},
 *       whose ids {@link SecuredMemoryStore#shownTo} drops for a caller that may not read them, or
 *       in {@link #NAMES_NO_RECORD} with why its value names no record;
 *   <li>every public method of {@link SecuredMemoryStore} that hands a caller records ({@code
 *       MemoryRecord}, {@code Optional<MemoryRecord>}, {@code List<MemoryRecord>}) calls {@code
 *       shownTo}, or is in {@link #NOT_A_READ} with why it is not a read.
 * </ul>
 *
 * Every surface (REST, MCP, the CLI, explain and history) reads through those methods, which is
 * what {@code SupersededByRedactionHttpTest}, {@code SupersededByRedactionMcpTest} and {@code
 * SupersededByRedactionCliTest} show from outside. A new key or a new read method fails here until
 * someone classifies it.
 */
class RecordIdKeysConformanceTest {

  /** Metadata keys whose values name no record, with what they hold instead. */
  private static final Map<String, String> NAMES_NO_RECORD = namesNoRecord();

  private static Map<String, String> namesNoRecord() {
    var keys = new TreeMap<String, String>();
    keys.put("aspect", "an identity profile's aspect name");
    keys.put(
        "wm.summarySources",
        "engine-only session data: summary hash and source-turn identities, not record ids");
    keys.put(
        "wm.settledPriorErasures",
        "engine-only settlement data: erasure request ids known when it was written, not record ids"
            + " (#460)");
    keys.put("memory.repeatedAt", "when the repetition counter last counted a repeat (#85)");
    keys.put("memory.repetitions", "how many repeats the repetition counter counted (#85)");
    keys.put("attestation.attester", "who attested a computation");
    keys.put("attestation.computation", "the computation's name");
    keys.put("attestation.executor", "the executor's identity");
    keys.put("attestation.inputs", "the computation's encoded input values, not record ids");
    keys.put("attestation.output", "the computed value");
    keys.put("attestation.parameters", "the computation's encoded parameters");
    keys.put("attestation.runtime", "the runtime that computed it");
    keys.put(
        "assertedBy",
        "who asserted an extracted claim: user, assistant, tool, document or unknown (#269)");
    keys.put("authority", "a write authority");
    keys.put("blockedBy", "task keys (TaskGraph taskId values), not record ids");
    keys.put("blocks", "task keys (TaskGraph taskId values), not record ids");
    keys.put("progress", "a task's progress: open, in-progress or done (#614)");
    keys.put("cardinality", "a claim's cardinality");
    keys.put("churn", "a trunk's churn count");
    keys.put("compactionSummary", "a marker that compaction wrote the summary");
    keys.put("consolidation", "the id of the predicate-consolidation plan that wrote the version");
    keys.put("contract.attester.resource", "a resource name in a computation contract");
    keys.put("contract.computation", "a computation name");
    keys.put("contract.executor.receipt", "an executor's receipt");
    keys.put("contract.executor.resource", "a resource name");
    keys.put("contract.parameters", "encoded parameters");
    keys.put("contract.runtime", "a runtime name");
    keys.put("dreaming:schedule:next-due", "a document key for the dream schedule, an instant");
    keys.put("entities", "entity names a trunk covers");
    keys.put("hasHistory", "a flag");
    keys.put("object", "a claim's object text");
    keys.put("pii", "the kinds of PII found");
    keys.put("piiSensitivity", "a sensitivity change note");
    keys.put("pinned", "a flag");
    keys.put("predicate", "a claim's predicate");
    keys.put("predicateWas", "the predicate before a re-key, text");
    keys.put("predicates", "predicate names a trunk covers");
    keys.put("proposal", "a dreamed proposal's id, read through ProposalReview's own checks");
    keys.put("rationale", "a decision's rationale text");
    keys.put("review", "a review item's id; items are filtered whole (Memory.reviewItems, #83)");
    keys.put("skill", "a skill name");
    keys.put("sessionId", "a session id the REST write path records, not a record id (#282)");
    keys.put("sourceSpan", "character offsets into the source text");
    keys.put("stale_after", "an instant");
    keys.put("status", "an authored or task status");
    keys.put("subject", "a claim's subject");
    keys.put("summaryLevel", "a summary's level");
    keys.put("supersessionPending", "a marker naming the writer (okf-import), not a record");
    keys.put("task", "a task-scope document's kind (working memory, not record metadata)");
    keys.put("task.children", "child task-scope ids (working memory documents, not records)");
    keys.put("task.context", "a task's context text");
    keys.put("task.onUnsettled", "a policy name");
    keys.put("task.outcome", "a task's outcome");
    keys.put("task.parent", "the parent task-scope id (a working memory document, not a record)");
    keys.put("task.reason", "a reason text");
    keys.put("task.settlement", "how a task was settled");
    keys.put("task.staged", "a count of staged notes");
    keys.put("taskId", "a task key, not a record id");
    keys.put("taskRevert", "the id of the task revert that wrote or retired the version");
    keys.put("trigger", "a skill trigger text");
    keys.put("trunkAnchor", "the entity a trunk is anchored on");
    keys.put("trunkMaxClaims", "the claim limit of the rebuild that wrote a trunk, a number");
    keys.put("trust", "a trust level");
    keys.put("trustRaisedBy", "the credential id that raised trust");
    keys.put("validation", "a validation status");
    keys.put("verified", "encoded verifications");
    keys.put("wm.forgottenTurns", "session data: forgotten turn ids, not record ids (#278)");
    keys.put("wm.incarnation", "session data: a session incarnation id, not a record (#278)");
    keys.put(
        "wm.movedProvenance",
        "session data: a moved staged memory's source session, incarnation and turn ids, not a"
            + " record (#531)");
    keys.put("wm.idSequence", "a working memory's id counter (session state, not record metadata)");
    keys.put("wm.retiredThrough", "a working memory sequence number (session state)");
    return keys;
  }

  /** Public methods returning records that are not reads, with why. */
  private static final Map<String, String> NOT_A_READ =
      Map.of(
          "admissible(Lcom/integrallis/memory/api/security/Principal;"
              + "Lcom/integrallis/memory/api/model/MemoryRecord;)"
              + "Lcom/integrallis/memory/api/model/MemoryRecord;",
          "returns the caller's own candidate as admission will store it, for its write",
          "admissibleDerived(Lcom/integrallis/memory/security/SecuredMemoryStore$EngineToken;"
              + "Lcom/integrallis/memory/api/security/Principal;"
              + "Lcom/integrallis/memory/api/model/MemoryRecord;)"
              + "Lcom/integrallis/memory/api/model/MemoryRecord;",
          "returns an engine-derived candidate as admission will store it, for the engine's write");

  private static final String SECURED = "com/integrallis/memory/security/SecuredMemoryStore";
  private static final String RECORD = "Lcom/integrallis/memory/api/model/MemoryRecord;";

  @Test
  void everyMetadataKeyIsClassified() {
    var keys = new TreeMap<String, String>();
    for (var model : classes()) {
      for (var field : model.fields()) {
        var name = field.fieldName().stringValue();
        var flags = field.flags().flagsMask();
        if ((flags & ClassFile.ACC_STATIC) == 0
            || (flags & ClassFile.ACC_FINAL) == 0
            || !field.fieldType().stringValue().equals("Ljava/lang/String;")
            || !(name.equals("KEY") || name.endsWith("_KEY"))) {
          continue;
        }
        field
            .findAttribute(java.lang.classfile.Attributes.constantValue())
            .ifPresent(
                constant ->
                    keys.putIfAbsent(
                        constant.constant().constantValue().toString(),
                        model.thisClass().asInternalName() + "." + name));
      }
    }
    assertThat(keys).as("metadata key constants found").hasSizeGreaterThan(30);
    var unclassified = new TreeMap<String, String>();
    keys.forEach(
        (value, where) -> {
          if (!SecuredMemoryStore.RECORD_ID_KEYS.contains(value)
              && !NAMES_NO_RECORD.containsKey(value)) {
            unclassified.put(value, where);
          }
        });
    assertThat(unclassified)
        .as(
            "metadata keys neither in SecuredMemoryStore.RECORD_ID_KEYS (names records, redacted"
                + " for a caller that may not read them) nor in NAMES_NO_RECORD")
        .isEmpty();
    var stale = new TreeSet<>(NAMES_NO_RECORD.keySet());
    stale.removeAll(keys.keySet());
    assertThat(stale).as("NAMES_NO_RECORD entries naming no key constant").isEmpty();
    assertThat(SecuredMemoryStore.RECORD_ID_KEYS).allMatch(keys::containsKey);
  }

  @Test
  void everyReadOfTheSecuredStoreShowsRecordsAsTheCallerMayReadThem() {
    var model = parse(SECURED);
    var unshown = new TreeSet<String>();
    for (var method : model.methods()) {
      var flags = method.flags().flagsMask();
      if ((flags & ClassFile.ACC_PUBLIC) == 0 || !handsOutRecords(method)) {
        continue;
      }
      var name = method.methodName().stringValue() + method.methodType().stringValue();
      if (NOT_A_READ.containsKey(name)) {
        continue;
      }
      var shows = shows(model, method, new java.util.HashSet<>());
      if (!shows && !method.methodName().stringValue().equals("shownTo")) {
        unshown.add(name);
      }
    }
    assertThat(unshown)
        .as("public SecuredMemoryStore methods handing out records without shownTo")
        .isEmpty();
  }

  /**
   * Whether {@code method} calls {@code shownTo}, itself, in a lambda it creates, or through
   * another method of the secured store it calls (a recall overload delegating to another).
   */
  private static boolean shows(
      ClassModel model, java.lang.classfile.MethodModel method, Set<String> seen) {
    if (!seen.add(method.methodName().stringValue() + method.methodType().stringValue())) {
      return false;
    }
    if (method.code().isEmpty()) {
      return false;
    }
    for (var element : method.code().get()) {
      String name = null;
      String type = null;
      if (element instanceof InvokeInstruction call
          && call.owner().asInternalName().equals(SECURED)) {
        name = call.name().stringValue();
        type = call.type().stringValue();
      } else if (element instanceof java.lang.classfile.instruction.InvokeDynamicInstruction indy) {
        for (var argument : indy.bootstrapArgs()) {
          if (argument instanceof java.lang.constant.DirectMethodHandleDesc handle
              && handle.owner().descriptorString().equals("L" + SECURED + ";")) {
            name = handle.methodName();
            type = handle.lookupDescriptor();
          }
        }
      }
      if (name == null) {
        continue;
      }
      if (name.equals("shownTo")) {
        return true;
      }
      for (var callee : model.methods()) {
        if (callee.methodName().stringValue().equals(name)
            && callee.methodType().stringValue().equals(type)
            && shows(model, callee, seen)) {
          return true;
        }
      }
    }
    return false;
  }

  /** Whether the method returns a record, or an Optional or List of them. */
  private static boolean handsOutRecords(java.lang.classfile.MethodModel method) {
    var descriptor = method.methodType().stringValue();
    var returns = descriptor.substring(descriptor.indexOf(')') + 1);
    if (returns.equals(RECORD)) {
      return true;
    }
    var signature =
        method
            .findAttribute(java.lang.classfile.Attributes.signature())
            .map(s -> s.signature().stringValue())
            .orElse("");
    var generic = signature.isEmpty() ? "" : signature.substring(signature.lastIndexOf(')') + 1);
    return generic.contains(RECORD);
  }

  private static ClassModel parse(String internalName) {
    try (var in =
        RecordIdKeysConformanceTest.class
            .getClassLoader()
            .getResourceAsStream(internalName + ".class")) {
      return ClassFile.of().parse(in.readAllBytes());
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Every class of memory-api, memory-core, memory-security and memory-facade. */
  private static java.util.List<ClassModel> classes() {
    var names = new TreeSet<String>();
    for (var anchor :
        java.util.List.<Class<?>>of(
            com.integrallis.memory.api.model.MemoryRecord.class,
            MemoryStore.class,
            SecuredMemoryStore.class,
            Memory.class)) {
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
    return names.stream().map(RecordIdKeysConformanceTest::parse).toList();
  }
}
