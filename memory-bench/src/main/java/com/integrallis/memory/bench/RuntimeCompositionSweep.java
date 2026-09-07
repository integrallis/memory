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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.integrallis.models.api.SamplingOptions;
import com.integrallis.models.api.ToolSpec;
import com.integrallis.models.router.ModelCandidate;
import com.integrallis.models.router.ModelFleet;
import com.integrallis.models.router.RoutingContinuity;
import com.integrallis.models.router.RoutingPolicy;
import com.integrallis.models.router.RoutingRequest;
import com.integrallis.models.runtime.GenerationMetrics;
import com.integrallis.models.runtime.TextGenerationSession;
import com.integrallis.models.runtime.ToolCallTokenConstraints;
import com.integrallis.models.runtime.chat.ChatMessage;
import com.integrallis.models.runtime.chat.ToolCallScanner;
import com.integrallis.vectors.core.VectorRuntimeCapabilities;
import com.integrallis.vectors.core.VectorUtil;
import java.io.IOException;
import java.lang.management.BufferPoolMXBean;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import javax.management.JMException;
import javax.management.ObjectName;
import org.modeljars.ModelBackend;
import org.modeljars.ModelExecutionQualification;
import org.modeljars.ModelJar;
import org.modeljars.ModelJarRuntime;
import org.modeljars.ModelJars;
import org.modeljars.ModelLoadOptions;
import org.modeljars.ModelQualificationEnvironment;
import org.modeljars.ModelRagQualification;
import org.modeljars.ModelToolQualification;

/** Runs one isolated process arm of the small-model runtime-composition experiment. */
public final class RuntimeCompositionSweep {
  private static final String ARM_PROPERTY = "memory.bench.composition.arm";
  private static final String OUTPUT_PROPERTY = "memory.bench.composition.output";
  private static final String MAX_TOKENS_PROPERTY = "memory.bench.composition.maxTokens";
  private static final String QWEN_1_7B =
      "org.modeljars.huggingface:qwen.qwen3-1.7b-gguf.q8_0:3.0.0-q8_0.2";
  private static final String QWEN_0_6B =
      "org.modeljars.huggingface:ggml-org.qwen3-0.6b-gguf.q4_0:3.0.0-q4_0.1";
  private static final List<ToolSpec> TOOLS =
      List.of(
          new ToolSpec(
              "remember",
              "Store one durable user fact.",
              "{\"type\":\"object\",\"properties\":{\"fact\":{\"type\":\"string\"}},"
                  + "\"required\":[\"fact\"]}"),
          new ToolSpec(
              "recall",
              "Search durable user facts.",
              "{\"type\":\"object\",\"properties\":{\"query\":{\"type\":\"string\"}},"
                  + "\"required\":[\"query\"]}"));
  private static final AtomicLong OBSERVED_PEAK_RSS = new AtomicLong();

  private RuntimeCompositionSweep() {}

  public static void main(String[] args) throws IOException {
    RuntimeCompositionProtocol.Arm arm = parseArm(System.getProperty(ARM_PROPERTY, ""));
    int maxTokens = Integer.getInteger(MAX_TOKENS_PROPERTY, 128);
    if (maxTokens < 16 || maxTokens > 512) {
      throw new IllegalArgumentException(MAX_TOKENS_PROPERTY + " must be between 16 and 512");
    }
    Path output =
        Path.of(
            System.getProperty(
                OUTPUT_PROPERTY,
                "build/reports/runtime-composition/"
                    + arm.name().toLowerCase(Locale.ROOT).replace('_', '-')
                    + ".json"));
    MemorySnapshot beforeLoad = captureMemory();
    List<LoadedPart> loaded = new ArrayList<>();
    try {
      Map<String, LoadedPart> parts = new LinkedHashMap<>();
      for (var model : modelCoordinates(arm).entrySet()) {
        LoadedPart part = load(model.getKey(), model.getValue(), maxTokens);
        loaded.add(part);
        parts.put(part.id(), part);
      }
      MemorySnapshot afterLoad = captureMemory();
      var fixture = RuntimeCompositionProtocol.loadDefault();
      RuntimeCompositionProtocol.Selector selector = selector(arm, parts);
      RuntimeCompositionProtocol.Run run;
      try (var preparation = new BackgroundPrefillCoordinator(arm, parts)) {
        run = RuntimeCompositionProtocol.run(fixture, arm, parts, selector, preparation);
      }
      var report =
          new Report(
              4,
              Instant.now().toString(),
              gitOutput("rev-parse", "HEAD"),
              harnessSha256(),
              gitChanges(),
              fixture.id(),
              fixture.sha256(),
              fixture.provenance(),
              arm,
              environment(),
              beforeLoad,
              afterLoad,
              parts.values().stream().map(LoadedPart::evidence).toList(),
              run);
      Files.createDirectories(output.toAbsolutePath().normalize().getParent());
      new ObjectMapper()
          .enable(SerializationFeature.INDENT_OUTPUT)
          .writeValue(output.toAbsolutePath().normalize().toFile(), report);
      printSummary(report, output);
    } finally {
      for (int index = loaded.size() - 1; index >= 0; index--) {
        loaded.get(index).close();
      }
    }
  }

