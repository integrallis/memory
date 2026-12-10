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
package com.integrallis.memory.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.integrallis.memory.api.query.FusionType;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #682 item 3: {@link RetrievalOptions#ofValid} is what a store opened by a command that does not
 * recall applies (EmbeddedBackend's constructor). It replaces each invalid retrieval setting with
 * its default and keeps every valid one, observed here on settings resolved the way a command
 * resolves them: flags and the environment through {@link Settings#resolve}.
 */
class RetrievalOptionsOfValidTest {

  @TempDir Path home;

  private Settings resolve(String fusion, String rerank, Map<String, String> variables) {
    var flags =
        new Settings.Flags(
            null, null, null, null, null, null, null, false, fusion, rerank, null, null);
    var sink = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
    var env = new CliEnvironment(variables, home, "jordan", sink, sink);
    return Settings.resolve(flags, env, new Profiles(home));
  }

  @Test
  void anInvalidSettingTakesItsDefaultAndEveryValidOneIsKept() {
    // A non-number over-fetch is invalid; the fusion, rerank and model given beside it are valid.
    var settings =
        resolve(
            "additive",
            "true",
            Map.of(
                "MEMORY_RERANK_OVERFETCH", "lots",
                "MEMORY_RERANK_MODEL", "modeljars:org.example:reranker:1.0"));
    assertThat(settings.invalid()).containsOnlyKeys(RetrievalOptions.OVER_FETCH);
    // The strict path cannot read these settings at all.
    assertThatThrownBy(() -> RetrievalOptions.of(settings))
        .isInstanceOf(NumberFormatException.class);

    var options = RetrievalOptions.ofValid(settings);

    assertThat(options.overFetch()).isEqualTo(3);
    assertThat(options.fusion()).isEqualTo(FusionType.ADDITIVE);
    assertThat(options.rerank()).isTrue();
    assertThat(options.rerankModel()).isEqualTo("modeljars:org.example:reranker:1.0");
  }

  @Test
  void aCrossSettingRefusalResetsOnlyTheRefusedSetting() {
    // A difficulty gate with the reranker off is invalid (it would do nothing); fusion is valid.
    var settings = resolve("additive", null, Map.of("MEMORY_RERANK_DIFFICULTY_GATE", "0.5"));
    assertThat(settings.invalid()).containsOnlyKeys(RetrievalOptions.GATE);

    var options = RetrievalOptions.ofValid(settings);

    assertThat(options.difficultyGate()).isZero();
    assertThat(options.fusion()).isEqualTo(FusionType.ADDITIVE);
    assertThat(options.rerank()).isFalse();
  }

  @Test
  void validSettingsAreReadAsTheStrictPathReadsThem() {
    var settings = resolve("additive", null, Map.of());
    assertThat(settings.invalid()).isEmpty();
    assertThat(RetrievalOptions.ofValid(settings)).isEqualTo(RetrievalOptions.of(settings));
  }
}
