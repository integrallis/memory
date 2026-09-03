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
package com.integrallis.memory.api.types;

import java.util.Collection;

/**
 * Contributes memory types, discovered through {@link java.util.ServiceLoader}.
 *
 * <p>A domain vertical is one implementation of this plus one {@code META-INF/services} entry in
 * its own jar — the same discovery pattern the models and vectors libraries use, and deliberately
 * not a dependency-injection annotation, so a vertical works identically in plain Java, Spring, or
 * anything else.
 */
public interface MemoryTypeProvider {

  Collection<MemoryTypeSpec> specs();
}
