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

import java.util.Optional;

/**
 * Who presented a credential (#458 S1, docs/proposals/credential-identity.md section 4.2 step 1):
 * {@link ApiTokenFilter} asks this for every request but the health probes, and a request it does
 * not resolve is 401. The bootstrap token and the principals file are the two resolvers; which one
 * runs is {@code memory.server.auth}.
 */
public interface IdentityResolver extends AutoCloseable {

  /**
   * The binding an {@code Authorization} header value presents.
   *
   * @param authorization the header value, or null when absent
   * @return the binding, or empty to refuse the request
   */
  Optional<CallerBinding> resolve(String authorization);

  /** {@code asserted} or {@code credential}: what a resolved binding's identity rests on. */
  String identity();

  /** Releases what the resolver holds; nothing by default. */
  @Override
  default void close() {}

  /** The principals file, for {@code /api/v1/config}; empty for the bootstrap token. */
  default Optional<PrincipalsFile> principals() {
    return Optional.empty();
  }

  /**
   * The bootstrap token (proposal section 3.4): the one server token, or anyone under {@code
   * auth=none}, resolving to {@link CallerBinding#ASSERTED}. Today's behaviour as a resolver.
   */
  static IdentityResolver bootstrap(ApiAccess access) {
    return new IdentityResolver() {
      @Override
      public Optional<CallerBinding> resolve(String authorization) {
        return access.admits(authorization)
            ? Optional.of(CallerBinding.ASSERTED)
            : Optional.empty();
      }

      @Override
      public String identity() {
        return CallerBinding.ASSERTED.identity();
      }
    };
  }

  /** The principals file: a live entry's token resolves to that entry's binding, nothing else. */
  static IdentityResolver principals(PrincipalsFile file) {
    // While this resolver is in force nothing is served as asserted, in a request or outside one.
    RequestIdentity.principalsInForce();
    return new IdentityResolver() {
      private final java.util.concurrent.atomic.AtomicBoolean closed =
          new java.util.concurrent.atomic.AtomicBoolean();

      private static final String BEARER = "bearer ";

      @Override
      public Optional<CallerBinding> resolve(String authorization) {
        if (authorization == null
            || authorization.length() <= BEARER.length()
            || !authorization.regionMatches(true, 0, BEARER, 0, BEARER.length())) {
          return Optional.empty();
        }
        return file.authenticate(authorization.substring(BEARER.length()));
      }

      @Override
      public String identity() {
        return "credential";
      }

      @Override
      public Optional<PrincipalsFile> principals() {
        return Optional.of(file);
      }

      @Override
      public void close() {
        if (closed.compareAndSet(false, true)) {
          RequestIdentity.principalsClosed();
        }
      }
    };
  }
}
