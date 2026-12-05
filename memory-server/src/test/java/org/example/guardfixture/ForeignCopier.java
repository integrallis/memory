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
package org.example.guardfixture;

import com.integrallis.memory.api.model.MemoryRecord;
import java.time.Instant;

/**
 * An instance helper outside {@code com/integrallis} for {@code EvasionFixture2} (#537): not in the
 * scanned set, so the guard must follow it to see the copy.
 */
public final class ForeignCopier {
  public MemoryRecord copy(MemoryRecord old, String text) {
    return MemoryRecord.create("n", old.scope(), old.typeId(), text, old.metadata(), Instant.EPOCH);
  }
}
