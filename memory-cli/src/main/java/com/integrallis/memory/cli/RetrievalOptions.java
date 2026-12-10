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
package com.integrallis.memory.cli;

import com.integrallis.memory.api.inference.IntentClassifier;
import com.integrallis.memory.api.query.FusionType;
import com.integrallis.memory.api.query.RetrievalSettings;
import com.integrallis.memory.core.inference.HeuristicIntentClassifier;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.SortedMap;
import java.util.function.Supplier;

/**
 * The retrieval switches the embedded backend reaches (#468): fusion, the reranker, the difficulty
 * gate and the intent gate, named and validated as memory-server names and validates them.
 *
 * <p>Each is a setting like {@code tenant}: a global flag, an environment variable, a profile key,
 * then a default, reported by {@code config} with where it came from. The profile keys are the
 * server's property names without {@code memory.server.} ({@code retrieval.fusion}, {@code
 * rerank.enabled}, {@code rerank.difficulty-gate}, {@code retrieval.intent-gate}, {@code
 * rerank.model}, {@code rerank.over-fetch}) and the variables are the ones memory-server's {@code
 * application.yml} reads for them, so one shell can configure both. The defaults are the server's:
 * RRF, no reranker, gate 0 (off), intent gate off, the MS MARCO MiniLM-L6 cross-encoder, three
 * candidates per result. The reranker model and its over-fetch (#626) have no flag; they are set by
 * the environment or a profile.
 *
 * <p>The server's rules, applied in embedded mode as usage errors naming the setting and its
 * source: an unknown value is refused; a difficulty gate outside [0, 1] is refused; a difficulty
 * gate or the heuristic intent gate without the reranker is refused, because the gate's only effect
 * is skipping the reranker; {@code intent-gate=model} is refused, because no model-backed intent
 * classifier exists. Only the commands that recall are refused ({@link Settings#requireRetrieval});
 * {@code config} reports an invalid setting instead (#626). The server also refuses a non-default
 * fusion over a single retriever and a difficulty gate over lexical-only retrieval; the embedded
 * backend always retrieves hybrid (the CLI has no retrieval-mode setting), so neither configuration
 * can arise here.
 *
 * <p>With {@code --server} the settings are the server's to apply. A setting given in that mode is
 * an expectation, checked against the server's {@code /api/v1/config} as a #242 policy variable is
 * ({@link #check}): one that matches passes, one that does not is a usage error before the command
 * runs. The cross-setting rules are left to the server there, which enforces them on its own
 * configuration: a lone {@code --rerank-difficulty-gate 0.5} is a fair expectation of a server
 * whose reranker is on.
 *
 * @param fusion how the semantic and lexical rankings are fused
 * @param rerank whether recall reranks after fusion
 * @param difficultyGate the semantic score at or above which the reranker is skipped; 0 is off
 * @param intentGate whether the heuristic intent gate is installed
 * @param rerankModel the reranker's model, as configured ({@code modeljars:<coordinate>})
 * @param overFetch candidates fetched per result for the reranker to order
 */
