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

import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.api.security.PrincipalType;
import com.integrallis.memory.api.security.Sensitivity;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * The writer a citation was made as (#685), as {@link
 * com.integrallis.memory.api.provenance.EngineProvenance#CITED_AS} stores it: the principal's type,
 * tenant, id, the scopes it acts for, its clearance and whom it acts on behalf of, each
 * percent-encoded and joined by {@code ;}, the scopes by {@code ,}.
 */
final class CitingWriter {

  private CitingWriter() {}

  static String encode(Principal principal) {
    return String.join(
        ";",
        principal.type().name(),
        part(principal.tenantId()),
        part(principal.id()),
        principal.actsFor().stream()
            .sorted()
            .map(CitingWriter::part)
            .collect(Collectors.joining(",")),
        principal.clearance().name(),
        principal.onBehalfOf().map(CitingWriter::part).orElse(""));
  }

  /** The principal {@code encoded} names, or empty when it does not decode. */
  static Optional<Principal> decode(String encoded) {
    var parts = encoded.split(";", -1);
    if (parts.length != 6) {
      return Optional.empty();
    }
    try {
      var actsFor =
          parts[3].isEmpty()
              ? java.util.Set.<String>of()
              : Arrays.stream(parts[3].split(",", -1))
                  .map(CitingWriter::unpart)
                  .collect(Collectors.toUnmodifiableSet());
      return Optional.of(
          new Principal(
              unpart(parts[2]),
              PrincipalType.valueOf(parts[0]),
              unpart(parts[1]),
              actsFor,
              Sensitivity.valueOf(parts[4]),
              parts[5].isEmpty() ? Optional.empty() : Optional.of(unpart(parts[5]))));
    } catch (IllegalArgumentException malformed) {
      return Optional.empty();
    }
  }

  private static String part(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  private static String unpart(String value) {
    return URLDecoder.decode(value, StandardCharsets.UTF_8);
  }
}
