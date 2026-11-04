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
package com.integrallis.memory.server.access;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** Which {@code Authorization} headers the API admits (#187). */
class ApiAccessTest {

  private static final String TOKEN = "a".repeat(43);

  @Test
  void onlyTheExactBearerTokenIsAdmitted() {
    var access = ApiAccess.token(TOKEN, "test");

    assertThat(access.admits("Bearer " + TOKEN)).isTrue();
    assertThat(access.admits("bearer " + TOKEN)).as("the scheme is case-insensitive").isTrue();
    assertThat(access.admits(null)).isFalse();
    assertThat(access.admits("")).isFalse();
    assertThat(access.admits("Bearer ")).isFalse();
    assertThat(access.admits("Bearer " + TOKEN + "x")).isFalse();
    assertThat(access.admits("Bearer " + TOKEN.substring(1))).isFalse();
    assertThat(access.admits("Basic " + TOKEN)).isFalse();
    assertThat(access.admits(TOKEN)).as("no scheme").isFalse();
    assertThat(access.admits("Bearer " + "b".repeat(43))).isFalse();
  }

  @Test
  void noneAdmitsEverythingAndSaysSo() {
    var access = ApiAccess.none();

    assertThat(access.admits(null)).isTrue();
    assertThat(access.mode()).isEqualTo("none");
    assertThat(access.tokenSource()).isEqualTo("none");
  }

  @Test
  void theModeIsParsedStrictly() {
    assertThat(ApiAccess.Mode.parse("token")).isEqualTo(ApiAccess.Mode.TOKEN);
    assertThat(ApiAccess.Mode.parse(" NONE ")).isEqualTo(ApiAccess.Mode.NONE);
    assertThatThrownBy(() -> ApiAccess.Mode.parse("off"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("memory.server.auth");
  }

  @Test
  void theDescriptionNeverCarriesTheToken() {
    var access = ApiAccess.token(TOKEN, "generated /tmp/token");
    assertThat(access.toString()).doesNotContain(TOKEN).contains("generated /tmp/token");
  }
}
