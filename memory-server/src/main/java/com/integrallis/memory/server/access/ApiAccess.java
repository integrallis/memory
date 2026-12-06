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

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;

/**
 * Who may call the API (#187): the holder of one bearer token, or, opted out explicitly, anyone.
 *
 * <p>Only the token's SHA-256 is kept. A presented token is hashed and the two digests compared
 * with {@link MessageDigest#isEqual}, so the comparison takes the same time whatever the presented
 * value is, its length included.
 */
public final class ApiAccess {

  /** {@code memory.server.auth}. */
  public enum Mode {
    /** A bearer token on every request; the default. */
    TOKEN,
    /** No authentication at all; an explicit opt-out that warns at every start. */
    NONE,
    /**
     * A per-principal token from {@code memory.server.principals.file} on every request (#458 S1):
     * identity comes from the credential. The server token is not a credential in this mode.
     */
    PRINCIPALS;

    /** Parses {@code memory.server.auth}: {@code token}, {@code none} or {@code principals}. */
    public static Mode parse(String value) {
      var normalized = value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
      return switch (normalized) {
        case "token" -> TOKEN;
        case "none" -> NONE;
        case "principals" -> PRINCIPALS;
        default ->
            throw new IllegalArgumentException(
                "memory.server.auth must be 'token', 'none' or 'principals', not '" + value + "'");
      };
    }

    /** The value as {@code /api/v1/config} reports it. */
    public String label() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  private static final String BEARER = "bearer ";

  private final Mode mode;
  private final byte[] digest;
  private final String tokenSource;

  private ApiAccess(Mode mode, byte[] digest, String tokenSource) {
    this.mode = mode;
    this.digest = digest;
    this.tokenSource = tokenSource;
  }

  /**
   * Requires {@code token}.
   *
   * @param token the token every request must present
   * @param source where it came from, for {@code /api/v1/config}; never the token
   */
  public static ApiAccess token(String token, String source) {
    return new ApiAccess(Mode.TOKEN, sha256(token), source);
  }

  /** Admits every request. */
  public static ApiAccess none() {
    return new ApiAccess(Mode.NONE, new byte[0], "none");
  }

  /**
   * Admits no request on the server token: under {@code principals} only a principals-file entry is
   * a credential ({@link IdentityResolver#principals}).
   */
  public static ApiAccess principals() {
    return new ApiAccess(Mode.PRINCIPALS, new byte[0], "none");
  }

  /**
   * Whether a request carrying this {@code Authorization} header value may proceed.
   *
   * @param authorization the header value, or null when absent
   * @return true for the configured token, or for anything when the mode is {@code none}
   */
  public boolean admits(String authorization) {
    if (mode == Mode.NONE) {
      return true;
    }
    if (mode == Mode.PRINCIPALS) {
      return false;
    }
    if (authorization == null
        || authorization.length() <= BEARER.length()
        || !authorization.regionMatches(true, 0, BEARER, 0, BEARER.length())) {
      return false;
    }
    var presented = authorization.substring(BEARER.length());
    return MessageDigest.isEqual(digest, sha256(presented));
  }

  /** {@code token}, {@code none} or {@code principals}. */
  public String mode() {
    return mode.label();
  }

  /** Where the token came from, or {@code none}; never the token itself. */
  public String tokenSource() {
    return tokenSource;
  }

  private static byte[] sha256(String value) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("this JVM lacks SHA-256", e);
    }
  }

  @Override
  public String toString() {
    return "ApiAccess[mode=" + mode.label() + ", token=" + tokenSource + "]";
  }
}
