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
package com.integrallis.memory.api.erasure;

/** How a segment's data was rendered unrecoverable. */
public enum ErasureMethod {

  /** Records were physically removed from every store. */
  PHYSICAL_DELETE,

  /**
   * The segment's encryption key was destroyed, leaving its ciphertext unrecoverable.
   *
   * <p>This is how erasure is performed once data is held in immutable generations: rewriting
   * history to remove a subject is not possible, but destroying the key makes every retained copy
   * unreadable at once.
   */
  KEY_DESTRUCTION
}
