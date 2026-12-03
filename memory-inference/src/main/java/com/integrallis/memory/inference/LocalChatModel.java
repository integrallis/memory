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

import com.integrallis.models.api.SamplingOptions;
import com.integrallis.models.runtime.chat.ChatMessage;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import org.modeljars.ModelJarRuntime;
import org.modeljars.ModelJars;

/**
 * A local text-generation model from ModelJars, as the system-plus-user completion the memory's
 * extractors and summarizer need (#134): no hosted call, no key, no network after the artifact is
 * resolved.
 *
 * <p>Opened through {@link ModelJars#openRuntime(String)}, so the artifact is the qualified one and
 * the prompt is rendered with the chat template its qualification proved. Decoding is greedy
 * (temperature 0) so a memory extracted twice from the same text is the same memory. Calls are
 * serialized: one loaded model, one context, reset per call.
 *
 * <p><b>Context bound.</b> The pure-Java backend sizes a session's key and value cache to the
 * model's native context unless {@value #MAX_CONTEXT_PROPERTY} is set ({@code
 * PureJavaBackend.runtimeContextLength}, models 0.5.12). For Qwen3.5 that is 262,144 tokens, and
 * opening the 4B model under an 8 GB heap fails with {@link OutOfMemoryError} (models#357).
 * ModelJars 0.1.76 cannot bound it per runtime: {@code ModelLoadOptions} carries only {@code
 * backend}, {@code offline} and {@code cacheDirectory}. Until it can, a deployment of such a model
 * passes the JVM property, for example {@code -Dmodels.purejava.maxContextLength=8192}, which is
 * what #134's S1 measurements ran under (amendment A6). An open or a session that runs out of heap
 * is rethrown as an {@link IllegalStateException} naming that property.
 */
public final class LocalChatModel implements ChatReplay.Recordable, AutoCloseable {

  /** The prefix a configured model id carries to select a local ModelJars model. */
  public static final String PREFIX = "modeljars:";

  /**
   * The JVM-global property that bounds a pure-Java session's context (models#357); there is no
   * per-runtime equivalent in ModelJars 0.1.76.
   */
  public static final String MAX_CONTEXT_PROPERTY = "models.purejava.maxContextLength";

  // A reasoning model may emit its scratchpad even under a no-think template; it is not output.
  private static final Pattern THINKING = Pattern.compile("(?s)^\\s*<think>.*?</think>\\s*");

  private final String coordinate;
  private final ModelJarRuntime runtime;
  private final AtomicInteger calls = new AtomicInteger();
  private final AtomicInteger strippedThinking = new AtomicInteger();
  private volatile Usage lastUsage;

  /**
   * Where one completion's time went.
   *
   * @param promptTokens tokens prefilled
   * @param completionTokens tokens generated
   * @param prefillMs prefill wall time
   * @param decodeMs decode wall time
   */
  public record Usage(int promptTokens, int completionTokens, long prefillMs, long decodeMs) {

    /** Generated tokens per second of decode. */
    public double decodeTokensPerSecond() {
      return decodeMs == 0 ? 0 : completionTokens * 1000.0 / decodeMs;
    }
  }

  private final int batch;
  private final Object serial = new Object();

  private LocalChatModel(String coordinate, ModelJarRuntime runtime, int batch) {
    this.coordinate = coordinate;
    this.runtime = runtime;
    this.batch = batch;
  }

  /**
   * Opens the model a configured id names: {@code modeljars:<marker coordinate>} or the bare
   * coordinate.
   */
  public static LocalChatModel open(String configured) {
    return open(configured, 1);
  }

  /**
   * Opens the model with up to {@code batch} concurrent completions sharing one continuous-batching
   * scheduler. {@code 1} serializes completions on one context, which is what an unmeasured model
   * gets: ModelJars documents batching gains for some models and regressions for others, so a batch
   * size is a measured choice per model and machine, never a default.
   */
  public static LocalChatModel open(String configured, int batch) {
    Objects.requireNonNull(configured, "configured");
    if (batch < 1) {
      throw new IllegalArgumentException("batch must be at least 1: " + batch);
    }
    var coordinate =
        configured.startsWith(PREFIX) ? configured.substring(PREFIX.length()) : configured;
    if (coordinate.isBlank()) {
      throw new IllegalArgumentException("a local model needs a ModelJars marker coordinate");
    }
    ModelJarRuntime runtime;
    try {
      runtime =
          batch == 1
              ? ModelJars.openRuntime(coordinate)
              : ModelJars.openRuntime(
                  org.modeljars.ModelJar.of(coordinate),
                  com.integrallis.models.runtime.ContinuousBatchingOptions.builder()
                      .maximumBatchSize(batch)
                      .maximumQueuedRequests(Math.max(64, batch * 4))
                      .maximumPrefillChunkTokens(128)
                      .build());
    } catch (OutOfMemoryError e) {
      throw outOfHeap("opening", coordinate, e);
    }
    return new LocalChatModel(coordinate, runtime, batch);
  }

