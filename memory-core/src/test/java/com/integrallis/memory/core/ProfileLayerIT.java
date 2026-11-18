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
package com.integrallis.memory.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.query.ProfileLayer;
import com.integrallis.memory.api.query.RetrievalSettings;
import org.junit.jupiter.api.Test;

/** #270: profile settings and layer contract. */
class ProfileLayerIT {

  @Test
  void defaultSettingsHaveProfileOff() {
    var settings = RetrievalSettings.defaults();
    assertThat(settings.profileCapTokens()).isZero();
    assertThat(settings.profileCadence()).isZero();
  }

  @Test
  void describeIncludesProfileWhenNonDefault() {
    var desc =
        RetrievalSettings.defaults().withProfileCapTokens(256).withProfileCadence(50).describe();
    assertThat(desc).contains("profile=256");
    assertThat(desc).contains("cadence=50");
  }

  @Test
  void profileLayerReturnsOptional() {
    ProfileLayer layer =
        scope ->
            scope.scopeId().equals("jordan")
                ? java.util.Optional.of("Jordan works at Acme.")
                : java.util.Optional.empty();
    assertThat(layer.profileFor(MemoryScope.of("acme", "jordan")))
        .isPresent()
        .hasValue("Jordan works at Acme.");
    assertThat(layer.profileFor(MemoryScope.of("acme", "dana"))).isEmpty();
  }
}
