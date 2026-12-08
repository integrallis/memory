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

import com.integrallis.memory.api.security.Principal;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * The effective settings of one invocation and where each came from.
 *
 * <p>Precedence, highest first: a flag, an environment variable, the selected profile, a default.
 * The backend is chosen as a unit: the highest source that names {@code store} or {@code server}
 * decides the mode, and a lower source naming the other is reported as overridden rather than
 * silently mixed in. One source naming both is a usage error.
 *
 * <p>The retrieval settings ({@link RetrievalOptions}: fusion, rerank and its two gates) resolve
 * the same way. In embedded mode an unset one takes memory-server's default; in remote mode it
 * stays unset, because the server applies its own, and one given is checked against the server.
 *
 * @param values every setting's value, in reporting order; an unset setting maps to null
 * @param sources where each value came from, in the same order
 * @param setBy every source that sets each retrieval setting, the winning one first; a key no
 *     source sets is absent
 * @param invalid each invalid retrieval setting's refusal, naming the setting and its source; its
 *     value stays as given. Only the commands that recall are refused ({@link #requireRetrieval}),
 *     and {@code config} reports these (#626)
 */
public record Settings(
    Map<String, String> values,
    Map<String, String> sources,
    Map<String, List<String>> setBy,
    Map<String, CliException> invalid) {

  /** The connection and output settings in reporting order, each with its environment variable. */
  static final Map<String, String> VARIABLES = variables();

  /** The variable that selects a profile when no {@code --profile} flag is given. */
  static final String PROFILE_VARIABLE = "MEMORY_PROFILE";

  /** Where an embedded store lives when nothing names one: {@code <home>/store}. */
  static final String DEFAULT_STORE = "store";

  /** The tenant used when nothing names one, the same default namespace the server uses. */
  static final String DEFAULT_TENANT = "default";

  private static final String FLAG = "flag";
  private static final String ENV = "env";
  private static final String UNSET = "unset";

  public Settings {
    values = Collections.unmodifiableMap(new LinkedHashMap<>(values));
    sources = Collections.unmodifiableMap(new LinkedHashMap<>(sources));
    var copied = new LinkedHashMap<String, List<String>>();
    setBy.forEach((key, list) -> copied.put(key, List.copyOf(list)));
    setBy = Collections.unmodifiableMap(copied);
    invalid = Collections.unmodifiableMap(new LinkedHashMap<>(invalid));
  }

  /** Settings whose retrieval settings each come from one source, the one {@code sources} names. */
  public Settings(Map<String, String> values, Map<String, String> sources) {
    this(values, sources, Map.of(), Map.of());
  }

  /**
   * Refuses a command that recalls while a retrieval setting is invalid (#626, owner decision
   * 2026-12-08): every invalid setting is named, with its source and why. A command that does not
   * recall never calls this, so it runs.
   *
   * @throws CliException usage, or error for the native image's rerank refusal
   */
  void requireRetrieval() {
    if (invalid.isEmpty()) {
      return;
    }
    if (invalid.size() == 1) {
      throw invalid.values().iterator().next();
    }
    var code =
        invalid.values().stream()
            .map(CliException::exitCode)
            .filter(c -> c != ExitCode.USAGE)
            .findFirst()
            .orElse(ExitCode.USAGE);
    throw new CliException(
        code, String.join("; ", invalid.values().stream().map(Throwable::getMessage).toList()));
  }

  private static Map<String, String> variables() {
    var variables = new LinkedHashMap<String, String>();
    for (var key : List.of("store", "server", "tenant", "user", "agent", "output")) {
      variables.put(key, "MEMORY_" + key.toUpperCase(Locale.ROOT));
    }
    return Collections.unmodifiableMap(variables);
  }

  /** {@code embedded} or {@code remote}. */
  public String mode() {
    return values.get("mode");
  }

  /** The embedded store directory, absolute, when the mode is embedded. */
  public Optional<Path> store() {
    return Optional.ofNullable(values.get("store")).map(Path::of);
  }

  /** The server's base URL, when the mode is remote. */
  public Optional<URI> server() {
    return Optional.ofNullable(values.get("server")).map(URI::create);
  }

  /** The tenant every scope carries. */
  public String tenant() {
    return values.get("tenant");
  }

  /** The user the CLI acts for. */
  public String user() {
    return values.get("user");
  }

  /** The agent acting for the user, if the CLI acts as one. */
  public Optional<String> agent() {
    return Optional.ofNullable(values.get("agent"));
  }

  /** The output format. */
  public OutputFormat output() {
    return OutputFormat.parse(values.get("output"));
  }

  /**
   * The principal every backend call is made as: the user in the tenant, or the agent acting for
   * that user. Built with the library's own factories, so its rules (no blank id or tenant) hold
   * here exactly as they do on every other surface.
   */
  public Principal principal() {
    return agent()
        .map(agent -> Principal.agent(agent, tenant(), user()))
        .orElseGet(() -> Principal.user(user(), tenant()));
  }

  /** The principal described for a person. */
  static String describe(Principal principal) {
    var tenant = " in tenant " + principal.tenantId();
    return switch (principal.type()) {
      case AGENT ->
          "agent " + principal.id() + " for user " + principal.actsFor().iterator().next() + tenant;
      default -> principal.type().name().toLowerCase(Locale.ROOT) + " " + principal.id() + tenant;
    };
  }

  /** Where an unset retrieval setting comes from in remote mode. */
  static final String SERVERS_OWN = "unset: the server's own setting applies";

  /** The environment variable of a setting: a connection or output setting, or a retrieval one. */
  private static String variableOf(String key) {
    var variable = VARIABLES.get(key);
    return variable != null ? variable : RetrievalOptions.VARIABLES.get(key);
  }

  /**
   * The flags given on the command line; null where a flag was not given.
   *
   * @param profile {@code --profile}
   * @param store {@code --store}
   * @param server {@code --server}
   * @param tenant {@code --tenant}
   * @param user {@code --user}
   * @param agent {@code --agent}
   * @param output {@code -o}
   * @param insecureToken {@code --insecure-token}; not a setting, so never saved to a profile
   * @param fusion {@code --fusion}
   * @param rerank {@code --rerank}, {@code true} or {@code false}
   * @param difficultyGate {@code --rerank-difficulty-gate}
   * @param intentGate {@code --intent-gate}
   */
  record Flags(
      String profile,
      String store,
      String server,
      String tenant,
      String user,
      String agent,
      String output,
      boolean insecureToken,
      String fusion,
      String rerank,
      String difficultyGate,
      String intentGate) {

    /** The connection settings given as flags, keyed as a profile keys them. */
    SortedMap<String, String> connection() {
      var given = new TreeMap<String, String>();
      putIfGiven(given, "store", store);
      putIfGiven(given, "server", server);
      putIfGiven(given, "tenant", tenant);
      putIfGiven(given, "user", user);
      putIfGiven(given, "agent", agent);
      return given;
    }

    /** The retrieval settings given as flags, keyed as a profile keys them (#468). */
    SortedMap<String, String> retrieval() {
      var given = new TreeMap<String, String>();
      putIfGiven(given, RetrievalOptions.FUSION, fusion);
      putIfGiven(given, RetrievalOptions.RERANK, rerank);
      putIfGiven(given, RetrievalOptions.GATE, difficultyGate);
      putIfGiven(given, RetrievalOptions.INTENT, intentGate);
      return given;
    }

    private Map<String, String> all() {
      var given = new LinkedHashMap<String, String>(connection());
      putIfGiven(given, "output", output);
      given.putAll(retrieval());
      return given;
    }

    private static void putIfGiven(Map<String, String> into, String key, String value) {
      if (value != null) {
        into.put(key, value);
      }
    }
  }

  private record Layer(String source, Map<String, String> values) {}

  /**
   * Resolves the settings of one invocation.
   *
   * @param flags the flags given
   * @param env the process environment
   * @param profiles the profile store
   * @return the settings
   * @throws CliException usage for an invalid or conflicting value, not found for a named profile
   *     that does not exist
   */
  static Settings resolve(Flags flags, CliEnvironment env, Profiles profiles) {
    var values = new LinkedHashMap<String, String>();
    var sources = new LinkedHashMap<String, String>();

    String profile = null;
    var profileSource = UNSET;
    var fromEnv = env.variables().get(PROFILE_VARIABLE);
    var current = profiles.current();
    if (flags.profile() != null) {
      profile = flags.profile();
      profileSource = FLAG;
    } else if (fromEnv != null && !fromEnv.isBlank()) {
      profile = fromEnv.strip();
      profileSource = "env " + PROFILE_VARIABLE;
    } else if (current.isPresent()) {
      profile = current.get();
      profileSource = "current profile";
    }
    values.put("profile", profile);
    sources.put("profile", profileSource);

    var layers = new ArrayList<Layer>();
    layers.add(new Layer(FLAG, flags.all()));
    var environment = new LinkedHashMap<String, String>();
    java.util.function.BiConsumer<String, String> fromEnvironment =
        (key, variable) -> {
          var value = env.variables().get(variable);
          if (value != null && !value.isBlank()) {
            environment.put(key, value);
          }
        };
    VARIABLES.forEach(fromEnvironment);
    RetrievalOptions.VARIABLES.forEach(fromEnvironment);
    layers.add(new Layer(ENV, environment));
    if (profile != null) {
      layers.add(new Layer("profile " + profile, profiles.read(profile)));
    }

    resolveBackend(layers, env, values, sources);
    for (var key : List.of("tenant", "user", "agent", "output")) {
      var found = layers.stream().filter(l -> l.values().containsKey(key)).findFirst();
      if (found.isPresent()) {
        values.put(key, found.get().values().get(key));
        sources.put(key, sourceOf(found.get(), key));
      } else {
        values.put(key, defaultOf(key, env));
        sources.put(key, defaultSourceOf(key));
      }
    }

    var embedded = values.get("mode").equals("embedded");
    var setBy = new LinkedHashMap<String, List<String>>();
    for (var key : RetrievalOptions.VARIABLES.keySet()) {
      var setting = layers.stream().filter(l -> l.values().containsKey(key)).toList();
      if (!setting.isEmpty()) {
        setBy.put(key, setting.stream().map(l -> sourceOf(l, key)).toList());
      }
      var found = setting.stream().findFirst();
      if (found.isPresent()) {
        values.put(key, found.get().values().get(key));
        sources.put(key, sourceOf(found.get(), key));
      } else {
        values.put(key, embedded ? RetrievalOptions.DEFAULTS.get(key) : null);
        sources.put(key, embedded ? "default" : SERVERS_OWN);
      }
    }

    validate(values);
    var invalid = RetrievalOptions.problems(values, sources, embedded);
    values.put("principal", describe(new Settings(values, sources).principal()));
    sources.put("principal", "derived from tenant, user and agent");
    return new Settings(values, sources, setBy, invalid);
  }

  private static String sourceOf(Layer layer, String key) {
    return layer.source().equals(ENV) ? "env " + variableOf(key) : layer.source();
  }

  private static void resolveBackend(
      List<Layer> layers,
      CliEnvironment env,
      Map<String, String> values,
      Map<String, String> sources) {
    Layer chosen = null;
    for (var layer : layers) {
      var store = layer.values().containsKey("store");
      var server = layer.values().containsKey("server");
      if (store && server) {
        throw CliException.usage(
            describeLayer(layer, "store")
                + " and "
                + describeLayer(layer, "server")
                + " name two backends; give one of --store and --server");
      }
      if (store || server) {
        chosen = layer;
        break;
      }
    }
    if (chosen == null) {
      values.put("mode", "embedded");
      sources.put("mode", "default");
      values.put("store", env.home().resolve(DEFAULT_STORE).toString());
      sources.put("store", "default");
      values.put("server", null);
      sources.put("server", UNSET);
      return;
    }
    var key = chosen.values().containsKey("store") ? "store" : "server";
    var other = key.equals("store") ? "server" : "store";
    var otherSource = UNSET;
    for (var layer : layers.subList(layers.indexOf(chosen) + 1, layers.size())) {
      if (layer.values().containsKey(other)) {
        otherSource =
            "overridden: "
                + sourceOf(layer, other)
                + " named it, "
                + sourceOf(chosen, key)
                + " named --"
                + key;
        break;
      }
    }
    values.put("mode", key.equals("store") ? "embedded" : "remote");
    sources.put("mode", sourceOf(chosen, key));
    for (var name : List.of("store", "server")) {
      values.put(name, name.equals(key) ? chosen.values().get(key) : null);
      sources.put(name, name.equals(key) ? sourceOf(chosen, key) : otherSource);
    }
  }

  private static String describeLayer(Layer layer, String key) {
    return switch (layer.source()) {
      case FLAG -> "--" + key;
      case ENV -> variableOf(key);
      default -> layer.source() + " " + key;
    };
  }

  private static String defaultOf(String key, CliEnvironment env) {
    return switch (key) {
      case "tenant" -> DEFAULT_TENANT;
      case "user" -> env.osUser();
      case "output" -> OutputFormat.HUMAN.label();
      default -> null;
    };
  }

  private static String defaultSourceOf(String key) {
    return switch (key) {
      case "user" -> "default (os user)";
      case "agent" -> UNSET;
      default -> "default";
    };
  }

  private static void validate(Map<String, String> values) {
    values.put("output", OutputFormat.parse(values.get("output")).label());
    for (var key : List.of("tenant", "user", "agent")) {
      var value = values.get(key);
      if (value != null && value.isBlank()) {
        throw CliException.usage("--" + key + " must not be blank");
      }
    }
    var store = values.get("store");
    if (store != null) {
      values.put("store", absoluteStore(store).toString());
    }
    var server = values.get("server");
    if (server != null) {
      values.put("server", serverUrl(server).toString());
    }
  }

  /**
   * A store directory as an absolute, normalized path.
   *
   * @throws CliException usage when it is not a path
   */
  static Path absoluteStore(String store) {
    if (store.isBlank()) {
      throw CliException.usage("--store must not be blank");
    }
    try {
      return Path.of(store).toAbsolutePath().normalize();
    } catch (InvalidPathException e) {
      throw CliException.usage("--store is not a path: " + e.getMessage());
    }
  }

  /**
   * A server URL: http or https, with a host, and no trailing slash.
   *
   * @throws CliException usage when it is anything else
   */
  static URI serverUrl(String server) {
    try {
      var uri = new URI(server.strip());
      var scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
      if (!(scheme.equals("http") || scheme.equals("https")) || uri.getHost() == null) {
        throw CliException.usage("--server must be an http or https URL, not '" + server + "'");
      }
      var text = uri.toString();
      while (text.endsWith("/")) {
        text = text.substring(0, text.length() - 1);
      }
      return URI.create(text);
    } catch (URISyntaxException e) {
      throw CliException.usage("--server is not a URL: " + e.getMessage());
    }
  }
}
