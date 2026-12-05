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
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.jar.JarFile;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Every adapter method that writes a record's {@code trust} or {@code verified} gets them from
 * {@code TrustCredentials}, and none carries a record's metadata onto a new version except through
 * {@code EngineProvenance.forNewVersion}, which drops both when the text changes (#515 review).
 * {@code PUT /api/v1/memories} copied the old version's trust and verification onto text the writer
 * chose, through {@code EngineProvenance.withoutReserved}; this reads the bytecode of memory-server
 * and the memory-mcp catalog it serves, so the class of bug cannot return unseen.
 *
 * <p>The analysis is {@link MetadataFlow} (#529): it follows the value {@code
 * MemoryRecord#metadata} returns through locals, map copies of every kind, lambdas and helpers, to
 * the argument of each write. Findings, one per write site ({@code rule Class#method -> Callee#n}):
 *
 * <ul>
 *   <li>{@code copies-metadata}: a {@code MemoryRecord.create}, canonical constructor or {@code
 *       withMetadata} given a value that came from a record's metadata, or a helper that writes
 *       given one; any {@code withContent} (it keeps the metadata under new text); any {@code
 *       EngineProvenance.withoutReserved}.
 *   <li>{@code sets-unknown-key}: a {@code withMetadata} whose key is not a constant string, so the
 *       guard cannot tell whether it is {@code trust}.
 *   <li>{@code sets-trust}: a method that loads the key {@code trust} or {@code trustRaisedBy}, or
 *       calls adapter code that does, and writes a record, without reaching {@code
 *       TrustCredentials.trustFor}.
 *   <li>{@code sets-verified}: the same for {@code verified}. Verifications are recorded only by
 *       {@code Memory.verify} with a credentialed verifier.
 * </ul>
 *
 * <p>A correct finding goes in {@link #ALLOWED}, keyed by its write site, with its reason; a stale
 * entry fails. {@link MetadataFlow} lists what the analysis does not see. The embedded CLI is
 * outside this classpath and has its own copy of the first rule ({@code memory-cli}'s {@code
 * UpdateCarriesNoTrustTest}).
 */
class TrustWritePathConformanceTest {

  private static final String SERVER = "com/integrallis/memory/server/";
  private static final String MCP = "com/integrallis/memory/mcp/";
  private static final String FIXTURE = "com/integrallis/memory/guardfixture/TrustWriteFixture";
  private static final String EVASION = "com/integrallis/memory/guardfixture/EvasionFixture";
  private static final String EVASION2 = "com/integrallis/memory/guardfixture/EvasionFixture2";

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

  /**
   * The shapes the #533 review got past {@link MetadataFlow} (#537), and the rest of its probes: a
   * field, a builder holding the map in a field, reflection, a {@code MethodHandle}, an instance
   * helper outside {@code com/integrallis}, an anonymous class, and nine more. Each is found at its
   * write; for the builder that write is in {@code Builder#build}, where the field is read back.
   */
  @Test
  void theSecondReviewsEvasionShapesAreFound() {
    var found = findings(List.of(EVASION2), true);
    var expected = new java.util.LinkedHashMap<String, String>();
    expected.put("n1 an instance field", "copies-metadata EvasionFixture2#n1ThroughAField -> ");
    expected.put("n2 a builder's field", "copies-metadata EvasionFixture2$Builder#build -> ");
    expected.put(
        "n3 Method.invoke", "copies-metadata EvasionFixture2#n3Reflection -> Method#invoke");
    expected.put(
        "n4 a foreign instance helper",
        "copies-metadata EvasionFixture2#n4ForeignInstanceHelper -> ForeignCopier#copy");
    expected.put("n5 Map.ofEntries", "copies-metadata EvasionFixture2#n5MapOfEntries -> ");
    expected.put("n6 Collectors.toMap", "copies-metadata EvasionFixture2#n6StreamToMap -> ");
    expected.put(
        "n7 withMetadata on a fresh record",
        "copies-metadata EvasionFixture2#n7WithMetadataOnFresh -> MemoryRecord#withMetadata");
    expected.put(
        "n8 an implicit flow to a constant trust",
        "sets-trust EvasionFixture2#n8ImplicitFlow -> MemoryRecord#withMetadata");
    expected.put(
        "n9 an anonymous class",
        "copies-metadata EvasionFixture2#n9AnonymousClass -> MemoryRecord#create");
    expected.put("n10 a codec round trip", "copies-metadata EvasionFixture2#n10CodecRoundTrip -> ");
    expected.put("n11 Trust.of then declared", "copies-metadata EvasionFixture2#n11TrustOf -> ");
    expected.put("n12 through an array", "copies-metadata EvasionFixture2#n12ThroughAnArray -> ");
    expected.put(
        "n13 MethodHandle.invoke",
        "copies-metadata EvasionFixture2#n13MethodHandle -> MethodHandle#invoke");
    expected.put("n14 an Optional chain", "copies-metadata EvasionFixture2#n14OptionalChain -> ");
    expected.put(
        "n15 a supplier of the record",
        "copies-metadata EvasionFixture2#n15SupplierFieldOnRecordType -> ");
    var missed = new java.util.TreeSet<String>();
    expected.forEach(
        (shape, prefix) -> {
          if (found.stream().noneMatch(f -> f.startsWith(prefix))) {
            missed.add(shape);
          }
        });
    assertThat(missed).as("shapes not found; found: %s", found).isEmpty();
  }

  private static Set<String> findings(List<String> prefixes, boolean fixture) {
    var names = classNames(prefixes, fixture);
    var scanned = new java.util.HashSet<>(names);
    var flow = new MetadataFlow(scanned::contains);
    var out = new TreeSet<String>();
    for (var name : names) {
      out.addAll(flow.findings(name));
    }
    return out;
  }

  private static List<String> classNames(List<String> prefixes, boolean fixture) {
    var names = new ArrayList<String>();
    for (var anchor :
        fixture
            ? List.<Class<?>>of(TrustWritePathConformanceTest.class)
            : List.<Class<?>>of(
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
    assertThat(names).as("classes found").hasSizeGreaterThan(fixture ? 0 : 50);
    return names;
  }
}
