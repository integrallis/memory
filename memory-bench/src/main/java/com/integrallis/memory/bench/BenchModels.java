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
package com.integrallis.memory.bench;

import com.integrallis.memory.inference.ModelRef;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The one place a bench sweep turns its model setting into a model (#255), under the server's rule
 * ({@link ModelRef}, #201): local models are the default and a hosted model is an explicit opt-in.
 *
 * <ul>
 *   <li>a sweep's short name ({@code gemma-300m}) or a bare ModelJars marker coordinate runs
 *       in-process, exactly as the sweeps opened it before, so embedding caches keyed on the
 *       coordinate are unchanged;
 *   <li>{@code modeljars:<coordinate>} and {@code openai:<id>} mean what they mean to the server;
 *   <li>anything else, a bare hosted id included, is refused with a message naming the prefix.
 * </ul>
 *
 * <p>Every sweep's default is local. A sweep with no hosted implementation refuses an {@code
 * openai:} model rather than silently running something else ({@link #localOnly}).
 */
final class BenchModels {

  /** {@code group:artifact:version}, the group dotted: what a ModelJars marker is addressed by. */
  private static final Pattern COORDINATE =
      Pattern.compile("[A-Za-z0-9_-]+(\\.[A-Za-z0-9_-]+)+:[A-Za-z0-9._-]+:[A-Za-z0-9._-]+");

  private BenchModels() {}

  /**
   * Resolves one setting.
   *
   * @param setting the property the value came from, named in every refusal
   * @param configured the value; short names are looked up in {@code shortNames} first
   * @param shortNames the sweep's short names for local coordinates
   * @return the model, local or explicitly hosted
   * @throws IllegalArgumentException when the value is empty or names no known provider
   */
  static ModelRef resolve(String setting, String configured, Map<String, String> shortNames) {
    var value = configured == null ? "" : configured.strip();
    value = shortNames.getOrDefault(value, value);
    if (COORDINATE.matcher(value).matches()) {
      value = ModelRef.Provider.MODELJARS.prefix() + value;
    }
    return ModelRef.parse(setting, value);
  }

  /**
   * Resolves a setting that may be unset, falling back to the sweep's local default.
   *
   * @param setting the property name
   * @param configured the value, or {@code null} when the property is unset
   * @param localDefault the sweep's default, which must resolve local
   * @param shortNames the sweep's short names
   * @return the model
   */
  static ModelRef resolve(
      String setting, String configured, String localDefault, Map<String, String> shortNames) {
    if (configured != null) {
      return resolve(setting, configured, shortNames);
    }
    var model = resolve(setting, localDefault, shortNames);
    if (!model.local()) {
      throw new IllegalStateException(
          setting
              + " defaults to "
              + localDefault
              + ", which is not local; defaults must be (#255)");
    }
    return model;
  }

  /**
   * The string the sweeps named this model by before #255, which keys their embedding caches: the
   * marker coordinate for a local model, {@code openai:<id>} for a hosted one.
   *
   * @param model the resolved model
   * @return the cache key
   */
  static String key(ModelRef model) {
    return model.local() ? model.id() : ModelRef.Provider.OPENAI.prefix() + model.id();
  }

  /**
   * Refuses a hosted model for a sweep that can only run a local one.
   *
   * @param model the resolved model
   * @return the model, when it is local
   * @throws IllegalArgumentException when it is hosted
   */
  static ModelRef localOnly(ModelRef model) {
    if (model.hosted()) {
      throw new IllegalArgumentException(
          model.setting()
              + "='"
              + model.configured()
              + "' names a hosted model, and this sweep has no hosted implementation: name a local"
              + " model, a short name or a modeljars: coordinate.");
    }
    return model;
  }
}