  static RuntimeCompositionProtocol.Arm parseArm(String value) {
    return switch (value.toLowerCase(Locale.ROOT)) {
      case "control" -> RuntimeCompositionProtocol.Arm.CONTROL;
      case "rung-1", "rung_1" -> RuntimeCompositionProtocol.Arm.RUNG_1;
      case "rung-2", "rung_2" -> RuntimeCompositionProtocol.Arm.RUNG_2;
      case "rung-3", "rung_3" -> RuntimeCompositionProtocol.Arm.RUNG_3;
      default ->
          throw new IllegalArgumentException(
              "Set -D"
                  + ARM_PROPERTY
                  + "=control|rung-1|rung-2|rung-3; run one arm per process so cold measurements stay"
                  + " attributable");
    };
  }

  static Map<String, String> modelCoordinates(RuntimeCompositionProtocol.Arm arm) {
    if (arm == RuntimeCompositionProtocol.Arm.RUNG_2
        || arm == RuntimeCompositionProtocol.Arm.RUNG_3) {
      Map<String, String> models = new LinkedHashMap<>();
      models.put("qwen-0.6b", QWEN_0_6B);
      models.put("qwen-1.7b", QWEN_1_7B);
      return Map.copyOf(models);
    }
    return Map.of("qwen-1.7b", QWEN_1_7B);
  }

  static RuntimeCompositionProtocol.CallMetrics toCallMetrics(
      GenerationMetrics generation, MemorySnapshot memory) {
    var cache = generation.promptCache();
    return new RuntimeCompositionProtocol.CallMetrics(
        generation.tokenization().toMillis(),
        generation.promptPreparation().toMillis(),
        generation.prefill().toMillis(),
        generation.timeToFirstToken().map(java.time.Duration::toMillis).orElse(-1L),
        generation.decode().toMillis(),
        generation.total().toMillis(),
        generation.usage().promptTokens(),
        generation.usage().completionTokens(),
        cache.supported(),
        cache.inputTokens(),
        cache.cacheReadInputTokens(),
        cache.cacheWriteInputTokens(),
        generation.decodeTokensPerSecond(),
        memory.currentRssBytes(),
        memory.peakRssBytes(),
        memory.heapUsedBytes(),
        memory.nonHeapUsedBytes(),
        memory.directBufferBytes(),
        memory.nativeReservedBytes(),
        memory.nativeCommittedBytes());
  }

  static MemorySnapshot parseLinuxProcessMemory(String status) {
    long current = statusValue(status, "VmRSS:");
    long peak = statusValue(status, "VmHWM:");
    return new MemorySnapshot(current, peak, 0, 0, 0, -1, -1);
  }

  private static LoadedPart load(String id, String coordinate, int maxTokens) {
    long started = System.nanoTime();
    ModelJarRuntime runtime =
        ModelJars.openRuntime(
            ModelJar.of(coordinate), ModelLoadOptions.builder().backend(ModelBackend.JAVA).build());
    try {
      if (!runtime.executionQualification().backend().equals("pure-java")) {
        throw new IllegalStateException(
            "requested pure Java but selected qualification backend "
                + runtime.executionQualification().backend());
      }
      TextGenerationSession session = runtime.openGenerationSession();
      return new LoadedPart(
          id, coordinate, runtime, session, maxTokens, (System.nanoTime() - started) / 1_000_000L);
    } catch (RuntimeException failure) {
      runtime.close();
      throw failure;
    }
  }

