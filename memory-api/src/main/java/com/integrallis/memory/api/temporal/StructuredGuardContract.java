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
package com.integrallis.memory.api.temporal;

import java.time.LocalDate;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * Explicit opt-in contract for day-based ISO date provenance and fixed resource identity. Attestor
 * IDs refer to already authenticated application principals, not self-asserted strings. No field
 * establishes the meaning of a date mention or a natural-language query.
 */
public record StructuredGuardContract(
    String version,
    String catalogVersion,
    LocalDate epoch,
    Set<String> dateAttestors,
    Map<String, ResourceDescriptor> descriptors) {
  public StructuredGuardContract {
    if (!"cantor-guard-contract-v1".equals(version)
        || catalogVersion == null
        || catalogVersion.isBlank()) {
      throw new IllegalArgumentException("Unsupported or unnamed guard contract");
    }
    Objects.requireNonNull(epoch, "epoch");
    dateAttestors = Set.copyOf(dateAttestors);
    descriptors = Map.copyOf(descriptors);
    if (dateAttestors.stream().anyMatch(String::isBlank)
        || descriptors.isEmpty()
        || descriptors.keySet().stream().anyMatch(String::isBlank)
        || descriptors.values().stream().distinct().count() != descriptors.size()) {
      throw new IllegalArgumentException(
          "Guard catalog requires unique tuples and nonempty identifiers");
    }
  }

  /** Returns immutable contract data; the core hashes its canonical codec representation. */
  public Map<String, Object> asData() {
    var keys = new TreeMap<String, Object>();
    descriptors.forEach((key, descriptor) -> keys.put(key, descriptor.asData()));
    return StructuredData.copyMap(
        Map.of(
            "version",
            version,
            "catalog_version",
            catalogVersion,
            "epoch",
            epoch.toString(),
            "time_unit",
            "days",
            "date_parser",
            "iso-date-v1",
            "date_attestors",
            dateAttestors.stream().sorted().toList(),
            "descriptors",
            keys));
  }
}
