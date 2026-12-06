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

/**
 * A request field that would widen what its credential grants (#458 S1): another tenant, a
 * partition or agent outside the credential's allowlists, a source or authority it does not list.
 * Answered 403 on every route, before anything is read or written, naming the field's kind and
 * never what exists behind it.
 */
public final class IdentityRefused extends RuntimeException {

  private static final long serialVersionUID = 1L;

  public IdentityRefused(String message) {
    super(message);
  }
}
