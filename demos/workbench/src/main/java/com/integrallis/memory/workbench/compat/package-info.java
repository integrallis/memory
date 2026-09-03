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
/**
 * The seam between the copied workbench application and this library.
 *
 * <p>The workbench was copied wholesale from the reference system and edited in place, so its
 * pages, scenario player, SSE streaming and instrumentation survive intact. These classes carry the
 * reference service shapes the app already calls — same names, same signatures, reactive where the
 * app expects it — implemented over {@code MemoryRig} and therefore over this library. The single
 * mechanical edit in app code is the import: the reference package became {@code
 * ...workbench.compat.*}.
 */
package com.integrallis.memory.workbench.compat;
