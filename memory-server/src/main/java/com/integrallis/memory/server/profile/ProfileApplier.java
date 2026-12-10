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
package com.integrallis.memory.server.profile;

import com.integrallis.memory.facade.Memory;

/**
 * Applies a {@link MemoryProfile} to a memory (#36, #38): the one code path the server boots
 * through and the ablation test exercises, so a field proven to have an effect there has the same
 * effect in a running server.
 */
public final class ProfileApplier {

  private ProfileApplier() {}

  /**
   * What has to be set before the memory is built: supersession, which lives in admission settings.
   */
  public static Memory.Builder beforeBuild(Memory.Builder builder, MemoryProfile profile) {
    // Per-type decay (#85) over the discovered types; the server applies it to its own registry
    // (verticals included) through types(), so both paths run TypeDecay.applyTo.
    if (!profile.typeDecay().isEmpty()) {
      builder.types(types(com.integrallis.memory.core.types.TypeRegistry.discover(), profile));
    }
    return beforeBuild(builder, profile, false);
  }

  /**
   * {@code registry} with the profile's per-type decay applied (#85): unchanged when the profile
   * sets none, which is the default. A named type that is not registered is refused.
   */
  public static com.integrallis.memory.core.types.TypeRegistry types(
      com.integrallis.memory.core.types.TypeRegistry registry, MemoryProfile profile) {
    var decay = profile.typeDecay();
    if (decay.isEmpty()) {
      return registry;
    }
    System.out.println(
        "[memory-server] lifecycle decay (profile "
            + profile.name()
            + "): "
            + decay.describe()
            + " -- unmeasured as a default; E119 measured the reference decay retiring gold"
            + " evidence");
    return decay.applyTo(registry);
  }

  /**
   * As above, with the source layer (#266) switched by {@code
   * memory.server.admission.source-layer}, a property rather than a profile key until a profile has
   * a reason to differ from the default. Composed here so the two switches reach one {@code
   * AdmissionSettings} and {@code /config} reports both from the same {@code describe()}.
   */
  public static Memory.Builder beforeBuild(
      Memory.Builder builder, MemoryProfile profile, boolean sourceLayer) {
    var base = com.integrallis.memory.api.admission.AdmissionSettings.defaults();
    return beforeBuild(builder, profile, sourceLayer ? base.withSourceLayer(true) : base);
  }

  /**
   * As above, from the admission settings the server's properties compose ({@code
   * AdmissionWiring.settings}); the profile then decides supersession on top of them.
   */
  public static Memory.Builder beforeBuild(
      Memory.Builder builder,
      MemoryProfile profile,
      com.integrallis.memory.api.admission.AdmissionSettings base) {
    var admission = base;
    var sourceLayer = base.sourceLayer();
    if (!profile.supersede()) {
      admission = admission.withoutContradictionDetection();
      System.out.println(
          "[memory-server] admission: supersession OFF — claims accumulate; this is the"
              + " atomise-without-adjudicate arm, not a deployable configuration");
    }
    if (sourceLayer) {
      System.out.println(
          "[memory-server] admission: SOURCE LAYER ON — the text facts are extracted from is kept"
              + " as a 'source' record each fact cites; read it by id or by type, never by default");
    }
    if (!admission.equals(com.integrallis.memory.api.admission.AdmissionSettings.defaults())) {
      builder.admission(admission);
    }
    return builder;
  }

  /** Everything set on the built memory: write policy, isolation, review queue, validator. */
  public static Memory afterBuild(Memory memory, MemoryProfile profile) {
    // Who may admit and who may supersede, per scope (#22).
    var writePolicies = profile.writePolicies();
    memory.engine().writePolicies(writePolicies);
    // The default policy and how many segments override it, never which (#504 review): a
    // segment's name is a tenant's user id, and logs travel further than the profile file.
    var overrides = writePolicies.byScope().size();
    System.out.println(
        "[memory-server] write policy: default: "
            + writePolicies.defaults().describe()
            + " ("
            + overrides
            + (overrides == 1 ? " segment override)" : " segment overrides)"));
    // Agents as principals (#83): required scope components, agent privacy, cross-agent grants.
    var isolation = profile.isolation();
    memory.secured().isolation(isolation);
    System.out.println("[memory-server] isolation: " + isolation.describe());
    // Supersession scoped to types (#39): empty is every type, and then nothing is installed.
    var supersedeTypes = profile.supersedeTypeList();
    if (!supersedeTypes.isEmpty()) {
      var registered =
          memory.types().all().stream()
              .map(com.integrallis.memory.api.types.MemoryTypeSpec::typeId)
              .sorted()
              .toList();
      for (var type : supersedeTypes) {
        // A misspelt type would never supersede, silently: refused, naming the registered ones.
        if (!registered.contains(type)) {
          throw new IllegalArgumentException(
              "admission.supersede-types names '"
                  + type
                  + "', which is not a registered memory type; the types are "
                  + registered);
        }
      }
      var listed = java.util.Set.copyOf(supersedeTypes);
      memory.engine().typeConflictBearing(listed::contains);
      System.out.println(
          "[memory-server] supersession: scoped to "
              + supersedeTypes
              + "; a claim of any other type is stored beside the incumbent on its key");
    }
    // The review queue (#84): conflicts admission leaves standing wait for a person.
    memory.engine().reviewQueue(profile.reviewQueue());
    System.out.println("[memory-server] review queue: " + (profile.reviewQueue() ? "on" : "off"));
    // Validation on read (#25): a check on read is a write on read, so it is off unless named.
    switch (profile.validator()) {
      case "none" -> {
        memory.secured().validator(null);
        System.out.println("[memory-server] validator: none");
      }
      case "file-citation" -> {
        memory
            .secured()
            .validator(
                new com.integrallis.memory.core.validation.FileCitationValidator(
                    java.nio.file.Path.of(profile.fileRoot())));
        System.out.println("[memory-server] validator: file-citation over " + profile.fileRoot());
      }
      case "attested-computation" -> {
        // #59: re-runs only the built-in, pure computations; anything else is unresolvable.
        memory
            .secured()
            .validator(new com.integrallis.memory.core.validation.AttestedComputationValidator());
        System.out.println("[memory-server] validator: attested-computation");
      }
      case "source-span" -> {
        // #266: re-reads a fact's span in its source record, followed as the fact cites it, so an
        // inert citation (#685) resolves as a missing source.
        memory
            .secured()
            .validator(
                com.integrallis.memory.core.validation.SourceSpanValidator.citing(
                    memory.engine()::cited));
        System.out.println("[memory-server] validator: source-span");
      }
      default ->
          throw new IllegalArgumentException(
              "unknown validator '"
                  + profile.validator()
                  + "' -- expected "
                  + String.join(", ", MemoryProfile.VALIDATORS));
    }
    return memory;
  }
}
