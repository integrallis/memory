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
package com.integrallis.memory.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.instruction.ConstantInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.jar.JarFile;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Every adapter method that writes a record's {@code trust} or {@code verified} gets them from
 * {@code TrustCredentials}, and none copies a record's metadata onto a new version except through
 * {@code EngineProvenance.forNewVersion}, which drops both when the text changes (#515 review).
 * {@code PUT /api/v1/memories} copied the old version's trust and verification onto text the writer
 * chose, through {@code EngineProvenance.withoutReserved}; this reads the bytecode of memory-server
 * and the memory-mcp catalog it serves, so the class of bug cannot return unseen.
 *
 * <p>Per method, from its instructions:
 *
 * <ul>
 *   <li>{@code copies-metadata}: calls {@code EngineProvenance.withoutReserved}, or copies a map
 *       ({@code new HashMap(Map)}, {@code putAll}) while reading {@code MemoryRecord.metadata()}.
 *   <li>{@code sets-trust}: loads the key {@code trust} or {@code trustRaisedBy} and writes a
 *       record ({@code MemoryRecord.create} or {@code withMetadata}) without calling {@code
 *       TrustCredentials.trustFor}.
 *   <li>{@code sets-verified}: loads the key {@code verified} and writes a record. Verifications
 *       are recorded only by {@code Memory.verify} with a credentialed verifier.
 * </ul>
 *
 * <p>A correct finding goes in {@link #ALLOWED} with its reason; a stale entry fails. Limits: a key
 * built at run time, or a write through code outside the adapter, is not seen; the embedded CLI is
 * outside this classpath and has its own copy of the first rule ({@code memory-cli}'s {@code
 * UpdateCarriesNoTrustTest}).
 */
class TrustWritePathConformanceTest {

  private static final String SERVER = "com/integrallis/memory/server/";
  private static final String MCP = "com/integrallis/memory/mcp/";
  private static final String FIXTURE = "com/integrallis/memory/guardfixture/TrustWriteFixture";
  private static final String EVASION = "com/integrallis/memory/guardfixture/EvasionFixture";

  private static final String RECORD = "com/integrallis/memory/api/model/MemoryRecord";
  private static final String PROVENANCE = "com/integrallis/memory/api/provenance/EngineProvenance";
  private static final String CREDENTIALS = "com/integrallis/memory/server/access/TrustCredentials";

  /** Correct findings, keyed {@code rule Class#method}, each with why it is safe. */
  private static final Map<String, String> ALLOWED = Map.of();

  @Test
  void noAdapterWritesTrustOrVerificationsExceptThroughTrustCredentials() {
    var findings = findings(List.of(SERVER, MCP), false);
    var unexplained = new TreeSet<>(findings);
    unexplained.removeAll(ALLOWED.keySet());
    var stale = new TreeSet<>(ALLOWED.keySet());
    stale.removeAll(findings);
    assertThat(unexplained)
        .as(
            "write paths that set or copy trust or verified without TrustCredentials; take trust"
                + " from TrustCredentials.trustFor and copy metadata with"
                + " EngineProvenance.forNewVersion")
        .isEmpty();
    assertThat(stale).as("ALLOWED entries matching no finding; delete them").isEmpty();
  }

  /** The negative control: each shape PUT had, or could have had, is found, at its call site. */
  @Test
  void theShapesThisGuardExistsForAreFound() {
    assertThat(findings(List.of(FIXTURE), true))
        .contains(
            "copies-metadata TrustWriteFixture#copiesThroughWithoutReserved"
                + " -> EngineProvenance#withoutReserved#1",
            "copies-metadata TrustWriteFixture#copiesThroughAHashMap -> MemoryRecord#create#1",
            "sets-trust TrustWriteFixture#setsTrust -> MemoryRecord#withMetadata#1",
            "sets-verified TrustWriteFixture#setsVerified -> MemoryRecord#withMetadata#1");
  }

  /**
   * The shapes the #515 re-review got past the per-method guard (#529): no copy at all, other map
   * copies, a helper on either side of the write, a lambda, a key built at run time, {@code
   * withContent} and the canonical constructor. Each is found at its write; the sanctioned copy is
   * not.
   */
  @Test
  void theReviewersEvasionShapesAreFound() {
    var found = findings(List.of(EVASION), true);
    assertThat(found)
        .contains(
            "copies-metadata EvasionFixture#passesMetadataStraight -> MemoryRecord#create#1",
            "copies-metadata EvasionFixture#copiesWithLinkedHashMap -> MemoryRecord#create#1",
            "copies-metadata EvasionFixture#copiesWithTreeMap -> MemoryRecord#create#1",
            "copies-metadata EvasionFixture#copiesWithConcurrentHashMap -> MemoryRecord#create#1",
            "copies-metadata EvasionFixture#copiesWithMapCopyOf -> MemoryRecord#create#1",
            "copies-metadata EvasionFixture#copiesThroughAHelper -> MemoryRecord#create#1",
            "copies-metadata EvasionFixture#copiesInALambda -> MemoryRecord#create#1",
            "sets-unknown-key EvasionFixture#setsTrustWithBuiltKey -> MemoryRecord#withMetadata#1",
            "copies-metadata EvasionFixture#readsInAHelper -> MemoryRecord#create#1",
            "copies-metadata EvasionFixture#writesInAHelper -> EvasionFixture$Helper#write#1",
            "copies-metadata EvasionFixture#keepsMetadataUnderNewText"
                + " -> MemoryRecord#withContent#1",
            "copies-metadata EvasionFixture#constructsWithOldMetadata -> MemoryRecord#<init>#1");
    assertThat(found)
        .as("the sanctioned copy, EngineProvenance.forNewVersion, is not a finding")
        .noneMatch(f -> f.contains("#copiesThroughForNewVersion"));
  }

  private static Set<String> findings(List<String> prefixes, boolean fixture) {
    var out = new TreeSet<String>();
    for (var name : classNames(prefixes, fixture)) {
      var model = load(name);
      var simple = name.substring(name.lastIndexOf('/') + 1);
      for (var method : model.methods()) {
        var code = method.code();
        if (code.isEmpty()) {
          continue;
        }
        var constants = new HashSet<String>();
        var calls = new HashSet<String>();
        for (var element : code.get()) {
          if (element instanceof ConstantInstruction constant
              && constant.constantValue() instanceof String text) {
            constants.add(text);
          } else if (element instanceof InvokeInstruction call) {
            calls.add(call.owner().asInternalName() + "#" + call.name().stringValue());
          }
        }
        var site = simple + "#" + method.methodName().stringValue();
        var readsMetadata = calls.contains(RECORD + "#metadata");
        var copiesMap =
            calls.contains("java/util/HashMap#<init>") && hasMapConstructor(code.get())
                || calls.contains("java/util/Map#putAll")
                || calls.contains("java/util/HashMap#putAll");
        if (calls.contains(PROVENANCE + "#withoutReserved") || (readsMetadata && copiesMap)) {
          out.add("copies-metadata " + site);
        }
        var writesRecord =
            calls.contains(RECORD + "#create") || calls.contains(RECORD + "#withMetadata");
        var trustKey = constants.contains("trust") || constants.contains("trustRaisedBy");
        if (trustKey && writesRecord && !calls.contains(CREDENTIALS + "#trustFor")) {
          out.add("sets-trust " + site);
        }
        if (constants.contains("verified") && writesRecord) {
          out.add("sets-verified " + site);
        }
      }
    }
    return out;
  }

  /** Whether the method calls {@code new HashMap(Map)}, the copying constructor. */
  private static boolean hasMapConstructor(java.lang.classfile.CodeModel code) {
    for (var element : code) {
      if (element instanceof InvokeInstruction call
          && call.owner().asInternalName().equals("java/util/HashMap")
          && call.name().stringValue().equals("<init>")
          && call.typeSymbol().descriptorString().equals("(Ljava/util/Map;)V")) {
        return true;
      }
    }
    return false;
  }

  private static java.lang.classfile.ClassModel load(String internalName) {
    try (var in =
        TrustWritePathConformanceTest.class
            .getClassLoader()
            .getResourceAsStream(internalName + ".class")) {
      return ClassFile.of().parse(in.readAllBytes());
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static List<String> classNames(List<String> prefixes, boolean fixture) {
    if (fixture) {
      return prefixes;
    }
    var names = new ArrayList<String>();
    for (var anchor :
        List.<Class<?>>of(
            MemoryServerApplication.class, com.integrallis.memory.mcp.MemoryTools.class)) {
      try {
        var location = Path.of(anchor.getProtectionDomain().getCodeSource().getLocation().toURI());
        if (Files.isDirectory(location)) {
          try (Stream<Path> files = Files.walk(location)) {
            files
                .filter(p -> p.toString().endsWith(".class"))
                .map(p -> location.relativize(p).toString().replace('\\', '/'))
                .map(p -> p.substring(0, p.length() - ".class".length()))
                .filter(p -> prefixes.stream().anyMatch(p::startsWith))
                .forEach(names::add);
          }
        } else {
          try (var jar = new JarFile(location.toFile())) {
            jar.stream()
                .map(java.util.jar.JarEntry::getName)
                .filter(n -> n.endsWith(".class"))
                .map(n -> n.substring(0, n.length() - ".class".length()))
                .filter(p -> prefixes.stream().anyMatch(p::startsWith))
                .forEach(names::add);
          }
        }
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      } catch (URISyntaxException e) {
        throw new IllegalStateException(e);
      }
    }
    assertThat(names).as("adapter classes found").hasSizeGreaterThan(50);
    return names;
  }
}