  private static RuntimeCompositionProtocol.Selector selector(
      RuntimeCompositionProtocol.Arm arm, Map<String, LoadedPart> parts) {
    if (arm != RuntimeCompositionProtocol.Arm.RUNG_2
        && arm != RuntimeCompositionProtocol.Arm.RUNG_3) {
      return ignored -> new RuntimeCompositionProtocol.Selection("qwen-1.7b", "single-model arm");
    }
    ModelFleet<LoadedPart> fleet =
        ModelFleet.<LoadedPart>builder()
            .model(candidate("qwen-0.6b", "chat"), parts.get("qwen-0.6b"))
            .model(candidate("qwen-1.7b", "tool-use"), parts.get("qwen-1.7b"))
            .policy(RoutingPolicy.BALANCED)
            .build();
    return interaction -> {
      RoutingContinuity.Builder continuity = RoutingContinuity.builder();
      parts.forEach(
          (id, part) -> {
            if (part.lastPromptTokens() > 0) {
              continuity.cachedPrefixTokens(id, part.lastPromptTokens());
            }
          });
      var request =
          RoutingRequest.builder(interaction.query())
              .taskType(interaction.taskType())
              .sessionId("memory-composition-qwen-v2")
              .build();
      var decision = fleet.decide(request, continuity.build());
      return new RuntimeCompositionProtocol.Selection(decision.modelId(), decision.explain());
    };
  }

  private static ModelCandidate candidate(String id, String tag) {
    return ModelCandidate.builder(id)
        .local(true)
        .tags(Set.of(tag))
        // Task tags make this experiment's route deterministic. Keep neutral, equal estimates so
        // the router explanation does not imply that this harness measured either candidate yet.
        .timeToFirstTokenMillis(1)
        .tokensPerSecond(1)
        .quality(Map.of(tag, 1.0))
        .build();
  }

  private static List<String> alternatives(ToolSpec tool) {
    return switch (tool.name()) {
      case "remember" ->
          List.of("{\"fact\":\"I prefer aisle seats.\"}", "{\"fact\":\"I prefer window seats.\"}");
      case "recall" ->
          List.of("{\"query\":\"seat preference\"}", "{\"query\":\"workspace preference\"}");
      default -> List.of();
    };
  }

