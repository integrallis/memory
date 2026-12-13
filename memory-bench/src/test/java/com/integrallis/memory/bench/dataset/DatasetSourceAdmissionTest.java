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
package com.integrallis.memory.bench.dataset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The labelled admission set (#35) is derived, not downloaded: it resolves from the dataset cache
 * under its pinned digest, and when it is absent the error says how to derive it rather than
 * failing on a missing URL.
 */
class DatasetSourceAdmissionTest {

  private static final String CACHE = "memory.bench.datasetCache";

  @TempDir Path cache;

  @AfterEach
  void clearCache() {
    System.clearProperty(CACHE);
  }

  @ParameterizedTest
  @ValueSource(strings = {"admission-v1", "admission-v2"})
  void theAdmissionSetIsCataloguedWithADigestAndNoDownload(String version) {
    var source = DatasetSource.named(version);

    assertThat(source.sha256()).hasSize(64);
    assertThat(source.url()).isNull();
    assertThat(source.vendoredPath()).isNull();
  }

  @ParameterizedTest
  @ValueSource(strings = {"admission-v1", "admission-v2"})
  void anAbsentSetNamesTheScriptThatDerivesIt(String version) {
    System.setProperty(CACHE, cache.toString());

    assertThatThrownBy(() -> DatasetSource.named(version).resolve())
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("admission_dataset.py build")
        .hasMessageContaining("--version " + version)
        .hasMessageContaining(cache.resolve(version + ".json").toString());
  }

  @Test
  void anUnrelatedDerivedDatasetDoesNotSuggestTheAdmissionBuilder() {
    System.setProperty(CACHE, cache.toString());
    var source = new DatasetSource("another-derived-set", null, null, "a".repeat(64));

    assertThatThrownBy(source::resolve)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("memory.bench.dataset.another-derived-set")
        .hasMessageNotContaining("admission_dataset.py");
  }

  @ParameterizedTest
  @ValueSource(strings = {"admission-v1", "admission-v2"})
  void aSetWithOtherBytesIsRefused(String version) throws Exception {
    System.setProperty(CACHE, cache.toString());
    Files.writeString(cache.resolve(version + ".json"), "{\"rows\":[]}\n");

    assertThatThrownBy(() -> DatasetSource.named(version).resolve())
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("does not have the expected contents");
  }
}
