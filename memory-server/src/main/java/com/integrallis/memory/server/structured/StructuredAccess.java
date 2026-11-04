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
package com.integrallis.memory.server.structured;

import com.integrallis.memory.api.security.Principal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Fixed deployment credentials authenticate the caller; request identifiers grant no authority. */
public final class StructuredAccess {
  private final List<StructuredServerSettings.Account> accounts;

  public StructuredAccess(StructuredServerSettings settings) {
    accounts = settings.credentials();
  }

  public Principal authenticate(String authorization) {
    if (authorization == null || !authorization.matches("Bearer [A-Za-z0-9_.~-]{32,512}"))
      throw unauthorized();
    byte[] actual;
    try {
      actual =
          MessageDigest.getInstance("SHA-256")
              .digest(authorization.substring(7).getBytes(StandardCharsets.UTF_8));
    } catch (NoSuchAlgorithmException error) {
      throw new IllegalStateException("JVM lacks SHA-256", error);
    }
    Principal found = null;
    for (var account : accounts) {
      if (MessageDigest.isEqual(actual, HexFormat.of().parseHex(account.tokenSha256())))
        found = account.principal();
    }
    if (found == null) throw unauthorized();
    return found;
  }

  /**
   * Whether an {@code Authorization} header value names one of the deployment's accounts; the
   * server's token filter asks this before the request reaches a controller (#187).
   */
  public boolean admits(String authorization) {
    try {
      authenticate(authorization);
      return true;
    } catch (ResponseStatusException refused) {
      return false;
    }
  }

  private static ResponseStatusException unauthorized() {
    return new ResponseStatusException(
        HttpStatus.UNAUTHORIZED, "Valid structured-memory bearer credential required");
  }
}
