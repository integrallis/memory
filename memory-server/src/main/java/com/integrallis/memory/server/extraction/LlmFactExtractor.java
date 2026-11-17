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
package com.integrallis.memory.server.extraction;

import com.integrallis.memory.api.inference.FactExtractor;
import com.integrallis.memory.api.inference.PredicateResolver;
import com.integrallis.memory.server.ModelSnapshots;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import tools.jackson.databind.ObjectMapper;

/**
 * Fact extraction with a hosted model, in a line format rather than JSON.
 *
 * <p>Line-oriented output degrades per line: a malformed line is skipped and the rest of the
 * document still yields its facts, where a malformed JSON document yields nothing. That mattered
 * enough in this project's extraction work to be worth repeating here.
 *
 * <p>Subjects and predicates are normalised — trimmed, lowercased, spaces to hyphens — because
 * contradiction detection compares them literally: "Roy Rogers"/"roy rogers" naming the same person
 * must produce the same key or the later claim will not supersede the earlier one, which is the
 * whole point of extracting facts.
 */
public final class LlmFactExtractor implements FactExtractor {

  private static final java.util.regex.Pattern LIST_ORDINAL =
      java.util.regex.Pattern.compile("^\\s*\\d+\\.\\s+");

  private static final String INSTRUCTION =
      """
      Extract every factual claim in the text as one line each, in exactly this format:

      subject | predicate | cardinality | object | sentence

      Rules:
      - subject: the ENTITY the claim is about, never a phrase describing a relation. Write the thing itself and put the relation in the predicate. A subject that reads "the <property> of <entity>" is always wrong: the subject is <entity> and the predicate is <property>. Two claims about the same property of the same entity must produce the same subject and predicate, or a later claim cannot correct an earlier one.
      - predicate: the property being asserted, as a BARE noun phrase (spouse, birthplace,\
       employer, capital, position, director, author). Never prefix it with is/was/has/are.\
       Never suffix it with of/to. Never pad it with a type word: write "birthplace", not\
       "born-in-the-city-of". Where a relation has a direction, keep the word that names the\
       role: "founded-by" for a person, "founded-in" for a place — these are different claims.\
       Prefer the shortest form that still names the role.\
      - predicate, continued: it must name the SPECIFIC relation and never a vague connector.\
       Never use: associated, associated-with, affiliated, affiliated-with, related, related-to,\
       connected, linked, involved, part-of, is, has. If the text says a club is associated with\
       football, the relation is "sport". If it says someone is affiliated with a church, the\
       relation is "religion". If it says a newspaper was created in a country, the relation is\
       "country". Ask what KIND of link it is and name that; a connector that would fit any two\
       things carries no information and cannot be reasoned over.\
      - predicate, continued: the relation belongs in the predicate and never in the object.\
       "sport-of-association-football" as an object is always wrong: the predicate is "sport" and\
       the object is "association football". Likewise the subject: a subject reading\
       "current-head-of-state-in-albania" is wrong — the subject is "Albania" and the predicate\
       is "head-of-state".
      - cardinality: "one" if the subject can have only one such value at a time (employer, spouse, birthplace, capital, current position), "many" if it can have several (languages, skills, children, hobbies). This decides whether a later claim replaces this one, so an addition is never mistaken for a correction.
      - object: the asserted value
      - sentence: the claim as one readable sentence
      - One line per claim. No numbering, no commentary, no blank lines.
      - Always assert in the same direction: the entity that owns the property is the subject. Never invert a relation to make the value the subject.
      - Extract only what the text asserts. Never add knowledge of your own, and never correct\
       the text when it disagrees with what you believe: the text is the truth here.
      - If the text asserts nothing factual, output nothing at all.
      """;

  private static final String SALIENT_TAIL =
      """
      - Extract only what is worth remembering later. Greetings, chit-chat, and filler contain
        nothing; if the text holds no salient facts, output nothing at all.
      """;