  private static MemorySnapshot captureMemory() {
    var memory = ManagementFactory.getMemoryMXBean();
    long direct =
        ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class).stream()
            .filter(pool -> pool.getName().equals("direct"))
            .mapToLong(BufferPoolMXBean::getMemoryUsed)
            .sum();
    MemorySnapshot process = processMemory();
    long current = process.currentRssBytes();
    if (current >= 0) {
      OBSERVED_PEAK_RSS.accumulateAndGet(current, Math::max);
    }
    long peak = Math.max(process.peakRssBytes(), OBSERVED_PEAK_RSS.get());
    long[] nativeMemory = nativeMemoryTotals();
    return new MemorySnapshot(
        current,
        peak,
        memory.getHeapMemoryUsage().getUsed(),
        memory.getNonHeapMemoryUsage().getUsed(),
        direct,
        nativeMemory[0],
        nativeMemory[1]);
  }

  private static MemorySnapshot processMemory() {
    long pid = ProcessHandle.current().pid();
    Path status = Path.of("/proc", Long.toString(pid), "status");
    if (Files.isRegularFile(status)) {
      try {
        return parseLinuxProcessMemory(Files.readString(status, StandardCharsets.UTF_8));
      } catch (IOException ignored) {
        return MemorySnapshot.unavailable();
      }
    }
    if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac")) {
      long resident = currentMacResidentBytes(pid);
      return new MemorySnapshot(resident, resident, 0, 0, 0, -1, -1);
    }
    return MemorySnapshot.unavailable();
  }

  private static long currentMacResidentBytes(long pid) {
    try {
      Process process = new ProcessBuilder("ps", "-o", "rss=", "-p", Long.toString(pid)).start();
      String value =
          new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
      return process.waitFor() == 0 && !value.isBlank() ? Long.parseLong(value) * 1024 : -1;
    } catch (IOException | NumberFormatException ignored) {
      return -1;
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return -1;
    }
  }

  private static long[] nativeMemoryTotals() {
    try {
      var server = ManagementFactory.getPlatformMBeanServer();
      String output =
          (String)
              server.invoke(
                  new ObjectName("com.sun.management:type=DiagnosticCommand"),
                  "vmNativeMemory",
                  new Object[] {new String[] {"summary", "scale=KB"}},
                  new String[] {String[].class.getName()});
      var matcher =
          Pattern.compile(
                  "^Total:\\s+reserved=(\\d+)KB,\\s+committed=(\\d+)KB\\s*$", Pattern.MULTILINE)
              .matcher(output);
      if (matcher.find()) {
        return new long[] {
          Long.parseLong(matcher.group(1)) * 1024, Long.parseLong(matcher.group(2)) * 1024
        };
      }
    } catch (JMException | RuntimeException unavailable) {
      // NMT is optional; -1 in the report distinguishes unavailable from a measured zero.
    }
    return new long[] {-1, -1};
  }

  private static long statusValue(String status, String label) {
    return status
        .lines()
        .filter(line -> line.startsWith(label))
        .findFirst()
        .map(line -> line.substring(label.length()).replaceAll("[^0-9]", ""))
        .filter(value -> !value.isEmpty())
        .map(value -> Long.parseLong(value) * 1024)
        .orElse(-1L);
  }

  private static Environment environment() {
    return new Environment(
        System.getProperty("os.name"),
        System.getProperty("os.version"),
        System.getProperty("os.arch"),
        cpuModel(),
        Runtime.getRuntime().availableProcessors(),
        totalMemoryBytes(),
        Runtime.getRuntime().maxMemory(),
        System.getProperty("java.version"),
        System.getProperty("java.vendor"),
        System.getProperty("java.vm.name"),
        ManagementFactory.getRuntimeMXBean().getInputArguments(),
        VectorUtil.runtimeCapabilities(),
        vectorOverrides());
  }

  private static String cpuModel() {
    Path cpuInfo = Path.of("/proc/cpuinfo");
    if (Files.isRegularFile(cpuInfo)) {
      try {
        return Files.readAllLines(cpuInfo, StandardCharsets.UTF_8).stream()
            .filter(line -> line.startsWith("model name") || line.startsWith("Hardware"))
            .map(line -> line.substring(line.indexOf(':') + 1).trim())
            .filter(value -> !value.isEmpty())
            .findFirst()
            .orElse(System.getProperty("os.arch"));
      } catch (IOException ignored) {
        // Fall through to the portable architecture identifier.
      }
    }
    if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac")) {
      String model = commandOutput("sysctl", "-n", "machdep.cpu.brand_string");
      if (!model.isBlank()) {
        return model;
      }
    }
    return System.getProperty("os.arch");
  }

  private static long totalMemoryBytes() {
    var operatingSystem = ManagementFactory.getOperatingSystemMXBean();
    return operatingSystem instanceof com.sun.management.OperatingSystemMXBean extended
        ? extended.getTotalMemorySize()
        : -1L;
  }

  private static Map<String, String> vectorOverrides() {
    Map<String, String> overrides = new java.util.TreeMap<>();
    System.getProperties().stringPropertyNames().stream()
        .filter(name -> name.startsWith("vectors."))
        .forEach(name -> overrides.put(name, System.getProperty(name)));
    return Map.copyOf(overrides);
  }

  private static String gitOutput(String... arguments) {
    String[] command = new String[arguments.length + 1];
    command[0] = "git";
    System.arraycopy(arguments, 0, command, 1, arguments.length);
    return commandOutput(command);
  }

  private static List<String> gitChanges() {
    String status = gitOutput("status", "--short");
    return status.isBlank() ? List.of() : status.lines().toList();
  }

  private static String harnessSha256() {
    String rootText = gitOutput("rev-parse", "--show-toplevel");
    if (rootText.isBlank()) {
      return "";
    }
    Path root = Path.of(rootText);
    List<String> files =
        List.of(
            "build.gradle.kts",
            "gradle.properties",
            "memory-bench/build.gradle.kts",
            "memory-bench/src/main/java/com/integrallis/memory/bench/RuntimeCompositionProtocol.java",
            "memory-bench/src/main/java/com/integrallis/memory/bench/RuntimeCompositionSweep.java",
            "memory-bench/src/main/resources/runtime-composition/tool-fidelity-v1.json");
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      for (String file : files) {
        digest.update(file.getBytes(StandardCharsets.UTF_8));
        digest.update((byte) 0);
        digest.update(Files.readAllBytes(root.resolve(file)));
        digest.update((byte) 0);
      }
      return java.util.HexFormat.of().formatHex(digest.digest());
    } catch (IOException | NoSuchAlgorithmException failure) {
      throw new IllegalStateException("cannot fingerprint runtime-composition harness", failure);
    }
  }

  private static String commandOutput(String... command) {
    try {
      Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
      String output =
          new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
      return process.waitFor() == 0 ? output : "";
    } catch (IOException ignored) {
      return "";
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return "";
    }
  }

  private static void printSummary(Report report, Path output) {
    System.out.printf("%s: %s%n", report.arm(), report.run().passed() ? "PASS" : "FAIL");
    report
        .run()
        .turns()
        .forEach(
            turn ->
                System.out.printf(
                    "  %-20s %-7s %-15s total=%5d ms cache=%d/%d task=%s%n",
                    turn.interactionId(),
                    turn.modelId(),
                    turn.boundary(),
                    turn.endToEndMillis(),
                    turn.metrics().cacheReadInputTokens(),
                    turn.metrics().cacheInputTokens(),
                    turn.taskComplete() ? "PASS" : "FAIL"));
    System.out.println("Report: " + output.toAbsolutePath().normalize());
  }

  record MemorySnapshot(
      long currentRssBytes,
      long peakRssBytes,
      long heapUsedBytes,
      long nonHeapUsedBytes,
      long directBufferBytes,
      long nativeReservedBytes,
      long nativeCommittedBytes) {
    MemorySnapshot(
        long currentRssBytes,
        long peakRssBytes,
        long heapUsedBytes,
        long nonHeapUsedBytes,
        long directBufferBytes) {
      this(
          currentRssBytes,
          peakRssBytes,
          heapUsedBytes,
          nonHeapUsedBytes,
          directBufferBytes,
          -1,
          -1);
    }

    static MemorySnapshot unavailable() {
      return new MemorySnapshot(-1, -1, 0, 0, 0, -1, -1);
    }
  }

  private record Environment(
      String osName,
      String osVersion,
      String architecture,
      String cpuModel,
      int processors,
      long totalMemoryBytes,
      long maxHeapBytes,
      String javaVersion,
      String javaVendor,
      String vmName,
      List<String> jvmArguments,
      VectorRuntimeCapabilities vectorRuntime,
      Map<String, String> vectorOverrides) {}

  private record ModelEvidence(
      String id,
      String markerCoordinate,
      String artifactSha256,
      long artifactSizeBytes,
      String architecture,
      String quantization,
      String promptTemplate,
      String backend,
      String backendVersion,
      String workload,
      String qualificationReportUri,
      String qualificationReportSha256,
      String qualificationSuiteSha256,
      ModelQualificationEnvironment qualificationEnvironment,
      long loadMillis) {}

  private record Report(
      int schemaVersion,
      String createdAt,
      String harnessRevision,
      String harnessSha256,
      List<String> harnessChanges,
      String protocolId,
      String protocolSha256,
      String protocolProvenance,
      RuntimeCompositionProtocol.Arm arm,
      Environment environment,
      MemorySnapshot beforeLoad,
      MemorySnapshot afterLoad,
      List<ModelEvidence> models,
      RuntimeCompositionProtocol.Run run) {}

  private static final class LoadedPart
      implements RuntimeCompositionProtocol.ModelPart, AutoCloseable {
    private final String id;
    private final String coordinate;
    private final ModelJarRuntime runtime;
    private final TextGenerationSession session;
    private final SamplingOptions options;
    private final long loadMillis;
    private volatile int lastPromptTokens;

    private LoadedPart(
        String id,
        String coordinate,
        ModelJarRuntime runtime,
        TextGenerationSession session,
        int maxTokens,
        long loadMillis) {
      this.id = id;
      this.coordinate = coordinate;
      this.runtime = runtime;
      this.session = session;
      this.options = SamplingOptions.builder().temperature(0).maxTokens(maxTokens).build();
      this.loadMillis = loadMillis;
    }

    @Override
    public String id() {
      return id;
    }

    int lastPromptTokens() {
      return lastPromptTokens;
    }

    void prefill(List<ChatMessage> history) {
      var prompt = runtime.chatTemplate().render(history, TOOLS);
      var metrics = session.prefillPrompt(prompt);
      lastPromptTokens = metrics.promptCache().inputTokens();
    }

    @Override
    public RuntimeCompositionProtocol.ModelCall invoke(
        RuntimeCompositionProtocol.Interaction interaction,
        List<ChatMessage> history,
        boolean constrained) {
      var prompt = runtime.chatTemplate().render(history, TOOLS);
      String output;
      long constraintPreparationMillis = 0;
      if (constrained) {
        long constraintStarted = System.nanoTime();
        var constraint =
            ToolCallTokenConstraints.compile(
                    session.tokenizer(),
                    runtime.chatTemplate().toolSyntax(),
                    TOOLS,
                    RuntimeCompositionSweep::alternatives)
                .orElseThrow(
                    () ->
                        new IllegalStateException(
                            "no tool constraint for " + runtime.chatTemplate().id()));
        constraintPreparationMillis = (System.nanoTime() - constraintStarted) / 1_000_000L;
        output = session.generate(prompt, options, constraint);
      } else {
        output = session.generate(prompt, options);
      }
      var scan = ToolCallScanner.scan(output, runtime.chatTemplate().toolSyntax(), TOOLS);
      GenerationMetrics generation = session.lastGenerationMetrics();
      lastPromptTokens = generation.promptCache().inputTokens();
      return new RuntimeCompositionProtocol.ModelCall(
          output,
          scan.content(),
          scan.toolCalls(),
          constraintPreparationMillis,
          toCallMetrics(generation, captureMemory()));
    }

    ModelEvidence evidence() {
      var descriptor = runtime.descriptor();
      ModelExecutionQualification qualification = runtime.executionQualification();
      return new ModelEvidence(
          id,
          coordinate,
          descriptor.sha256().orElse(""),
          descriptor.sizeBytes().orElse(-1L),
          descriptor.architecture(),
          descriptor.quantization(),
          runtime.chatTemplate().id(),
          qualification.backend(),
          qualification.backendVersion(),
          qualification.workload(),
          qualification.reportUri().toString(),
          qualification.reportSha256(),
          qualification instanceof ModelToolQualification tool ? tool.suiteSha256() : "",
          qualificationEnvironment(qualification),
          loadMillis);
    }

    private static ModelQualificationEnvironment qualificationEnvironment(
        ModelExecutionQualification qualification) {
      if (qualification instanceof ModelToolQualification tool) {
        return tool.environment();
      }
      if (qualification instanceof ModelRagQualification rag) {
        return rag.environment();
      }
      throw new IllegalStateException(
          "unsupported qualification type " + qualification.getClass().getName());
    }

    @Override
    public void close() {
      try {
        session.close();
      } finally {
        runtime.close();
      }
    }
  }

  private static final class BackgroundPrefillCoordinator
      implements RuntimeCompositionProtocol.TurnPreparation, AutoCloseable {
    private final boolean enabled;
    private final Map<String, LoadedPart> parts;
    private final Map<String, CompletableFuture<String>> pending = new LinkedHashMap<>();
    private final ExecutorService executor;

    private BackgroundPrefillCoordinator(
        RuntimeCompositionProtocol.Arm arm, Map<String, LoadedPart> parts) {
      enabled = arm == RuntimeCompositionProtocol.Arm.RUNG_3;
      this.parts = parts;
      executor =
          enabled
              ? Executors.newSingleThreadExecutor(
                  Thread.ofPlatform().name("composition-prefill").factory())
              : null;
    }

    @Override
    public RuntimeCompositionProtocol.Preparation prepare(
        String selectedModelId, List<ChatMessage> history, boolean finalTurn) {
      if (!enabled) {
        return RuntimeCompositionProtocol.Preparation.none();
      }
      long waitStarted = System.nanoTime();
      CompletableFuture<String> selectedPrefill = pending.remove(selectedModelId);
      String failure = selectedPrefill == null ? "" : selectedPrefill.join();
      long waitMillis = (System.nanoTime() - waitStarted) / 1_000_000L;
      return new RuntimeCompositionProtocol.Preparation(waitMillis, failure);
    }

    @Override
    public void complete(String selectedModelId, List<ChatMessage> history, boolean finalTurn) {
      if (!finalTurn) {
        parts.forEach(
            (id, part) -> {
              if (!id.equals(selectedModelId)) {
                schedule(id, part, history);
              }
            });
      }
    }

    private void schedule(String id, LoadedPart part, List<ChatMessage> history) {
      CompletableFuture<String> previous =
          pending.getOrDefault(id, CompletableFuture.completedFuture(""));
      CompletableFuture<String> next =
          previous
              .handle((ignored, failure) -> "")
              .thenApplyAsync(
                  ignored -> {
                    try {
                      part.prefill(history);
                      return "";
                    } catch (RuntimeException failure) {
                      return failure.getClass().getSimpleName() + ": " + failure.getMessage();
                    }
                  },
                  executor);
      pending.put(id, next);
    }

    @Override
    public void close() {
      if (executor != null) {
        pending.values().forEach(future -> future.handle((ignored, failure) -> "").join());
        executor.close();
      }
    }
  }
}