record RetrievalOptions(
    FusionType fusion,
    boolean rerank,
    float difficultyGate,
    boolean intentGate,
    String rerankModel,
    int overFetch) {

  /** The fusion setting, as memory-server's {@code memory.server.retrieval.fusion}. */
  static final String FUSION = "retrieval.fusion";

  /** Whether to rerank, as memory-server's {@code memory.server.rerank.enabled}. */
  static final String RERANK = "rerank.enabled";

  /** The difficulty gate, as memory-server's {@code memory.server.rerank.difficulty-gate}. */
  static final String GATE = "rerank.difficulty-gate";

  /** The intent gate, as memory-server's {@code memory.server.retrieval.intent-gate}. */
  static final String INTENT = "retrieval.intent-gate";

  /** The reranker's model, as memory-server's {@code memory.server.rerank.model} (#626). */
  static final String MODEL = "rerank.model";

  /**
   * Candidates fetched per result for the reranker to order, as memory-server's {@code
   * memory.server.rerank.over-fetch} (#626).
   */
  static final String OVER_FETCH = "rerank.over-fetch";

  /** Each setting's environment variable, the one memory-server reads, in reporting order. */
  static final Map<String, String> VARIABLES =
      ordered(
          FUSION, "MEMORY_RETRIEVAL_FUSION",
          RERANK, "MEMORY_RERANK",
          GATE, "MEMORY_RERANK_DIFFICULTY_GATE",
          INTENT, "MEMORY_RETRIEVAL_INTENT_GATE",
          MODEL, "MEMORY_RERANK_MODEL",
          OVER_FETCH, "MEMORY_RERANK_OVERFETCH");

  /** Each setting's global flag; the reranker model and its over-fetch have none. */
  static final Map<String, String> FLAGS =
      ordered(
          FUSION, "--fusion",
          RERANK, "--rerank",
          GATE, "--rerank-difficulty-gate",
          INTENT, "--intent-gate");

  /** Each setting's default, memory-server's, normalised as a value given is. */
  static final Map<String, String> DEFAULTS =
      ordered(
          FUSION, "rrf",
          RERANK, "false",
          GATE, "0.0",
          INTENT, "off",
          // application.yml: ${MEMORY_RERANK_MODEL:modeljars:<the MiniLM-L6 marker>}.
          MODEL, RerankerSource.DEFAULT_MODEL,
          // application.yml: ${MEMORY_RERANK_OVERFETCH:3}.
          OVER_FETCH, "3");

  private static Map<String, String> ordered(String... pairs) {
    var map = new LinkedHashMap<String, String>();
    for (var i = 0; i < pairs.length; i += 2) {
      map.put(pairs[i], pairs[i + 1]);
    }
    return Collections.unmodifiableMap(map);
  }

  /** {@code --fusion}'s completion candidates. */
  static final class FusionCandidates extends ArrayList<String> {
    private static final long serialVersionUID = 1L;

    FusionCandidates() {
      super(List.of("rrf", "additive", "adaptive"));
    }
  }

  /**
   * {@code --rerank=BOOL}: the spellings memory-server's (Spring's) boolean binding accepts, the
   * same the environment variable takes. Given apart from the flag ({@code --rerank on}), picocli
   * takes the next argument as the value only when it is {@code true} or {@code false}, so that
   * {@code recall --rerank QUERY} never reads the query as the flag's value; the other spellings go
   * after {@code =}.
   */
  static final class RerankConverter implements picocli.CommandLine.ITypeConverter<Boolean> {
    @Override
    public Boolean convert(String value) {
      try {
        return bool(value, "flag " + FLAGS.get(RERANK));
      } catch (CliException invalid) {
        throw new picocli.CommandLine.TypeConversionException(invalid.getMessage());
      }
    }
  }

  /**
   * Refuses a bare {@code --rerank} followed by a boolean spelling picocli would not take as the
   * value: picocli takes a separate argument as an optional boolean value only when it is {@code
   * true} or {@code false}, so {@code recall --rerank no} read {@code no} as the query and turned
   * rerank on (#626). Such an argument is refused, naming {@code --rerank=VALUE}; any other
   * argument after the flag is left to picocli as before.
   */
  static final class RerankPreprocessor implements picocli.CommandLine.IParameterPreprocessor {
    @Override
    public boolean preprocess(
        java.util.Stack<String> args,
        picocli.CommandLine.Model.CommandSpec spec,
        picocli.CommandLine.Model.ArgSpec argSpec,
        Map<String, Object> info) {
      var attached = spec.parser().separator().equals(info.get("separator"));
      if (attached || args.isEmpty()) {
        return false;
      }
      var next = args.peek();
      // Unstripped: picocli takes exactly true or false (any case) as the value, so a padded one
      // (" false", "false\r" from a file or a CRLF script) is not the value and is refused below.
      if (next.equalsIgnoreCase("true") || next.equalsIgnoreCase("false")) {
        return false; // picocli takes these as the value itself
      }
      try {
        bool(next, "flag " + FLAGS.get(RERANK));
      } catch (CliException notABoolean) {
        return false; // the query or the next option, as before
      }
      throw new picocli.CommandLine.ParameterException(
          spec.commandLine(),
          RERANK
              + ": write "
              + FLAGS.get(RERANK)
              + "="
              + next
              + "; given as a separate argument only true or false is read as its value, so '"
              + next
              + "' would be read as the next argument, with rerank on");
    }
  }

  /** {@code --intent-gate}'s completion candidates: the values accepted. */
  static final class IntentCandidates extends ArrayList<String> {
    private static final long serialVersionUID = 1L;

    IntentCandidates() {
      super(List.of("off", "heuristic"));
    }
  }

  /**
   * Normalises and validates the retrieval settings in {@code values}, in place, and refuses the
   * first that is invalid.
   *
   * @param values the settings, keyed as {@link #VARIABLES} keys them
   * @param sources where each came from, for naming it in an error
   * @param embedded whether the settings configure a store this process opens, which also applies
   *     the rules that relate one setting to another
   * @throws CliException naming the setting and where it came from
   */
  static void validate(Map<String, String> values, Map<String, String> sources, boolean embedded) {
    var invalid = problems(values, sources, embedded);
    if (!invalid.isEmpty()) {
      throw invalid.values().iterator().next();
    }
  }

  /**
   * Normalises the valid retrieval settings in {@code values}, in place, and answers why each
   * invalid one is refused, keyed by setting; an invalid value is left as given. A value absent
   * from {@code values} (null) is left alone: in remote mode an unset setting is the server's.
   *
   * <p>Nothing is thrown here: an invalid setting refuses only the commands that recall (#626,
   * owner decision 2026-12-08, {@link Settings#requireRetrieval}), and {@code config} reports it.
   *
   * @param values the settings, keyed as {@link #VARIABLES} keys them
   * @param sources where each came from, for naming it in an error
   * @param embedded whether the settings configure a store this process opens, which also applies
   *     the rules that relate one setting to another
   * @return each invalid setting's refusal, naming the setting and where it came from, in reporting
   *     order
   */
  static Map<String, CliException> problems(
      Map<String, String> values, Map<String, String> sources, boolean embedded) {
    var invalid = new LinkedHashMap<String, CliException>();
    normalise(
        values,
        invalid,
        FUSION,
        v -> fusion(v, describe(FUSION, sources)).name().toLowerCase(Locale.ROOT));
    normalise(values, invalid, RERANK, v -> String.valueOf(bool(v, describe(RERANK, sources))));
    normalise(values, invalid, GATE, v -> String.valueOf(gate(v, describe(GATE, sources))));
    normalise(values, invalid, INTENT, v -> intent(v, describe(INTENT, sources)));
    normalise(values, invalid, MODEL, v -> model(v, describe(MODEL, sources)).configured());
    normalise(
        values,
        invalid,
        OVER_FETCH,
        v -> String.valueOf(overFetch(v, describe(OVER_FETCH, sources))));
    if (!embedded || invalid.containsKey(RERANK)) {
      return invalid;
    }
    var reranks = Boolean.parseBoolean(values.get(RERANK));
    if (reranks && inNativeImage()) {
      invalid.put(
          RERANK,
          new CliException(
              ExitCode.ERROR,
              RERANK
                  + "=true ("
                  + describe(RERANK, sources)
                  + "): the native memory binary cannot rerank. The cross-encoder runs on pure-Java"
                  + " kernels that load its weights with the Vector API from memory segments, and"
                  + " GraalVM refuses those loads beside the shared arenas the embedded store maps"
                  + " its files with (UnsupportedFeatureError at the first rerank). Use the JVM build"
                  + " (memory-cli-<version>.jar, or memory-cli's installDist) for --rerank, or"
                  + " memory-server with memory.server.rerank.enabled=true."
                  + unsetting(RERANK, sources)));
    }
    // The model and the over-fetch reach the store only with the reranker on, as on the server.
    if (reranks && !invalid.containsKey(MODEL)) {
      var model = model(values.get(MODEL), describe(MODEL, sources));
      if (model.hosted()) {
        invalid.put(
            MODEL,
            CliException.usage(
                MODEL
                    + "="
                    + model.configured()
                    + " ("
                    + describe(MODEL, sources)
                    + "): the CLI reranks in process only, with a modeljars: model; a hosted"
                    + " reranker runs on memory-server (--server)"));
      }
    }
    if (reranks
        && !invalid.containsKey(OVER_FETCH)
        && Integer.parseInt(values.get(OVER_FETCH)) < 1) {
      invalid.put(
          OVER_FETCH,
          CliException.usage(
              OVER_FETCH
                  + "="
                  + values.get(OVER_FETCH)
                  + " ("
                  + describe(OVER_FETCH, sources)
                  + ") must be at least 1: the reranker orders that many candidates per result"));
    }
    if (!reranks && !invalid.containsKey(GATE) && Float.parseFloat(values.get(GATE)) > 0.0f) {
      invalid.put(
          GATE,
          CliException.usage(
              GATE
                  + "="
                  + values.get(GATE)
                  + " ("
                  + describe(GATE, sources)
                  + ") needs "
                  + RERANK
                  + "=true ("
                  + FLAGS.get(RERANK)
                  + "): the gate only decides when to skip the reranker, so with no reranker it"
                  + " would do nothing"));
    }
    if (!reranks && !invalid.containsKey(INTENT) && "heuristic".equals(values.get(INTENT))) {
      invalid.put(
          INTENT,
          CliException.usage(
              INTENT
                  + "=heuristic ("
                  + describe(INTENT, sources)
                  + ") needs "
                  + RERANK
                  + "=true ("
                  + FLAGS.get(RERANK)
                  + "): the gate only decides when to skip the reranker, so with no reranker it"
                  + " would do nothing"));
    }
    return invalid;
  }

  private static void normalise(
      Map<String, String> values,
      Map<String, CliException> invalid,
      String key,
      java.util.function.UnaryOperator<String> normaliser) {
    var value = values.get(key);
    if (value == null) {
      return;
    }
    try {
      values.put(key, normaliser.apply(value));
    } catch (CliException refused) {
      invalid.put(key, refused);
    }
  }

  /** How to clear a refusal set by the environment: {@code unset} the variable. */
  private static String unsetting(String key, Map<String, String> sources) {
    return sources.getOrDefault(key, "").startsWith("env ")
        ? " Or unset " + VARIABLES.get(key) + " (`unset " + VARIABLES.get(key) + "` in this shell)."
        : "";
  }

  /**
   * The validated options of embedded settings.
   *
   * @param settings resolved settings in embedded mode; a retrieval setting they do not hold takes
   *     its default
   */
  static RetrievalOptions of(Settings settings) {
    var values = settings.values();
    java.util.function.Function<String, String> value =
        key -> Optional.ofNullable(values.get(key)).orElse(DEFAULTS.get(key));
    return new RetrievalOptions(
        FusionType.valueOf(value.apply(FUSION).toUpperCase(Locale.ROOT)),
        Boolean.parseBoolean(value.apply(RERANK)),
        Float.parseFloat(value.apply(GATE)),
        "heuristic".equals(value.apply(INTENT)),
        value.apply(MODEL),
        Integer.parseInt(value.apply(OVER_FETCH)));
  }

  /**
   * The options of embedded settings with each invalid setting replaced by its default and every
   * valid one kept (review of #671), for a store opened by a command that does not recall: one that
   * recalls is refused first ({@link Settings#requireRetrieval}).
   *
   * @param settings resolved settings in embedded mode
   */
  static RetrievalOptions ofValid(Settings settings) {
    if (settings.invalid().isEmpty()) {
      return of(settings);
    }
    var values = new LinkedHashMap<String, String>(settings.values());
    settings.invalid().keySet().forEach(key -> values.put(key, DEFAULTS.get(key)));
    return of(new Settings(values, settings.sources()));
  }

  /**
   * Whether this process is a GraalVM native image, by the property the image sets at run time
   * ({@code org.graalvm.nativeimage.imagecode}, {@code runtime}).
   */
  static boolean inNativeImage() {
    return "runtime".equals(System.getProperty("org.graalvm.nativeimage.imagecode"));
  }

  /** {@code base} with this fusion and difficulty gate. */
  RetrievalSettings applyTo(RetrievalSettings base) {
    return base.withFusionType(fusion).withDifficultyGateThreshold(difficultyGate);
  }

  /** The intent classifier to install, or null for none. */
  IntentClassifier intentClassifier() {
    return intentGate ? new HeuristicIntentClassifier() : null;
  }

  /**
   * The settings as memory-server's {@code /api/v1/config} reports them, under its keys: {@code
   * fusion}, {@code rerank}, {@code rerankModel} (the model's pinned id, whether or not rerank is
   * on), {@code rerankOverFetch} and {@code rerankDifficultyGate} (both blank with the reranker
   * off, as the server's) and {@code intentGate}.
   */
  Map<String, String> reported() {
    var reported = new LinkedHashMap<String, String>();
    reported.put("fusion", fusion.name().toLowerCase(Locale.ROOT));
    reported.put("intentGate", intentGate ? "heuristic" : "off");
    reported.put("rerank", String.valueOf(rerank));
    reported.put("rerankModel", pinned(rerankModel));
    reported.put("rerankOverFetch", rerank ? String.valueOf(overFetch) : "");
    reported.put("rerankDifficultyGate", rerank ? String.valueOf(difficultyGate) : "");
    return reported;
  }

  /**
   * Checks every retrieval setting given (by a flag, the environment or a profile) against what the
   * server reports, fetched once and only when one is given.
   *
   * @param settings the resolved settings in remote mode
   * @param server the server, for the message
   * @param reported the server's {@code /api/v1/config}
   * @throws CliException a usage error naming each setting the server does not confirm
   */
  static void check(Settings settings, URI server, Supplier<SortedMap<String, String>> reported) {
    // An invalid setting is not an expectation to compare: it refuses the commands that recall.
    var given =
        VARIABLES.keySet().stream()
            .filter(key -> settings.values().get(key) != null)
            .filter(key -> !settings.invalid().containsKey(key))
            .toList();
    if (given.isEmpty()) {
      return;
    }
    var config = reported.get();
    var mismatches = new ArrayList<String>();
    var refused = new ArrayList<String>();
    // A server whose reranker is off applies no over-fetch and reports it blank (its
    // ConfigController), so an over-fetch given here has nothing to differ from (review of #671).
    // Only a server that reports its reranker off is skipped: one that reports it on, or does not
    // say, and leaves the over-fetch out cannot confirm it, as for any other key (#682).
    var rerankOff = "false".equalsIgnoreCase(config.getOrDefault(configKey(RERANK), "").strip());
    for (var key : given) {
      if (key.equals(OVER_FETCH) && rerankOff) {
        continue;
      }
      var expected =
          key.equals(MODEL) ? pinned(settings.values().get(key)) : settings.values().get(key);
      var actual = serverValue(key, config);
      var named = key + "=" + expected + " (" + describe(key, settings.sources()) + ")";
      if (actual.isEmpty()) {
        mismatches.add(
            named
                + " cannot be confirmed: the server's /api/v1/config does not report "
                + configKey(key));
        refused.add(key);
      } else if (!expected.equals(actual.get())) {
        mismatches.add(
            named + ", but the server reports " + configKey(key) + " '" + actual.get() + "'");
        refused.add(key);
      }
    }
    if (!mismatches.isEmpty()) {
      throw CliException.usage(
          String.join("; ", mismatches)
              + ". With --server the retrieval settings are the server's to apply ("
              + server
              + "), so a setting given here is checked against it, and every command, config"
              + " included, is refused while one differs. "
              + remedy(refused, settings, server));
    }
  }

  /**
   * How to run without the refused settings, by every source that sets each one (the flag, the
   * environment and a profile can all set one key, and only removing it from all of them clears the
   * refusal; #626), as {@link ServerPolicyCheck} words it: drop a flag, unset a variable, or take
   * the key out of a profile; then a command that reads what the server applies.
   */
  private static String remedy(List<String> refused, Settings settings, URI server) {
    var steps = new ArrayList<String>();
    var unset = new StringBuilder();
    String profile = null;
    for (var key : refused) {
      for (var source :
          settings.setBy().getOrDefault(key, List.of(settings.sources().getOrDefault(key, "")))) {
        if (source.equals("flag")) {
          steps.add("drop " + FLAGS.get(key) + " from the command line");
        } else if (source.startsWith("env ")) {
          var variable = VARIABLES.get(key);
          steps.add("unset " + variable + " (`unset " + variable + "` in this shell)");
          unset.append(" -u ").append(variable);
        } else if (source.startsWith("profile ")) {
          profile = source.substring("profile ".length());
          steps.add(
              "take "
                  + key
                  + " out of profile "
                  + profile
                  + " (`memory profile create "
                  + profile
                  + " --force` with only the settings to keep), or use another profile");
        }
      }
    }
    var example =
        (unset.isEmpty() ? "" : "env" + unset + " ")
            + "memory --server "
            + server
            + (profile == null ? "" : " --profile <another profile>")
            + " config";
    return "To run against this server, "
        + String.join("; ", steps)
        + ". Then `"
        + example
        + "` reads the settings the server applies.";
  }

  private static String configKey(String key) {
    return switch (key) {
      case FUSION -> "fusion";
      case RERANK -> "rerank";
      case GATE -> "rerankDifficultyGate";
      case MODEL -> "rerankModel";
      case OVER_FETCH -> "rerankOverFetch";
      default -> "intentGate";
    };
  }

  /** What the server reports for {@code key}, normalised as a value given here is. */
  private static Optional<String> serverValue(String key, SortedMap<String, String> config) {
    var raw = config.get(configKey(key));
    if (raw == null) {
      return Optional.empty();
    }
    var value = raw.strip();
    return Optional.of(
        switch (key) {
          case FUSION, INTENT -> value.toLowerCase(Locale.ROOT);
          // Blank when the server's reranker is off, which is the gate off.
          case GATE -> value.isEmpty() ? "0.0" : value;
          default -> value;
        });
  }

  /** How a setting's source is named in an error: the flag, the variable, or the profile. */
  private static String describe(String key, Map<String, String> sources) {
    var source = sources.getOrDefault(key, "default");
    return source.equals("flag") ? "flag " + FLAGS.get(key) : source;
  }

  private static FusionType fusion(String value, String source) {
    return switch (value.strip().toLowerCase(Locale.ROOT)) {
      case "rrf" -> FusionType.RRF;
      case "additive" -> FusionType.ADDITIVE;
      case "adaptive" -> FusionType.ADAPTIVE;
      default ->
          throw CliException.usage(
              "unknown "
                  + FUSION
                  + " '"
                  + value
                  + "' ("
                  + source
                  + "): expected rrf, additive or adaptive");
    };
  }

  /** A boolean in the spellings memory-server's configuration accepts. */
  private static boolean bool(String value, String source) {
    return switch (value.strip().toLowerCase(Locale.ROOT)) {
      case "true", "on", "yes", "1" -> true;
      case "false", "off", "no", "0" -> false;
      default ->
          throw CliException.usage(
              RERANK
                  + " ("
                  + source
                  + ") must be true or false (or on/off, yes/no, 1/0), not '"
                  + value
                  + "'");
    };
  }

  /**
   * A model setting under memory-server's rule ({@code ModelRef.parse}, as {@code StageModels}
   * parses {@code memory.server.rerank.model}): a {@code modeljars:} or {@code openai:} prefix.
   */
  private static com.integrallis.memory.inference.ModelRef model(String value, String source) {
    try {
      return com.integrallis.memory.inference.ModelRef.parse(MODEL, value);
    } catch (IllegalArgumentException refused) {
      throw CliException.usage(MODEL + " (" + source + "): " + refused.getMessage());
    }
  }

  /**
   * The id memory-server's {@code /api/v1/config} reports for a model setting ({@code
   * ConfigController.pinned}): the coordinate with its prefix when local, the vendor's id when
   * hosted.
   */
  private static String pinned(String configured) {
    var model = com.integrallis.memory.inference.ModelRef.parse(MODEL, configured);
    return model.local() ? model.configured() : model.id();
  }

  /**
   * An over-fetch as Spring binds memory-server's {@code @Value int} for it ({@code
   * NumberUtils.parseNumber}, spring-core 7.1): whitespace removed, then a hexadecimal ({@code 0x},
   * {@code 0X}, {@code #}, after an optional sign) or decimal integer.
   */
  private static int overFetch(String value, String source) {
    // StringUtils.trimAllWhitespace: every Character.isWhitespace character, wherever it is.
    var trimmed =
        value
            .codePoints()
            .filter(c -> !Character.isWhitespace(c))
            .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
            .toString();
    var digits =
        trimmed.startsWith("-") || trimmed.startsWith("+") ? trimmed.substring(1) : trimmed;
    try {
      return digits.startsWith("0x") || digits.startsWith("0X") || digits.startsWith("#")
          ? Integer.decode(trimmed)
          : Integer.valueOf(trimmed);
    } catch (NumberFormatException e) {
      throw CliException.usage(
          OVER_FETCH + " (" + source + ") must be an integer of at least 1, not '" + value + "'");
    }
  }

  private static float gate(String value, String source) {
    float gate;
    try {
      gate = Float.parseFloat(value.strip());
    } catch (NumberFormatException e) {
      throw CliException.usage(
          GATE + " (" + source + ") must be a number in [0, 1] (0 is off), not '" + value + "'");
    }
    if (!(gate >= 0.0f && gate <= 1.0f)) {
      throw CliException.usage(
          GATE + " (" + source + ") must be in [0, 1] (0 is off), not " + value.strip());
    }
    return gate;
  }

  private static String intent(String value, String source) {
    var normalised = value.strip().toLowerCase(Locale.ROOT);
    return switch (normalised) {
      case "off", "heuristic" -> normalised;
      case "model" ->
          throw CliException.usage(
              INTENT
                  + "=model ("
                  + source
                  + "): no model-backed intent classifier exists yet (#391 item 3); use heuristic"
                  + " or off");
      default ->
          throw CliException.usage(
              "unknown " + INTENT + " '" + value + "' (" + source + "): expected off or heuristic");
    };
  }
}