  /** Appended when the scope already uses relations: the list goes between head and tail. */
  private static final String KNOWN_HEAD =
      "\n      - predicate, continued: this memory already uses these relation names: ";

  private static final String KNOWN_TAIL =
      ". Reuse one exactly when it names the same relation as the claim you are"
          + " writing, so a later claim can correct an earlier one. Introduce a new name"
          + " only for a relation genuinely absent from that list.";

  /**
   * SHA-256 of the instruction template (#55): the fixed instruction, then the known-relations
   * clause with its list replaced by a placeholder. The list itself is the scope's own data and
   * differs per call; the wording around it is configuration, and an edit to either half changes
   * what extraction produces, so both are in the hash.
   */
  static final String INSTRUCTION_SHA256 =
      com.integrallis.memory.api.provenance.Construction.sha256(
          INSTRUCTION + "\u0000" + KNOWN_HEAD + "{knownPredicates}" + KNOWN_TAIL);

  private final HttpClient client =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();
  private final ObjectMapper mapper = new ObjectMapper();
  private final String model;
  private final String key;
  private final PredicateResolver predicates;
  private final URI endpoint;
  private final int maxOutputTokens;
  private final boolean failOnError;
  private final com.integrallis.memory.api.extraction.ExtractionSalience salience;
  // What the vendor said it served, kept beside what was asked for. Empty until the first response.
  private volatile String resolvedModel = "";
  private final AtomicInteger responseModelMismatches = new AtomicInteger();
  private final AtomicInteger callFailures = new AtomicInteger();
  private final AtomicInteger calls = new AtomicInteger();

  public LlmFactExtractor(String model) {
    this(model, PredicateResolver.morphologyOnly());
  }

  public LlmFactExtractor(String model, PredicateResolver predicates) {
    this(model, predicates, System.getProperties(), System.getenv());
  }

  public LlmFactExtractor(
      String model,
      PredicateResolver predicates,
      com.integrallis.memory.api.extraction.ExtractionSalience salience) {
    this(model, predicates, System.getProperties(), System.getenv(), salience);
  }

  /**
   * Explicit settings make transport tests independent of the developer's environment and keys.
   *
   * @param model the vendor's dated snapshot id, without the {@code openai:} prefix (#201)
   * @param predicates how a written predicate becomes the key claims are compared on
   * @param properties {@code memory.facts.base-url}, {@code memory.facts.max-output-tokens} and
   *     {@code memory.facts.fail-on-error}
   * @param environment {@code OPENAI_API_KEY} and {@code OPENAI_BASE_URL}
   */
  public LlmFactExtractor(
      String model,
      PredicateResolver predicates,
      Properties properties,
      Map<String, String> environment) {
    this(
        model,
        predicates,
        properties,
        environment,
        com.integrallis.memory.api.extraction.ExtractionSalience.ALL);
  }

  public LlmFactExtractor(
      String model,
      PredicateResolver predicates,
      Properties properties,
      Map<String, String> environment,
      com.integrallis.memory.api.extraction.ExtractionSalience salience) {
    // Counted before anything can refuse: the count is of attempts to build a hosted client.
    com.integrallis.memory.server.HostedModels.constructing();
    // Checked before anything else: a configuration that names an alias is wrong regardless of
    // the environment it runs in, and the message should say so rather than complain about keys.
    this.model = ModelSnapshots.requireDated(model, "memory.server.facts.model");
    this.predicates = java.util.Objects.requireNonNull(predicates, "predicates");
    this.key = environment.get("OPENAI_API_KEY");
    if (key == null || key.isBlank()) {
      throw new IllegalStateException("OPENAI_API_KEY is not set; fact extraction cannot run");
    }
    this.endpoint =
        com.integrallis.memory.server.HostedModels.chatCompletions(
            properties.getProperty(
                "memory.facts.base-url",
                environment.getOrDefault(
                    "OPENAI_BASE_URL",
                    com.integrallis.memory.server.HostedModels.DEFAULT_BASE_URL)),
            "Fact extraction");
    var configuredCap = properties.getProperty("memory.facts.max-output-tokens");
    this.maxOutputTokens = configuredCap == null ? 0 : Integer.parseInt(configuredCap);
    if (configuredCap != null && maxOutputTokens < 1) {
      throw new IllegalArgumentException("memory.facts.max-output-tokens must be positive");
    }
    var configuredFailure = properties.getProperty("memory.facts.fail-on-error", "false");
    if (!"true".equals(configuredFailure) && !"false".equals(configuredFailure)) {
      throw new IllegalArgumentException("memory.facts.fail-on-error must be true or false");
    }
    this.failOnError = Boolean.parseBoolean(configuredFailure);
    this.salience = salience;
  }

