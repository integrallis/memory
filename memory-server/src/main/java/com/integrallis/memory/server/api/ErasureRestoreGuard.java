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
package com.integrallis.memory.server.api;

import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.server.cantor.CantorModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * The CANTOR receipts' half of the erasure restore guard (#317), registered whether or not the
 * erasure route is enabled: erasures already in the ledger (made while it was on, or by an operator
 * through the library) must keep a restored segment's receipts erased after a restart. Registered
 * at construction, before the erasures resume on start ({@code MemoryServerConfig.erasureResume}
 * runs once every singleton exists). It lived in {@link ErasureController}'s constructor until the
 * controller became conditional (#454 review).
 */
@Component
public class ErasureRestoreGuard {

  public ErasureRestoreGuard(Memory memory, ObjectProvider<CantorModel> cantor) {
    memory
        .erasurePurge()
        .addRestoreGuard(
            erasure -> {
              var model = cantor.getIfAvailable();
              return model == null
                  ? 0
                  : model.eraseRestored(erasure.segment(), erasure.segmentEpoch());
            });
  }
}
