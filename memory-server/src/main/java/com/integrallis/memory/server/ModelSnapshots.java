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
package com.integrallis.memory.server;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/**
 * The rule every hosted model setting on this server obeys: name a dated snapshot, never an alias.
 *
 * <p>An alias such as {@code gpt-4o-mini} is a pointer the vendor moves without notice. The
 * campaign's own frozen build, rebuilt and re-run seven weeks later with nothing in it changed,
 * scored three points below its September number (E110); the harness and the server had addressed
 * the reader and the extractor by alias throughout, so whatever the vendor did to the pointer was
 * measured as if it were ours. A cell measured under an alias cannot be compared with a cell
 * measured later, and nothing can retro-pin it. So an alias is refused at startup, with the rule in
 * the message, and the id the vendor reports back on each response is recorded beside the id that
 * was asked for.
 *
 * <p>A dated snapshot ends in a date: {@code -YYYY-MM-DD} as OpenAI writes it ({@code
 * gpt-4o-mini-2024-07-18}, {@code gpt-5-mini-2025-08-07}) or eight digits as Anthropic does ({@code
 * claude-sonnet-4-5-20250929}). A provider prefix before a slash ({@code openai/gpt-4o-2024-08-06},
 * as routed proxies spell it) is allowed; the rule applies to the part after it. The check is
 * syntactic on purpose: whether the vendor serves the id is answered by the first response, whose
 * {@code model} field is kept and compared.
 */
public final class ModelSnapshots {

  private static final Pattern DATED = Pattern.compile(".+-(\\d{4}-\\d{2}-\\d{2}|\\d{8})");

  private ModelSnapshots() {}

  /** Whether {@code id} names a dated snapshot under the rule above. */
  public static boolean isDated(String id) {
    if (id == null) {
      return false;
    }
    var bare = id.substring(id.lastIndexOf('/') + 1);
    return DATED.matcher(bare).matches();
  }

  /**
   * Returns {@code id} when it names a dated snapshot and refuses otherwise.
   *
   * @param id the configured model id
   * @param setting the property the id came from, so the refusal says what to change
   * @throws IllegalArgumentException when the id is an alias or blank
   */
  public static String requireDated(String id, String setting) {
    Objects.requireNonNull(setting, "setting");
    if (isDated(id)) {
      return id;
    }
    throw new IllegalArgumentException(
        setting
            + " must name a dated model snapshot such as gpt-4o-mini-2024-07-18; '"
            + id
            + "' is an alias. An alias is re-pointed by the vendor without notice, so a number"
            + " measured under it cannot be compared with one measured later and cannot be pinned"
            + " after the fact. Name the snapshot the alias currently resolves to.");
  }

  /**
   * The {@code model} field of a chat-completions response: the id the vendor says it served, which
   * for a dated snapshot is the same id and for an alias is whatever the pointer meant that day.
   * Empty when the response carries none.
   */
  public static String responseModel(JsonNode root) {
    var model = root == null ? null : root.path("model");
    return model == null || !model.isString() ? "" : model.asString();
  }

  /**
   * Compares the id a response reports against the id that was requested, counting a difference and
   * printing the first one. Later mismatches are counted and not printed: a vendor that has
   * re-pointed a name does so for every call, and one line plus a count on {@code /config} says
   * everything a log of thousands would.
   *
   * @return the reported id, or empty when the response carries none
   */
  public static String noteResponseModel(
      String stage, String requested, JsonNode root, AtomicInteger mismatches) {
    var reported = responseModel(root);
    if (!reported.isEmpty() && !reported.equals(requested)) {
      if (mismatches.incrementAndGet() == 1) {
        System.out.println(
            "[memory-server] "
                + stage
                + ": response model '"
                + reported
                + "' differs from the pinned '"
                + requested
                + "' — further differences are counted on /config, not printed");
      }
    }
    return reported;
  }
}