  /** The dated snapshot id, which is what a construction record names this extractor by (#55). */
  @Override
  public String modelId() {
    return model;
  }

  /** The instruction template's digest, under the stage name {@code extractor} (#55). */
  @Override
  public Map<String, String> promptHashes() {
    return Map.of(
        "extractor",
        com.integrallis.memory.api.provenance.Construction.sha256(
            instruction(List.of(), salience)
                + "\u0000"
                + KNOWN_HEAD
                + "{knownPredicates}"
                + KNOWN_TAIL));
  }

  /** The snapshot id this extractor was configured with; always dated, by construction. */
  public String model() {
    return model;
  }

  /**
   * The model id the vendor reported on the most recent successful response, or empty before the
   * first one. For a pinned snapshot it equals {@link #model()}; a difference means the vendor
   * served something other than what was asked for, and {@link #responseModelMismatches()} counts
   * how often.
   */
  /** How many hosted calls this stage has made since the server started (W1.8, #79). */
  public int calls() {
    return calls.get();
  }

  public String resolvedModel() {
    return resolvedModel;
  }

  /** How many responses reported a model other than the pinned one. */
  public int responseModelMismatches() {
    return responseModelMismatches.get();
  }

  /**
   * How many extraction calls failed, whether or not the failure was surfaced. Under the default
   * failure policy a failed call yields no facts and the document is stored whole, so a server
   * whose model id is misspelled runs for hours as a chunks arm while reporting {@code facts=true}.
   * This count is what makes that visible from outside.
   */
  public int callFailures() {
    return callFailures.get();
  }

  @Override
  public List<Fact> extract(String text) {
    return extract(text, List.of());
  }

