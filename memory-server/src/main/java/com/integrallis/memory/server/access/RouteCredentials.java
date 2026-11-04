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

import java.util.Objects;
import java.util.function.Predicate;

/**
 * A route family that authenticates its callers with its own deployment credentials instead of the
 * server's token: the structured, guarded and CANTOR interfaces (docs/structured-server.md), whose
 * clients already send {@code Authorization: Bearer <their credential>}. A header carries one
 * bearer value, so these routes cannot also demand the server's token; {@link ApiTokenFilter}
 * checks their own credential in its place, before the request reaches the controller.
 *
 * <p>Contributed as a bean by the configuration that maps the routes, so a family is delegated only
 * while it is switched on; with it off its prefix needs the server's token like every other path.
 *
 * @param prefix the path prefix, beginning with {@code /api/} and ending with {@code /}
 * @param credentials what the family's own check is, for {@code /api/v1/config}
 * @param admits the family's own check of an {@code Authorization} header value
 */
public record RouteCredentials(String prefix, String credentials, Predicate<String> admits) {

  public RouteCredentials {
    Objects.requireNonNull(prefix, "prefix");
    Objects.requireNonNull(credentials, "credentials");
    Objects.requireNonNull(admits, "admits");
    if (!prefix.startsWith("/api/") || !prefix.endsWith("/")) {
      throw new IllegalArgumentException("a delegated prefix is /api/.../, not " + prefix);
    }
  }
}
