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
package com.integrallis.memory.core.types;

import static com.integrallis.memory.core.types.AgentTypesFixture.SCOPE;
import static com.integrallis.memory.core.types.AgentTypesFixture.admit;
import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.admission.AdmissionSettings;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.provenance.Trust;
import com.integrallis.memory.api.provenance.Verification;
import com.integrallis.memory.api.types.ForgettingPolicy;
import com.integrallis.memory.api.types.MemoryTypeSpec;
import com.integrallis.memory.api.types.TtlPolicy;
import com.integrallis.memory.api.types.VerticalTypes;
import com.integrallis.memory.core.MemoryStore;
import com.integrallis.memory.core.okf.OkfValidator;
import com.integrallis.memory.core.projection.Projection;
import com.integrallis.memory.core.projection.ProjectionWriteBack;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The contract every agent type (#40) passes, run once per type.
 *
 * <p>There is no {@code memory-testkit} module in this repository; this suite plays its part for
 * the four types, in the style of the conformance suites that do exist ({@code
 * StructuredConformanceTest}, {@code AttachmentConformanceTest}). A type passes when:
 *
 * <ol>
 *   <li>the shipped declaration file declares it, with the lifecycle and policy it documents, and
 *       it registers beside the built-ins without shadowing one;
 *   <li>a record of it, admitted through the store, renders to the projection with {@code type} set
 *       to the type id and each of its own fields under {@code memory.metadata}, and the rendered
 *       tree is still a clean OKF bundle;
 *   <li>its typed view reads that record back under its stable key, with nothing reported;
 *   <li>an edit to the record's file in the projection is a supersession, after which the view
 *       still finds the same entity under the same key, now as the new reading.
 * </ol>
 */
class AgentTypesContractTest {

  private static final Instant T0 = Instant.parse("2026-05-01T09:00:00Z");
  private static final Instant T_VERIFY = Instant.parse("2026-05-01T10:00:00Z");
  private static final Instant EDIT = Instant.parse("2026-05-02T09:00:00Z");
  private static final Instant AFTER = Instant.parse("2026-05-03T09:00:00Z");

  /**
   * One type's probe.
   *
   * @param typeId the type under test
   * @param seed admits the type's sample records into a store
   * @param primary the id of the record whose file is checked and edited
   * @param body the primary record's content, which the edit changes
   * @param fields the type's own metadata keys the primary record must render
   * @param key the stable key the type's view knows the primary entity by
   * @param read the view: the id of the record it currently holds under {@code key}, if any,
   *     failing the test if the view reported a problem
   * @param afterEdit anything type-specific that must hold once the edit is admitted
   */
  record Case(
      String typeId,
      Consumer<MemoryStore> seed,
      String primary,
      String body,
      List<String> fields,
      String key,
      BiFunction<MemoryStore, Instant, Optional<String>> read,
      BiFunction<MemoryStore, Instant, Boolean> afterEdit) {}

  static Stream<Named<Case>> cases() {
    return Stream.of(
        Named.of(
            "task",
            new Case(
                AgentTypes.TASK,
                store -> {
                  admit(
                      store,
                      "set-up-ci",
                      AgentTypes.TASK,
                      "Set up CI",
                      Map.of("progress", "open", "blocks", "write-tests"),
                      T0);
                  admit(store, "write-tests", AgentTypes.TASK, "Write the tests", Map.of(), T0);
                },
                "set-up-ci",
                "Set up CI",
                List.of(TaskGraph.PROGRESS_KEY, TaskGraph.BLOCKS_KEY),
                "set-up-ci",
                (store, at) -> {
                  var graph = TaskGraph.of(store.records(SCOPE), at);
                  assertThat(graph.problems()).isEmpty();
                  return graph.task("set-up-ci").map(t -> t.record().id());
                },
                (store, at) ->
                    TaskGraph.of(store.records(SCOPE), at)
                        .openBlockersOf("write-tests")
                        .equals(List.of("set-up-ci")))),
        Named.of(
            "skill",
            new Case(
                AgentTypes.SKILL,
                store ->
                    admit(
                        store,
                        "deploy-staging",
                        AgentTypes.SKILL,
                        "Run ./deploy.sh staging, then check /health.",
                        Map.of("skill", "deploy-staging", "trigger", "asked to deploy to staging"),
                        T0),
                "deploy-staging",
                "Run ./deploy.sh staging, then check /health.",
                List.of(SkillIndex.SKILL_KEY, SkillIndex.TRIGGER_KEY),
                "deploy-staging",
                (store, at) -> {
                  var index = SkillIndex.of(store.records(SCOPE), at);
                  assertThat(index.problems()).isEmpty();
                  return index.skill("deploy-staging").map(s -> s.record().id());
                },
                (store, at) ->
                    SkillIndex.of(store.records(SCOPE), at)
                        .lines()
                        .equals(List.of("- deploy-staging: asked to deploy to staging")))),
        Named.of(
            "decision",
            new Case(
                AgentTypes.DECISION,
                store -> {
                  admit(
                      store,
                      "bench-e107",
                      "semantic",
                      "Supersession off conflict-bearing types cost 2.60 points on AR.",
                      Map.of(),
                      T0);
                  admit(
                      store,
                      "scoped-supersession",
                      AgentTypes.DECISION,
                      "Supersede by default on conflict-bearing types only.",
                      Map.of(
                          "rationale",
                          "Global supersession cost accuracy where nothing conflicts.",
                          "derivedFrom",
                          "bench-e107"),
                      T0);
                },
                "scoped-supersession",
                "Supersede by default on conflict-bearing types only.",
                List.of(DecisionLog.RATIONALE_KEY, DecisionLog.DERIVED_FROM_KEY),
                "scoped-supersession",
                (store, at) -> {
                  var log = DecisionLog.of(store.records(SCOPE), at);
                  assertThat(log.problems()).isEmpty();
                  return log.decision("scoped-supersession").map(d -> d.record().id());
                },
                (store, at) -> {
                  var log = DecisionLog.of(store.records(SCOPE), at);
                  var evidence = log.evidenceOf(log.decision("scoped-supersession").orElseThrow());
                  return evidence.believed().stream()
                      .map(MemoryRecord::id)
                      .toList()
                      .equals(List.of("bench-e107"));
                })),
        Named.of(
            "identity",
            new Case(
                AgentTypes.IDENTITY,
                store -> {
                  admit(
                      store,
                      "role",
                      AgentTypes.IDENTITY,
                      "I lead the storage team.",
                      Map.of("aspect", "role"),
                      T0);
                  store.verify(
                      SCOPE, "role", Verification.by("riley", T_VERIFY, Trust.CORROBORATED));
                },
                "role",
                "I lead the storage team.",
                List.of(IdentityProfile.ASPECT_KEY),
                "role",
                (store, at) -> {
                  var profile = IdentityProfile.of(store.records(SCOPE), at);
                  assertThat(profile.problems()).isEmpty();
                  return profile.all().stream()
                      .filter(i -> i.aspect().equals("role"))
                      .map(i -> i.record().id())
                      .findFirst();
                },
                // An edit is new content nobody has checked: the verification belonged to the old
                // reading, so the new one is withheld until it is validated again.
                (store, at) -> {
                  var profile = IdentityProfile.of(store.records(SCOPE), at);
                  return profile.validated("role").isEmpty()
                      && profile.all().getFirst().standing() == IdentityProfile.Standing.UNVERIFIED;
                })));
  }

  @Test
  void theDeclarationFileDeclaresExactlyTheFourTypes() {
    var declared = VerticalTypes.fromTsv(AgentTypesFixture.DECLARATIONS);

    assertThat(declared)
        .extracting(MemoryTypeSpec::typeId)
        .containsExactlyElementsOf(AgentTypes.ids());
  }

  @ParameterizedTest
  @MethodSource("cases")
  void isDeclaredAndRegistersBesideTheBuiltIns(Case type) {
    var spec =
        VerticalTypes.fromTsv(AgentTypesFixture.DECLARATIONS).stream()
            .filter(s -> s.typeId().equals(type.typeId()))
            .findFirst()
            .orElseThrow();

    assertThat(spec.ttl()).isEqualTo(TtlPolicy.none());
    assertThat(spec.forgetting()).isEqualTo(ForgettingPolicy.never());
    assertThat(spec.policy().describe()).isEqualTo("extractClaims=false");
    var registry = TypeRegistry.withBuiltIns().register(spec);
    assertThat(registry.spec(type.typeId())).contains(spec);
  }

  @ParameterizedTest
  @MethodSource("cases")
  void rendersToTheProjectionWithItsOwnFrontMatter(Case type, @TempDir Path dir)
      throws IOException {
    try (var store = AgentTypesFixture.store()) {
      type.seed().accept(store);

      Projection.render(store, SCOPE, dir);

      var file = Files.readString(dir.resolve(type.primary() + ".md"));
      assertThat(file).contains("type: \"" + type.typeId() + "\"\n").contains("memory.metadata:\n");
      for (var field : type.fields()) {
        assertThat(file).as(field).contains("\n  \"" + field + "\": ");
      }
      assertThat(OkfValidator.validate(dir, java.time.Instant.now()).cleanUnderStrictAndDrift())
          .isTrue();
    }
  }

  @ParameterizedTest
  @MethodSource("cases")
  void itsViewReadsTheRecordUnderItsStableKey(Case type) {
    try (var store = AgentTypesFixture.store()) {
      type.seed().accept(store);

      assertThat(type.read().apply(store, AFTER)).contains(type.primary());
    }
  }

  @ParameterizedTest
  @MethodSource("cases")
  void anEditInTheProjectionIsTheSameEntityAsANewReading(Case type, @TempDir Path dir)
      throws IOException {
    try (var store = AgentTypesFixture.store()) {
      type.seed().accept(store);
      Projection.render(store, SCOPE, dir);
      var path = dir.resolve(type.primary() + ".md");
      var text = Files.readString(path);
      Files.writeString(path, text.replace(type.body() + "\n", type.body() + " (revised)\n"));

      var report =
          ProjectionWriteBack.apply(
              store,
              SCOPE,
              dir,
              AgentTypesFixture::vector,
              AdmissionSettings.defaults(),
              EDIT,
              com.integrallis.memory.core.MemoryStore.CandidateAccess.system(
                  "test: writes the engine directly"));

      var trust =
          com.integrallis.memory.api.provenance.Trust.of(
              store.get(SCOPE, type.primary()).orElseThrow().metadata());
      if (trust.compareTo(com.integrallis.memory.api.provenance.Trust.REPORTED) > 0) {
        // A verified record (the identity case, CORROBORATED) is not the editor's to replace
        // (#549): the edit is refused, the record stays current and the file is restored.
        assertThat(report.of(ProjectionWriteBack.Kind.REFUSED)).hasSize(1);
        assertThat(store.get(SCOPE, type.primary()).orElseThrow().validity().isOpenValidity())
            .isTrue();
        assertThat(Files.readString(path)).doesNotContain(" (revised)");
        return;
      }
      assertThat(report.of(ProjectionWriteBack.Kind.SUPERSEDED)).hasSize(1);
      var reading = type.read().apply(store, AFTER).orElseThrow();
      assertThat(reading).startsWith(type.primary() + "--");
      assertThat(store.get(SCOPE, reading).orElseThrow().typeId()).isEqualTo(type.typeId());
      assertThat(dir.resolve("history/" + type.primary() + ".md")).exists();
      assertThat(type.afterEdit().apply(store, AFTER)).isTrue();
    }
  }
}
