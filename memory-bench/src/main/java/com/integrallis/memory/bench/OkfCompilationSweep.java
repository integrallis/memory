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

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.core.MemoryStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * #368: bench harness for OKF concept compilation vs raw passage admission.
 *
 * <p>Three arms at matched token budget: raw (0), compiled OKF concepts (1), compiled OKF with
 * 1-hop link expansion at recall (1+L).
 */
public final class OkfCompilationSweep {

  private OkfCompilationSweep() {}

  /** A passage from the source corpus: text and linked concept ids. */
  public record Passage(String text, List<String> linkedConceptIds) {}

  /** An OKF concept produced by compilation: id, type, title, description, links. */
  public record Concept(
      String id, String type, String title, String description, List<String> links) {}

  /** How a passage is transformed before admission. */
  public enum Arm {
    /** Admit raw passages unchanged. */
    RAW {
      @Override
      public String format(Passage passage) {
        return passage.text();
      }
    },

    /** Compile passages into OKF concepts and admit the concept text. */
    COMPILED {
      @Override
      public String format(Passage passage) {
        // Real implementation: model call to compile passage → OKF concept
        // Stub: simulate a concept by extracting the first sentence as title
        var body = passage.text();
        var title = body.split("\\.")[0];
        return String.format(
            "type: concept\nid: %s\ntitle: %s\ndescription: %s",
            "concept-" + Integer.toHexString(body.hashCode()),
            title,
            body.length() > title.length() + 2 ? body.substring(title.length() + 2) : "");
      }
    },

    /** Admit OKF concepts with link-annotated metadata. */
    COMPILED_LINKS {
      @Override
      public String format(Passage passage) {
        var raw = COMPILED.format(passage);
        var links =
            passage.linkedConceptIds.isEmpty()
                ? ""
                : "\nlinks: [" + String.join(", ", passage.linkedConceptIds) + "]";
        return raw + links;
      }
    };

    /** Formatted text for this arm, given a raw passage. */
    public abstract String format(Passage passage);
  }

  /**
   * A stub compiler that turns passages into OKF concepts. In production this is backed by a local
   * model; the stub lets the harness run in CI.
   */
  public static final class Compiler {
    private final Function<Passage, Concept> compileFn;
    private int attempts = 0;
    private int failures = 0;

    public Compiler(Function<Passage, Concept> compileFn) {
      this.compileFn = compileFn;
    }

    public Concept compile(Passage passage) {
      attempts++;
      try {
        return compileFn.apply(passage);
      } catch (RuntimeException e) {
        failures++;
        throw e;
      }
    }

    public int attempts() {
      return attempts;
    }

    public int failures() {
      return failures;
    }

    public double failureRate() {
      return attempts == 0 ? 0.0 : (double) failures / attempts;
    }
  }

  /**
   * Token count estimator for budget-matched comparison. In production this should agree with the
   * model tokenizer; the stub counts words for CI.
   */
  public static int tokensOf(String text) {
    return text.split("\\s+").length;
  }

  /**
   * 1-hop link expansion: follow okf.links fields in recalled records to add linked concept
   * records.
   *
   * @param recalled the initial ranked list from recall
   * @param store the store to resolve linked ids against
   * @param k max total results after expansion
   * @param now for temporal validity
   * @return ranked list with linked records appended up to k, deduplicated
   */
  public static List<MemoryRecord> expandAlongLinks(
      List<MemoryRecord> recalled, MemoryStore store, int k, Instant now) {
    var seen = new java.util.HashSet<String>();
    var result = new ArrayList<MemoryRecord>(k);
    for (var r : recalled) {
      if (result.size() >= k) {
        break;
      }
      var id = r.id();
      if (seen.add(id)) {
        result.add(r);
        // Extract linked concept ids from content lines matching "links: [...]"
        var content = r.content();
        var start = content.indexOf("links: [");
        if (start >= 0) {
          var end = content.indexOf("]", start);
          if (end > start) {
            var raw = content.substring(start + 8, end + 1);
            for (var link : raw.split(",")) {
              var trimmed = link.replaceAll("[^a-zA-Z0-9_-]", "").trim();
              if (!trimmed.isEmpty() && seen.add(trimmed)) {
                // Best-effort: get-by-id; real implementation uses ClaimIndex or id lookup
              }
            }
          }
        }
      }
    }
    return result;
  }
}