  @Override
  public List<Fact> extract(String text, List<String> knownPredicates) {
    if (text == null || text.isBlank()) {
      return List.of();
    }
    var body = mapper.createObjectNode();
    body.put("model", model);
    body.put("temperature", 0.0);
    if (maxOutputTokens > 0) {
      body.put("max_tokens", maxOutputTokens);
    }
    var messages = body.putArray("messages");
    var system = messages.addObject();
    system.put("role", "system");
    // Relations this memory already uses, offered as a preference and never as a closed set.
    // Extraction is stateless per document, so without this the same relation is renamed on every
    // call and two claims about one property stop sharing a key. Measured 2026-09-07: a correction
    // pair extracted as `location` six times and `located-in` three times, and supersession fired
    // on only 3 of 6 repetitions; predicates that came out stable superseded 6 of 6. A closed set
    // would be worse than the disease -- the first document would fix the schema forever -- so the
    // wording asks for reuse where the relation matches and leaves new names available.
    system.put("content", instruction(knownPredicates, salience));
    var user = messages.addObject();
    user.put("role", "user");
    user.put("content", text);

    String content;
    String failure = "transport or response decoding";
    try {
      var request =
          HttpRequest.newBuilder(endpoint)
              .header("Authorization", "Bearer " + key)
              .header("Content-Type", "application/json")
              .timeout(Duration.ofSeconds(180))
              .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
              .build();
      calls.incrementAndGet();
      var response = client.send(request, HttpResponse.BodyHandlers.ofString());
      if (response.statusCode() != 200) {
        failure = "HTTP " + response.statusCode();
        throw new IOException(failure);
      }
      var root = mapper.readTree(response.body());
      var reported =
          ModelSnapshots.noteResponseModel("fact extraction", model, root, responseModelMismatches);
      if (!reported.isEmpty()) {
        resolvedModel = reported;
      }
      var choice = root.path("choices").get(0);
      if (failOnError && "length".equals(choice.path("finish_reason").asString())) {
        failure = "output limit reached";
        throw new IOException(failure);
      }
      var returnedContent = choice.path("message").path("content");
      if (failOnError && !returnedContent.isString()) {
        failure = "response content is not a string";
        throw new IOException(failure);
      }
      content = returnedContent.asString();
    } catch (Exception e) {
      callFailures.incrementAndGet();
      if (e instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
      if (failOnError) {
        throw new IllegalStateException("Fact extraction failed: " + failure, e);
      }
      // Preserve the legacy caller's whole-text storage fallback unless explicitly disabled.
      return List.of();
    }

    return parse(content, predicates);
  }

  /**
   * The extraction instruction, with the relations this memory already uses offered for reuse.
   * Shared with {@link LocalFactExtractor} (#134), so a local model and a hosted one are asked the
   * same thing and their outputs are parsed the same way.
   */
  static String instruction(
      List<String> knownPredicates,
      com.integrallis.memory.api.extraction.ExtractionSalience salience) {
    var base =
        salience == com.integrallis.memory.api.extraction.ExtractionSalience.WORTH_REMEMBERING
            ? INSTRUCTION + SALIENT_TAIL
            : INSTRUCTION;
    return knownPredicates.isEmpty()
        ? base
        : base + KNOWN_HEAD + String.join(", ", knownPredicates) + KNOWN_TAIL;
  }

  /**
   * The facts in a model's answer: one {@code subject | predicate | cardinality | object |
   * sentence} per line.
   */
  static List<Fact> parse(String content, PredicateResolver predicates) {
    var facts = new ArrayList<Fact>();
    for (var line : content.split("\n")) {
      var parts = line.split("\\|");
      if (parts.length < 5) {
        continue; // a malformed line costs its own fact, never the document's
      }
      // A model given a numbered list may copy the line's ordinal into the subject ("0. Steve
      // Jobs"), which would key the claim on "0.-steve-jobs" and stop it ever being corrected.
      // Measured on Qwen3 1.7B, #134 S1 smoke run. An ordinal needs its period and a space, so a
      // subject that is a number ("2004 NBA Draft") is untouched.
      var subject = normalise(LIST_ORDINAL.matcher(parts[0]).replaceFirst(""));
      var predicate = predicates.resolve(parts[1]);
      // The vocabulary's declaration beats the model's per-sentence guess where it has one:
      // cardinality is a property of the relation, and guessing it wrong retires a fact that was
      // never contradicted.
      var singleValued =
          predicates
              .singleValued(parts[1])
              .orElseGet(() -> !"many".equalsIgnoreCase(parts[2].trim()));
      var object = parts[3].trim();
      var sentence = String.join("|", java.util.Arrays.copyOfRange(parts, 4, parts.length)).trim();
      if (subject.isBlank() || predicate.isBlank() || sentence.isBlank()) {
        continue;
      }
      facts.add(new Fact(subject, predicate, object, sentence, singleValued));
    }
    return List.copyOf(facts);
  }

  /**
   * Contradiction detection compares keys literally, so they must agree on spelling and case. The
   * rule is {@link com.integrallis.memory.api.inference.ClaimSubject#key}, shared with every other
   * writer of a claim key (#193).
   */
  private static String normalise(String value) {
    return com.integrallis.memory.api.inference.ClaimSubject.key(value);
  }
}
