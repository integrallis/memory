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
package com.integrallis.memory.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * #462: the pattern floor against a labelled corpus ({@code pii/regex-corpus.tsv}) of true phone
 * numbers and public IP addresses beside the operational text the old patterns flagged: versions,
 * dates, hostnames, ports, private addresses and semver. Every row names exactly the finding types
 * its text must yield. A functional corpus, not a recall benchmark.
 */
class RegexPiiCorpusTest {

  private final RegexPiiProtector protector = new RegexPiiProtector();

  record Row(int line, String expected, String text) {}

  static List<Row> rows() {
    try (var in =
        Objects.requireNonNull(
            RegexPiiCorpusTest.class.getResourceAsStream("/pii/regex-corpus.tsv"),
            "pii/regex-corpus.tsv")) {
      var lines = new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n");
      var rows = new java.util.ArrayList<Row>();
      for (var i = 0; i < lines.length; i++) {
        var line = lines[i];
        if (line.isBlank() || line.startsWith("#")) {
          continue;
        }
        var tab = line.indexOf('\t');
        rows.add(new Row(i + 1, line.substring(0, tab), line.substring(tab + 1)));
      }
      return List.copyOf(rows);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  static Stream<Arguments> corpus() {
    return rows().stream().map(row -> Arguments.of(row.line(), row.expected(), row.text()));
  }

  @ParameterizedTest(name = "line {0}: {2}")
  @MethodSource("corpus")
  void eachRowYieldsExactlyItsLabelledTypes(int line, String expected, String text) {
    var want =
        expected.equals("-")
            ? new TreeSet<String>()
            : new TreeSet<>(Arrays.asList(expected.split(",")));
    var found =
        protector.inspect(text).stream()
            .map(finding -> finding.type().name())
            .collect(Collectors.toCollection(TreeSet::new));

    assertThat(found).as("line %d: %s", line, text).isEqualTo(want);
  }

  @Test
  void theCorpusIsLargeEnoughAndCoversBothSides() {
    var rows = rows();
    assertThat(rows).hasSizeGreaterThanOrEqualTo(40);
    assertThat(rows).filteredOn(row -> row.expected().contains("PHONE")).hasSizeGreaterThan(10);
    assertThat(rows).filteredOn(row -> row.expected().contains("IP_ADDRESS")).isNotEmpty();
    assertThat(rows).filteredOn(row -> row.expected().equals("-")).hasSizeGreaterThan(20);
  }
}
