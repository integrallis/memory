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
    if (!profile.supersede()) {
      builder.admission(
          com.integrallis.memory.api.admission.AdmissionSettings.defaults()
              .withoutContradictionDetection());
      System.out.println(
          "[memory-server] admission: supersession OFF — claims accumulate; this is the"
              + " atomise-without-adjudicate arm, not a deployable configuration");
    }
    return builder;
  }

  /** Everything set on the built memory: write policy, isolation, review queue, validator. */
  public static Memory afterBuild(Memory memory, MemoryProfile profile) {
    // Who may admit and who may supersede, per scope (#22).
    var writePolicies = profile.writePolicies();
    memory.engine().writePolicies(writePolicies);
    System.out.println("[memory-server] write policy: " + writePolicies.describe());
    // Agents as principals (#83): required scope components, agent privacy, cross-agent grants.
    var isolation = profile.isolation();
    memory.secured().isolation(isolation);
    System.out.println("[memory-server] isolation: " + isolation.describe());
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
