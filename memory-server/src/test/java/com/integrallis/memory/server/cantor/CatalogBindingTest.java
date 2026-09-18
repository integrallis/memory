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
package com.integrallis.memory.server.cantor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CatalogBindingTest {
  @TempDir Path directory;

  @Test
  void unchangedCatalogReopensWithoutRewritingBinding() throws Exception {
    var catalog = GroundedAdmissionTest.catalog(directory);
    String digest = CatalogBinding.bind(directory, catalog);
    var file = directory.resolve("cantor-catalog.json");
    byte[] before = Files.readAllBytes(file);
    var modified = Files.getLastModifiedTime(file);
    assertThat(digest).matches("[0-9a-f]{64}");
    assertThat(Files.readString(file)).contains(digest, "cantor-catalog-binding-v1");
    assertThat(CatalogBinding.bind(directory, GroundedAdmissionTest.catalog(directory)))
        .isEqualTo(digest);
    assertThat(Files.readAllBytes(file)).isEqualTo(before);
    assertThat(Files.getLastModifiedTime(file)).isEqualTo(modified);
  }

  @Test
  void changedAliasWithSameCatalogVersionIsRejectedWithoutOverwrite() throws Exception {
    var original = GroundedAdmissionTest.catalog(directory);
    CatalogBinding.bind(directory, original);
    var file = directory.resolve("cantor-catalog.json");
    byte[] before = Files.readAllBytes(file);
    var changed =
        new CantorCatalog(
            original.settings(),
            Map.of("Bart Simpson", "bart", "B. Simpson", "bart", "Different Alias", "bart"),
            Map.of("created-by", "creator", "speaks", "languages"),
            Map.of("created", "creator"));
    assertThat(changed.settings().contract().catalogVersion())
        .isEqualTo(original.settings().contract().catalogVersion());
    assertThatThrownBy(() -> CatalogBinding.bind(directory, changed))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("catalog");
    assertThat(Files.readAllBytes(file)).isEqualTo(before);
  }

  @Test
  void truncatedOrWrongBindingRequiresInspectionAndCannotBeRepairedSilently() throws Exception {
    var catalog = GroundedAdmissionTest.catalog(directory);
    var file = directory.resolve("cantor-catalog.json");
    for (String malformed :
        new String[] {
          "", "{", "{}", "{\"schema_sha256\":\"" + "0".repeat(64) + "\"}", "not-json"
        }) {
      Files.writeString(file, malformed);
      assertThatThrownBy(() -> CatalogBinding.bind(directory, catalog))
          .isInstanceOf(IllegalStateException.class);
      assertThat(Files.readString(file)).isEqualTo(malformed);
    }
  }

  @Test
  void canonicalMapOrderDoesNotChangeDigest() {
    var original = GroundedAdmissionTest.catalog(directory);
    var reordered =
        new CantorCatalog(
            original.settings(),
            Map.of("B. Simpson", "bart", "Bart Simpson", "bart"),
            Map.of("speaks", "languages", "created-by", "creator"),
            Map.of("created", "creator"));
    assertThat(CatalogBinding.bind(directory, reordered))
        .isEqualTo(CatalogBinding.bind(directory, original));
  }
}
