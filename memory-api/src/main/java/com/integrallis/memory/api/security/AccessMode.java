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
package com.integrallis.memory.api.security;

/**
 * Whether an attached scope may be written (#23). An agent reads an org-wide runbook store and
 * writes its own working store; the mode is fixed when the attachment is made and can be narrowed
 * but never widened by a later call.
 */
public enum AccessMode {
  /** Readable; every write — admission, supersession, retirement — is refused at the store. */
  READ_ONLY,
  /** Readable and writable, subject to the usual access policy and write policy. */
  READ_WRITE
}