  /**
   * The failure a session sized to a long native context produces (models#357), turned into one
   * that says what to set. Thrown rather than logged: a stage that cannot open must stop the
   * server, not run without its model.
   */
  static IllegalStateException outOfHeap(String doing, String coordinate, OutOfMemoryError e) {
    var configured = System.getProperty(MAX_CONTEXT_PROPERTY);
    return new IllegalStateException(
        "ran out of Java heap "
            + doing
            + " the local model "
            + coordinate
            + " (max heap "
            + Runtime.getRuntime().maxMemory() / (1024 * 1024)
            + " MiB, -D"
            + MAX_CONTEXT_PROPERTY
            + "="
            + (configured == null ? "unset, so the model's full native context" : configured)
            + "). A long-context model such as Qwen3.5 allocates its whole native context per"
            + " session unless the JVM property -D"
            + MAX_CONTEXT_PROPERTY
            + " bounds it, e.g. -D"
            + MAX_CONTEXT_PROPERTY
            + "=8192 (models#357); ModelJars 0.1.76 has no per-runtime bound. Set it, or give"
            + " the JVM more heap.",
        e);
  }

  /** Whether a configured model id selects a local ModelJars model. */
  public static boolean isLocal(String configured) {
    return configured != null && configured.startsWith(PREFIX);
  }

  @Override
  public String id() {
    return PREFIX + coordinate;
  }

  /**
   * {@code modeljars/<backend> template=<chat template>}, both read from the qualification
   * ModelJars selected the runtime by, not from configuration.
   */
  @Override
  public String route() {
    var qualification = runtime.executionQualification();
    return "modeljars/" + qualification.backend() + " template=" + qualification.promptTemplate();
  }

  /**
   * The artifact this runtime verified and the backend and template its qualification selected, for
   * a chat replay recording ({@link ChatReplay}): the descriptor's SHA-256 of the weights, or the
   * qualification's when the descriptor carries none.
   */
  @Override
  public ChatReplay.Provenance provenance() {
    var qualification = runtime.executionQualification();
    return new ChatReplay.Provenance(
        coordinate,
        runtime.descriptor().sha256().orElse(qualification.artifactSha256()),
        qualification.backend(),
        qualification.promptTemplate());
  }

  @Override
  public String complete(String system, String user, int maxTokens) {
    if (batch == 1) {
      synchronized (serial) {
        return generate(system, user, maxTokens);
      }
    }
    return generate(system, user, maxTokens);
  }

  @Override
  public java.util.List<String> completeBatch(
      String system, java.util.List<String> users, int maxTokens) {
    var results = new java.util.ArrayList<String>(users.size());
    if (batch == 1) {
      synchronized (serial) {
        for (String user : users) {
          results.add(generate(system, user, maxTokens));
        }
      }
    } else {
      for (String user : users) {
        results.add(generate(system, user, maxTokens));
      }
    }
    return results;
  }

  private String generate(String system, String user, int maxTokens) {
    calls.incrementAndGet();
    var prompt =
        runtime.chatTemplate().render(List.of(ChatMessage.system(system), ChatMessage.user(user)));
    var options =
        SamplingOptions.builder()
            .temperature(0)
            .maxTokens(maxTokens > 0 ? maxTokens : 1024)
            .build();
    String text;
    try (var session = runtime.openGenerationSession()) {
      text = session.generate(prompt, options);
      var m = session.lastGenerationMetrics();
      lastUsage =
          new Usage(
              m.usage().promptTokens(),
              m.usage().completionTokens(),
              m.prefill().toMillis(),
              m.decode().toMillis());
    } catch (OutOfMemoryError e) {
      throw outOfHeap("running a session on", coordinate, e);
    }
    var thinking = THINKING.matcher(text);
    if (thinking.find()) {
      strippedThinking.incrementAndGet();
      text = text.substring(thinking.end());
    }
    return text;
  }

  /**
   * The last completion's generation metrics (prefill and decode time, token counts), for a probe
   * that must say where its time went; empty before the first call.
   */
  public java.util.Optional<Usage> lastUsage() {
    return java.util.Optional.ofNullable(lastUsage);
  }

  /** The configured batch size: 1 when completions are serialized. */
  public int batch() {
    return batch;
  }

  /** Completions served so far. */
  public int calls() {
    return calls.get();
  }

  /** Completions that began with a reasoning block, which was removed from the output. */
  public int strippedThinking() {
    return strippedThinking.get();
  }

  @Override
  public void close() {
    runtime.close();
  }

  /** Counts tokens in {@code text} using the model's own tokenizer (#21). */
  @Override
  public int tokenCount(String text) {
    return runtime.tokenizer().encode(java.util.Objects.requireNonNull(text, "text")).length;
  }
}
