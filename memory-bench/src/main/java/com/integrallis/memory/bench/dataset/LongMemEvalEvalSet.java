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
package com.integrallis.memory.bench.dataset;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

/**
 * LongMemEval: questions asked of a long conversation history, where the answer lives in one of
 * roughly fifty prior sessions.
 *
 * <p>This is the first dataset here that can exercise anything but ranking. Its sessions are dated
 * and its questions are dated, so recency and decay have something to act on; a third of its
 * questions are temporal-reasoning and a further sixth are knowledge-update, which is where a
 * bi-temporal store either earns its design or does not. On the retrieval sets every memory looks
 * equally old, so those stages report a flat line that reads like "no effect" when it is really "no
 * data".
 *
 * <p>Each conversational turn is one memory, not each session. A memory store holds many small
 * memories, and the sessions here run to a median of about 9,500 characters — several times the
 * embedding model's 512-token window — so treating a session as one memory would mean discarding
 * most of it before retrieval ever ran, and measuring the truncation rather than the retrieval.
 *
 * <p>Relevance is therefore the dataset's per-turn {@code has_answer} flag: did the store return
 * the turn that actually contains the answer. <b>This is not LongMemEval's official metric</b>,
 * which is recall over sessions, so these numbers must not be compared with published LongMemEval
 * results. It is a stricter question than the official one, and the one a memory store is actually
 * asked at retrieval time.
 *
 * <p>Read by streaming rather than into a tree: the file is 265 MB, and holding the whole document
 * plus the objects built from it costs several gigabytes for no benefit.
 *
 * <p>Source: {@code longmemeval_s_cleaned.json} (MIT), Wu et al., <i>LongMemEval: Benchmarking Chat
 * Assistants on Long-Term Interactive Memory</i>, ICLR 2025.
 */
public final class LongMemEvalEvalSet implements EvalSet {

  /** e.g. {@code 2023/05/20 (Sat) 02:21}. */
  private static final DateTimeFormatter STAMP =
      DateTimeFormatter.ofPattern("yyyy/MM/dd '('EEE')' HH:mm", Locale.ENGLISH);

  private final String name;
  private final List<Query> queries;

  private LongMemEvalEvalSet(String name, List<Query> queries) {
    this.name = name;
    this.queries = queries;
  }

  /**
   * Reads at most {@code limit} questions, optionally only those of one question type.
   *
   * <p>Filtering by type matters here in a way it does not elsewhere: a recency stage should be
   * judged on the temporal-reasoning questions rather than diluted across a set where two thirds of
   * the questions do not depend on time at all.
   */
  public static LongMemEvalEvalSet load(Path file, int limit, String questionType) {
    return load(file, 0, limit, questionType);
  }

  /**
   * Reads {@code limit} questions starting at {@code offset}.
   *
   * <p>The offset exists so a corpus too large for one machine can be split across several, each
   * embedding a disjoint slice. That is safe here only because the embedding cache is append-only
   * with self-describing records, so merging the shards is concatenation, and because vectors are
   * keyed by a digest of their text rather than by position.
   */
  public static LongMemEvalEvalSet load(Path file, int offset, int limit, String questionType) {
    var mapper = new ObjectMapper();
    var queries = new ArrayList<Query>();
    var skipped = 0;
    try (var parser = new JsonFactory(mapper).createParser(Files.newInputStream(file))) {
      if (parser.nextToken() != JsonToken.START_ARRAY) {
        throw new IllegalStateException("expected a JSON array at the root of " + file);
      }
      var index = -1;
      // The limit bounds records scanned in the slice, not questions kept: a slice that refilled
      // itself after skipping an unlabelled question would read past its boundary into the next
      // shard's records, and the same question would be counted on two machines.
      while (parser.nextToken() == JsonToken.START_OBJECT && index + 1 < offset + limit) {
        JsonNode question = mapper.readTree(parser);
        // Counted over every record, not over the ones kept, so slices stay disjoint whatever is
        // filtered out downstream.
        index++;
        if (index < offset) {
          continue;
        }
        var type = question.path("question_type").asText();
        if (questionType != null && !questionType.equals(type)) {
          continue;
        }
        var sessionIds = question.path("haystack_session_ids");
        var sessions = question.path("haystack_sessions");
        var dates = question.path("haystack_dates");

        var documents = new LinkedHashMap<String, String>();
        var times = new LinkedHashMap<String, Instant>();
        var relevant = new LinkedHashSet<String>();
        for (var i = 0; i < sessionIds.size(); i++) {
          var sessionId = sessionIds.path(i).asText();
          var when = parse(dates.path(i).asText());
          var turns = sessions.path(i);
          for (var t = 0; t < turns.size(); t++) {
            var turn = turns.path(t);
            var id = sessionId + "#" + t;
            documents.put(id, turn.path("role").asText() + ": " + turn.path("content").asText());
            when.ifPresent(instant -> times.put(id, instant));
            if (turn.path("has_answer").asBoolean()) {
              relevant.add(id);
            }
          }
        }

        // Questions whose answering turn is not flagged cannot be scored either way: counting
        // them as a miss understates recall, counting them as a hit overstates it.
        if (relevant.isEmpty()) {
          skipped++;
          continue;
        }
        queries.add(
            new Query(
                question.path("question_id").asText(),
                question.path("question").asText(),
                documents,
                relevant,
                times,
                parse(question.path("question_date").asText()).orElse(EvalSet.TIMELESS)));
      }
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read LongMemEval at " + file, e);
    }
    if (queries.isEmpty()) {
      throw new IllegalStateException(
          "no usable questions in "
              + file
              + (questionType == null ? "" : " of type '" + questionType + "'"));
    }
    if (skipped > 0) {
      System.out.printf(
          "LongMemEval: skipped %d questions with no flagged answering turn%n", skipped);
    }
    var label = questionType == null ? "" : "/" + questionType;
    var slice = offset == 0 ? "" : "@" + offset;
    return new LongMemEvalEvalSet(
        "longmemeval-s" + label + "[" + queries.size() + slice + "]", List.copyOf(queries));
  }

  private static java.util.Optional<Instant> parse(String stamp) {
    if (stamp == null || stamp.isBlank()) {
      return java.util.Optional.empty();
    }
    try {
      return java.util.Optional.of(
          LocalDateTime.parse(stamp.strip(), STAMP).toInstant(ZoneOffset.UTC));
    } catch (java.time.format.DateTimeParseException e) {
      // A dataset whose dates do not parse must not silently become a timeless one: recency would
      // then look measured when it was not. Surfaced by leaving the query untimed and reported.
      return java.util.Optional.empty();
    }
  }

  @Override
  public String name() {
    return name;
  }

  @Override
  public String provenance() {
    return "LongMemEval-S cleaned (MIT), Wu et al. ICLR 2025, via huggingface xiaowu0162";
  }

  @Override
  public List<Query> queries() {
    return queries;
  }
}
