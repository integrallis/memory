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
package com.integrallis.memory.inference;

import java.util.Arrays;
import java.util.Locale;
import java.util.stream.Collectors;

/**
 * A configured model, named with the provider that serves it (#201). The one rule every model
 * setting obeys: local models are the default and hosted models are an explicit opt-in, so a
 * setting must say which it is.
 *
 * <ul>
 *   <li>{@code modeljars:<marker coordinate>} runs in-process on that ModelJars model;
 *   <li>{@code openai:<model id>} calls the OpenAI-compatible hosted endpoint with {@code <model
 *       id>};
 *   <li>anything else, including a bare id such as {@code gpt-4o-mini-2024-07-18}, is refused with
 *       a message naming the setting and both prefixes.
 * </ul>
 *
 * <p>A bare id used to mean "hosted", which made switching a stage on a hosted call by default.
 * Refusing it, rather than guessing, means no configuration written under the old rule can start
 * calling a vendor, or stop calling one, without its operator noticing.
 *
 * @param setting the property the value came from, named in every refusal
 * @param provider who serves the model
 * @param id the model as the provider names it: a marker coordinate, or the vendor's model id
 * @param configured the setting as written, prefix included
 */
public record ModelRef(String setting, Provider provider, String id, String configured) {

  /** Who serves a configured model. */
  public enum Provider {
    /** In-process, through ModelJars. */
    MODELJARS(LocalChatModel.PREFIX, "modeljars"),
    /** A hosted OpenAI-compatible endpoint. */
    OPENAI("openai:", "hosted");

    private final String prefix;
    private final String route;

    Provider(String prefix, String route) {
      this.prefix = prefix;
      this.route = route;
    }

    /** The prefix a setting names this provider with, colon included. */
    public String prefix() {
      return prefix;
    }
  }

  /**
   * Reads a model setting under the rule above.
   *
   * @param setting the property name, for the refusal message
   * @param configured the value as configured
   * @return the parsed reference
   * @throws IllegalArgumentException when the value names no known provider or no model
   */
  public static ModelRef parse(String setting, String configured) {
    var value = configured == null ? "" : configured.strip();
    if (value.isEmpty()) {
      throw refusal(setting, value, "is empty");
    }
    for (var provider : Provider.values()) {
      if (value.startsWith(provider.prefix)) {
        var id = value.substring(provider.prefix.length()).strip();
        if (id.isEmpty()) {
          throw refusal(setting, value, "names the provider but no model");
        }
        return new ModelRef(setting, provider, id, value);
      }
    }
    var colon = value.indexOf(':');
    if (colon > 0 && value.indexOf('/') < 0) {
      throw refusal(
          setting,
          value,
          "names an unknown provider '" + value.substring(0, colon).toLowerCase(Locale.ROOT) + "'");
    }
    throw refusal(
        setting,
        value,
        "names no provider; if it is a hosted model, write openai:" + value + " to opt in");
  }

  private static IllegalArgumentException refusal(String setting, String value, String problem) {
    var known =
        Arrays.stream(Provider.values()).map(Provider::prefix).collect(Collectors.joining(", "));
    return new IllegalArgumentException(
        setting
            + "='"
            + value
            + "' "
            + problem
            + ". Local models are the default and hosted models are an explicit opt-in (#201):"
            + " name a local model as modeljars:<marker coordinate>, or a hosted one with its"
            + " provider prefix, e.g. openai:gpt-4o-mini-2024-07-18. Known prefixes: "
            + known
            + ".");
  }

  /** Whether the model runs in-process. */
  public boolean local() {
    return provider == Provider.MODELJARS;
  }

  /** Whether the model is called over the network. */
  public boolean hosted() {
    return !local();
  }

  /**
   * The route the configuration selects, before anything is opened: {@code modeljars} or {@code
   * hosted}. A running stage reports a finer one (the backend and template it was qualified on).
   */
  public String route() {
    return provider.route;
  }
}
