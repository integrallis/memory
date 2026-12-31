// memory-bench — Benchmark harness, including MemoryAgentBench integration.

plugins {
    application
}

tasks.register<JavaExec>("trajectoryOutcomeSweep") {
    group = "application"
    description = "Runs the frozen prior-task-only SWE trajectory recall comparison."
    mainClass.set("com.integrallis.memory.bench.TrajectoryOutcomeSweep")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--add-modules", "jdk.incubator.vector", "--enable-native-access=ALL-UNNAMED")
    maxHeapSize = "4g"
    systemProperty("trajectory.commit", providers.gradleProperty("trajectoryCommit").getOrElse(""))
    systemProperty("vectors.gguf.threads", "2")
    systemProperty("models.native.kernels.threads", "2")
    systemProperty("models.encoder.threads", "2")
    doFirst {
        args(providers.gradleProperty("trajectoryInput").get(),
            providers.gradleProperty("trajectoryOutput").get(),
            providers.gradleProperty("trajectoryWeights").get(),
            "benchmark-results/2026-12-30-trajectory-outcome-preflight/PROTOCOL.md",
            providers.gradleProperty("trajectoryCache").get())
    }
    workingDir = rootProject.projectDir
}

// Input preparation is a separate process and cannot produce retrieval outcomes.
tasks.register<JavaExec>("mixedRetrievalInputs") {
    group = "application"
    description = "Prepares fresh local embeddings for the fixed mixed-source cohort."
    mainClass.set("com.integrallis.memory.bench.MixedRetrievalInputs")
    classpath = sourceSets["main"].runtimeClasspath
    workingDir = rootProject.projectDir
    jvmArgs("--add-modules", "jdk.incubator.vector", "--enable-native-access=ALL-UNNAMED")
    maxHeapSize = "4g"
    systemProperty("vectors.gguf.threads", "2")
    systemProperty("models.native.kernels.threads", "2")
    systemProperty("models.encoder.threads", "2")
    systemProperty("partition.commit", providers.gradleProperty("partitionCommit").getOrElse(""))
}

// Quality-only, read-only cached embeddings; never opens a model or downloads a corpus.
tasks.register<JavaExec>("mixedRetrievalSweep") {
    group = "application"
    description = "Compares global and source-oracle retrieval on the frozen paragraph corpora."
    mainClass.set("com.integrallis.memory.bench.MixedRetrievalSweep")
    classpath = sourceSets["main"].runtimeClasspath
    workingDir = rootProject.projectDir
    jvmArgs("--add-modules", "jdk.incubator.vector", "--enable-native-access=ALL-UNNAMED")
    maxHeapSize = "4g"
    systemProperty("partition.commit", providers.gradleProperty("partitionCommit").getOrElse(""))
    doFirst {
        args(providers.gradleProperty("partitionCache").get(),
            providers.gradleProperty("partitionOutput").get(),
            rootProject.file("benchmark-results/2026-12-30-mixed-retrieval/PROTOCOL.md").path)
    }
}

// Frozen labelled prefilter comparison (#389); cached model only, no hosted calls.
tasks.register<JavaExec>("nearDuplicateAdmissionSweep") {
    group = "application"
    description = "Compares exact-hash and near-duplicate admission on the frozen labelled sample."
    mainClass.set("com.integrallis.memory.bench.NearDuplicateAdmissionSweep")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--add-modules", "jdk.incubator.vector", "--enable-native-access=ALL-UNNAMED")
    maxHeapSize = "2g"
    systemProperty("admission.commit", providers.gradleProperty("admissionCommit").getOrElse(""))
    doFirst {
        args(providers.gradleProperty("admissionCorpus").get(),
            providers.gradleProperty("admissionSample").get(),
            providers.gradleProperty("admissionOutput").get())
    }
}

// Frozen selection of the gate's two cuts (#389); cached local models only, gemma stage first.
tasks.register<JavaExec>("nearDuplicateCutsSweep") {
    group = "application"
    description = "Selects the near-duplicate gate's cosine and Jaccard cuts on the frozen pairs."
    mainClass.set("com.integrallis.memory.bench.NearDuplicateCutsSweep")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--add-modules", "jdk.incubator.vector", "--enable-native-access=ALL-UNNAMED")
    maxHeapSize = "3g"
    systemProperty("admission.commit", providers.gradleProperty("admissionCommit").getOrElse(""))
    doFirst {
        args(listOfNotNull(
            providers.gradleProperty("admissionCorpus").get(),
            rootProject.file("benchmark-results/2026-12-30-near-duplicate-cuts/pairs.json").path,
            providers.gradleProperty("admissionTier").get(),
            providers.gradleProperty("admissionOutput").get(),
            providers.gradleProperty("admissionPrimary").orNull))
    }
}

val runtimeCompositionClasspath by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    extendsFrom(configurations.implementation.get())
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
        attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL))
        attribute(
            TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE,
            objects.named(TargetJvmEnvironment.STANDARD_JVM),
        )
        attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 25)
    }
}

// #134 S1 candidates: ModelJars resolves a model only through its marker on the classpath (the
// WebJars convention), so every model the probe opens is a declared dependency. Markers are small;
// the weights download on first open into the ModelJars cache.
val factExtractionCandidates =
    listOf(
        "org.modeljars.huggingface:qwen.qwen3-1.7b-gguf.q8_0:3.0.0-q8_0.2",
        "org.modeljars.huggingface:unsloth.qwen3.5-2b-gguf.q4_k_m:3.5.0-q4_k_m.2",
        "org.modeljars.huggingface:ibm-granite.granite-4.1-3b-gguf.q4_k_m:4.1.0-q4_k_m.2",
        "org.modeljars.huggingface:ggml-org.smollm3-3b-gguf.q4_k_m:3.0.0-q4_k_m.2",
        "org.modeljars.huggingface:unsloth.qwen3.5-4b-gguf.q4_k_m:3.5.0-q4_k_m.2",
        "org.modeljars.huggingface:bartowski.google-gemma-3-4b-it-gguf.q4_k_m:3.0.0-q4_k_m.2",
        "org.modeljars.huggingface:qwen.qwen3-8b-gguf.q4_k_m:3.0.0-q4_k_m.3",
    )

dependencies {
    factExtractionCandidates.forEach { runtimeOnly(it) }
    implementation(project(":memory-core"))
    implementation(project(":memory-store-embedded"))
    implementation(project(":memory-store-vectors"))
    // The recall instrument must choose and report the algorithm it qualifies (#763).
    implementation("com.integrallis:vectors-db:${providers.gradleProperty("vectorsVersion").get()}")
    implementation(project(":memory-inference"))
    // ErasureCost (#325) drives erasure through the facade, the route the server takes.
    implementation(project(":memory-facade"))
    implementation(project(":memory-mcp"))

    // For the predicate-stability probe only, which drives the REAL LlmFactExtractor. That class
    // lives in memory-server by history rather than by design — it is plain HTTP with no Spring in
    // it — and the alternative was reimplementing its extraction prompt here. A second copy of a
    // prompt is the "one setting, two code paths" failure this project has already paid for, so
    // the dependency is the cheaper mistake. Nothing else in the bench module uses it.
    // Spring is excluded because the probe never starts a context and the starters carry no
    // version outside memory-server's dependency-management plugin, which this module does not
    // apply. Jackson 3 is then declared explicitly: LlmFactExtractor parses responses with it, and
    // it arrives transitively through the starter that is being excluded.
    implementation(project(":memory-server")) {
        exclude(group = "org.springframework.boot")
        exclude(group = "org.springframework")
    }
    implementation("tools.jackson.core:jackson-databind:3.0.2")

    // Runtime-composition experiments belong in the harness, not the Memory API. ModelJars owns
    // loading/session state; the provider-neutral router owns the explicit turn decision.
    implementation("org.modeljars:modeljars:${providers.gradleProperty("modeljarsVersion").get()}")
    implementation("com.integrallis:models-router:${providers.gradleProperty("modelsVersion").get()}")
    // RerankWindowProbe reads the rerankers' own tokenizers to count silent truncation (#134 S3).
    implementation("com.integrallis:backend-java:${providers.gradleProperty("modelsVersion").get()}")

    // Reading the published evaluation datasets. A benchmark-only dependency; nothing the library
    // publishes parses JSON.
    implementation("com.fasterxml.jackson.core:jackson-databind:2.21.4")

    // Reader-token budgets (C3/C5, #281 #266) are counted in gpt-4o-mini's o200k_base encoding, the
    // tokenizer E114's 13.6k budget was counted in. MIT; benchmark-only.
    implementation("com.knuddels:jtokkit:1.1.0")

    // The embedder ladder under comparison (gate #2). ModelJars deliberately discovers model
    // descriptors from these marker jars; weights resolve on first use and cache under
    // ~/.modeljars. These stay on the general benchmark runtime, not the composition runtime.
    runtimeOnly(
        "org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2"
    )
    runtimeOnly(
        "org.modeljars.huggingface:bartowski.granite-embedding-107m-multilingual-gguf.q4_k_m:1.0.0-q4_k_m.2"
    )
    runtimeOnly("org.modeljars.huggingface:ggml-org.embeddinggemma-300m-gguf.q8_0:3.0.0-q8_0.1")
    runtimeOnly("org.modeljars.huggingface:qwen.qwen3-embedding-0.6b-gguf.q8_0:3.0.0-q8_0.2")
    // #184 default-embedder candidates, at their qualified fast-path quantizations (ModelJars
    // embedding-qualifications.json).
    runtimeOnly(
        "org.modeljars.huggingface:bartowski.granite-embedding-107m-multilingual-gguf.q8_0:1.0.0-q8_0.2"
    )
    runtimeOnly(
        "org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q5_0:2.0.0-q5_0.2"
    )
    runtimeOnly("org.modeljars.huggingface:ggml-org.embeddinggemma-2-gguf.q8_0:2.0.0-q8_0.1")

    // #134 S3: the catalog's two qualified local rerankers (ModelJars reranking-qualifications.json),
    // markers only; weights download on first open.
    runtimeOnly(
        "org.modeljars.huggingface:cstr.ms-marco-minilm-l-6-v2-gguf.q4_k_imatrix_g7c_f7:2.0.0-q4_k_imatrix_g7c_f7.2"
    )
    runtimeOnly("org.modeljars.huggingface:mixedbread-ai.mxbai-rerank-xsmall-v1.f16:1.0.0-f16.1")

    // A separate runtime prevents unrelated experimental models from contaminating a clean-room
    // composition run—or making it impossible when one of their marker coordinates is stale.
    runtimeCompositionClasspath(
        "org.modeljars.huggingface:qwen.qwen3-1.7b-gguf.q8_0:3.0.0-q8_0.2"
    )
    runtimeCompositionClasspath(
        "org.modeljars.huggingface:ggml-org.qwen3-0.6b-gguf.q4_0:3.0.0-q4_0.1"
    )
}

// The local reader's smallest model (Qwen3 0.6B, q4_0): what the endpoint's end-to-end test opens,
// and available to the localReader task beside the fact-extraction candidates above. A marker only;
// the weights download on first open.
val localReaderModels by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
}
dependencies {
    localReaderModels("org.modeljars.huggingface:ggml-org.qwen3-0.6b-gguf.q4_0:3.0.0-q4_0.1")
    testRuntimeOnly("org.modeljars.huggingface:ggml-org.qwen3-0.6b-gguf.q4_0:3.0.0-q4_0.1")
}

// The local OpenAI-compatible reader (memory-bench/harness/model_ids.py, `local:<id>`): serves a
// ModelJars model on 127.0.0.1 so the harness's measured reader is our own stack.
//   ./gradlew :memory-bench:localReader -PreaderModel=<coordinate> [-PreaderEmbedModel=<coordinate>]
//       [-PreaderPort=8089] [-PreaderMaxTokens=1024] [-PreaderMaxContext=8192]
tasks.register<JavaExec>("localReader") {
    group = "application"
    description = "Serves a local ModelJars model on an OpenAI-compatible loopback endpoint."
    mainClass.set("com.integrallis.memory.bench.reader.LocalReader")
    classpath = sourceSets["main"].runtimeClasspath + localReaderModels
    val model = providers.gradleProperty("readerModel")
    args(
        "--model", model.getOrElse(""),
        "--port", providers.gradleProperty("readerPort").getOrElse("8089"),
        "--default-max-tokens", providers.gradleProperty("readerMaxTokens").getOrElse("1024"),
    )
    providers.gradleProperty("readerEmbedModel").orNull?.let { args("--embed-model", it) }
    // Bounds the generation model's context for its own load (models#357, #392); unset keeps the
    // runtime default.
    providers.gradleProperty("readerMaxContext").orNull?.let { args("--max-context", it) }
}

application {
    mainClass.set("com.integrallis.memory.bench.RetrievalSweep")
    applicationDefaultJvmArgs = listOf("--add-modules=jdk.incubator.vector", "--enable-native-access=ALL-UNNAMED")
}

// The published-dataset sweep, kept separate from `run` so that results against the hand-written
// smoke corpus can never be mistaken for results against real data.
tasks.register<JavaExec>("runDataset") {
    group = "application"
    description = "Runs retrieval ablations against a published evaluation dataset."
    mainClass.set("com.integrallis.memory.bench.DatasetSweep")
    classpath = sourceSets["main"].runtimeClasspath
}

// C3/C5 (#281, #266): published derivatives as keys or values over raw turns, budget-matched.
tasks.register<JavaExec>("runDerivativeKeys") {
    group = "application"
    description = "Scores raw turns against published derivatives at fixed reader-token budgets."
    mainClass.set("com.integrallis.memory.bench.DerivativeKeySweep")
    classpath = sourceSets["main"].runtimeClasspath
}

// The LongMemEval-S embedding job (#289 confirmation, C5 #266): manifest, embed, compare, keys.
// On a bench box it runs from `installDist` with plain java; this task is the laptop route.
tasks.register<JavaExec>("embedJob") {
    group = "application"
    description = "Builds, runs or checks the LongMemEval-S embedding job's manifest."
    mainClass.set("com.integrallis.memory.bench.EmbedJob")
    classpath = sourceSets["main"].runtimeClasspath
    for ((key, value) in System.getProperties()) {
        val name = key.toString()
        if (name.startsWith("embedjob.")) {
            systemProperty(name, value.toString())
        }
    }
}

// Merges shard embedding caches into one, under the name a dataset sweep looks for (#134 S3).
tasks.register<JavaExec>("mergeEmbeddingCaches") {
    group = "application"
    description = "Merges embedding caches written by separate runs into one file."
    mainClass.set("com.integrallis.memory.bench.MergeEmbeddingCaches")
    classpath = sourceSets["main"].runtimeClasspath
}

// Counts recorded rerank pairs over each reranker's window (#134 S3).
tasks.register<JavaExec>("rerankWindowProbe") {
    group = "application"
    description = "Counts rerank pairs that exceed each reranker's token window."
    mainClass.set("com.integrallis.memory.bench.RerankWindowProbe")
    classpath = sourceSets["main"].runtimeClasspath
}

tasks.register<JavaExec>("predicateStability") {
    group = "application"
    description = "Measures how far the supersession key fragments, and what canonicalisation recovers."
    mainClass.set("com.integrallis.memory.bench.PredicateStabilityProbe")
    classpath = sourceSets["main"].runtimeClasspath
}

tasks.register<JavaExec>("runIndexRecall") {
    group = "application"
    description = "Measures what the vectors index gives up against exact brute-force search."
    mainClass.set("com.integrallis.memory.bench.IndexRecallGate")
    classpath = sourceSets["main"].runtimeClasspath
}

tasks.withType<JavaExec> {
    // LongMemEval-S is 265 MB and its sessions expand well beyond that once parsed.
    jvmArgs(
        "--add-modules=jdk.incubator.vector",
        "--enable-native-access=ALL-UNNAMED",
        "-Xmx8g",
    )

    // Gradle does not pass -D properties through to the forked JVM. Without this the bench's
    // toggles read as their defaults however they are set on the command line, which is worse
    // than having no toggles: a run would report the default configuration under another name.
    // Defaults resolved against the root project, not the module directory a JavaExec forks in.
    systemProperty(
        "memory.bench.referenceRepos",
        rootProject.projectDir.resolveSibling("memory-research/reference_repos").absolutePath,
    )
    systemProperty(
        "memory.bench.datasetCache",
        rootProject.projectDir.resolveSibling("memory-datasets/cache").absolutePath,
    )
    // Anchored outside the repository. Left to its default this resolved against the module
    // directory a JavaExec forks in, which put a multi-megabyte binary cache inside the working
    // tree where `git add` swept it into a commit.
    systemProperty(
        "memory.bench.embeddingCache",
        rootProject.projectDir.resolveSibling("memory-datasets/embeddings").absolutePath,
    )
    // Same anchoring, same reason. Left relative, the recall gate's checkpoint resolved against
    // the forked JVM's directory and created memory-datasets/ INSIDE the repository -- the exact
    // incident the comment above records, repeated by a new property that did not copy the fix.
    // .gitignore caught it, which is what a second line of defence is for.
    systemProperty(
        "memory.bench.checkpointDir",
        rootProject.projectDir.resolveSibling("memory-datasets/cache").absolutePath,
    )

    // The oracle adapter reads the key from the environment of the forked JVM. Passed as env,
    // never as a system property, so it cannot appear in a process listing or a Gradle scan.
    System.getenv("OPENAI_API_KEY")?.let { environment("OPENAI_API_KEY", it) }

    // `vectors.*` rides along with `memory.bench.*`. Without it the embedder's native thread count
    // is unreachable from the command line, and it is not a detail: gguf parallelism defaults to
    // the LOGICAL core count, so on a six-core machine one embedder worker spins twelve
    // spin-waiting native threads and a sweep runs at a fraction of its speed while showing 800%
    // CPU. Measured 2026-09-06, locally, after the working agreement had already recorded the same defect on a
    // bench box -- a toggle that cannot be set from the command line is a toggle nobody sets.
    for ((key, value) in System.getProperties()) {
        val name = key.toString()
        if (name.startsWith("memory.bench.") || name.startsWith("vectors.")) {
            systemProperty(name, value.toString())
        }
    }
}

tasks.withType<Test> {
    // Same pass-through for tests: the embed-speed probe is enabled by -D on the gradle command.
    System.getProperty("memory.bench.embedProbe")?.let { systemProperty("memory.bench.embedProbe", it) }
    // LocalReaderHarnessEndToEndTest: the harness it drives, the published data it reads (outside
    // the repository), and the Python with the harness's dependencies. Each absent one is a skip.
    systemProperty("memory.bench.harnessDir", layout.projectDirectory.dir("harness").asFile.absolutePath)
    systemProperty(
        "memory.bench.datasetCache",
        rootProject.projectDir.resolveSibling("memory-datasets/cache").absolutePath,
    )
    System.getenv("MEMORY_BENCH_PYTHON")?.let { environment("MEMORY_BENCH_PYTHON", it) }
    maxHeapSize = "2g"
}

tasks.register<JavaExec>("runPoisoning") {
    group = "application"
    description = "Measures whether a published corpus-poisoning attack dominates our retrieval."
    mainClass.set("com.integrallis.memory.bench.PoisoningSweep")
    doFirst {
        if (System.getProperty("memory.bench.authority", "false").toBoolean() ||
            System.getProperty("memory.bench.projectionAuthority", "false").toBoolean()) {
            check(project.findProperty("releasedArtifactsOnly") == "true") {
                "Authority measurement requires -PreleasedArtifactsOnly=true"
            }
        }
    }
    classpath = sourceSets["main"].runtimeClasspath
    // memory.bench.* reaches the sweep (#268 (a)): the compaction arms, the fixture directory, the
    // model and the output file are all -D switches, and without this they never left Gradle.
    for ((key, value) in System.getProperties()) {
        val name = key.toString()
        if (name.startsWith("memory.bench.") || name.startsWith("vectors.")) {
            systemProperty(name, value.toString())
        }
    }
}

// #268 (b): whether the compaction gates change what compaction retires on LongMemEval-S when every
// record has one authority and one trust. Vectors come from an embedding cache; no model is loaded.
tasks.register<JavaExec>("runCompactionInert") {
    group = "application"
    description = "Compares the gated compaction pass with the ungated reference on LongMemEval-S."
    mainClass.set("com.integrallis.memory.bench.CompactionInertSweep")
    classpath = sourceSets["main"].runtimeClasspath
    maxHeapSize = "4g"
    for ((key, value) in System.getProperties()) {
        val name = key.toString()
        if (name.startsWith("memory.bench.")) {
            systemProperty(name, value.toString())
        }
    }
}

// The record-size sweep. Separate from `runDataset` because it does not use an EvalSet at all —
// it reads one exported in-context-learning sample, where the answer is a class rather than a
// passage, so retrieval accuracy can be measured with no reader in the loop.
tasks.register<JavaExec>("recordSizeSweep") {
    group = "application"
    description = "Measures what a stored record's size costs on the semantic channel."
    mainClass.set("com.integrallis.memory.bench.RecordSizeSweep")
    classpath = sourceSets["main"].runtimeClasspath
}

tasks.register<JavaExec>("runtimeCompositionSweep") {
    group = "application"
    description = "Measures one-model constrained decoding against two-model turn dispatch."
    mainClass.set("com.integrallis.memory.bench.RuntimeCompositionSweep")
    classpath = sourceSets["main"].output + runtimeCompositionClasspath
    jvmArgs(
        "--add-modules=jdk.incubator.vector",
        "--enable-native-access=ALL-UNNAMED",
        "-XX:NativeMemoryTracking=summary",
        "-Xmx8g",
    )
}

// Render time of the projection at 100 / 1,000 / 10,000 LongMemEval-S records (#14, feeds #21).
// Protocol: benchmark-results/2026-11-02-projection-render/README.md.
tasks.register<JavaExec>("projectionRenderSweep") {
    group = "application"
    description = "Measures Projection.render at 100, 1,000 and 10,000 records."
    mainClass.set("com.integrallis.memory.bench.ProjectionRenderSweep")
    classpath = sourceSets["main"].runtimeClasspath
    args(
        rootProject.layout.projectDirectory
            .dir("benchmark-results/2026-11-02-projection-render/raw").asFile.absolutePath,
    )
}

// #21: MEMORY.md token cost at 100 / 1,000 / 10,000 LongMemEval-S entries.
tasks.register<JavaExec>("indexTokenCost") {
    group = "application"
    description = "Renders MEMORY.md at three sizes and counts its tokens with a local tokenizer."
    mainClass.set("com.integrallis.memory.bench.IndexTokenCost")
    classpath = sourceSets["main"].runtimeClasspath + localReaderModels
}

// #135: fixed entry caps and independent raw-token qualification at 10,000 records.
tasks.register<JavaExec>("cappedIndexBudget") {
    group = "application"
    description = "Checks fixed capped-index configurations against explicit reader token budgets."
    mainClass.set("com.integrallis.memory.bench.CappedIndexBudget")
    classpath = sourceSets["main"].runtimeClasspath + localReaderModels
}

tasks.register<JavaExec>("cappedIndexParity") {
    group = "application"
    description = "Compares capped projection selectors with matched-k published-data recall."
    mainClass.set("com.integrallis.memory.bench.CappedIndexParity")
    classpath = sourceSets["main"].runtimeClasspath + localReaderModels
    maxHeapSize = "4g"
}

tasks.register<JavaExec>("currentVersionCoverage") {
    group = "application"
    description = "Qualifies current-version coupling on published correction datasets."
    mainClass.set("com.integrallis.memory.bench.CurrentVersionCoverage")
    classpath = sourceSets["main"].runtimeClasspath + localReaderModels
    maxHeapSize = "4g"
}

// #20: an OKF export of a real scope (LongMemEval-S turns) held to the OKF validator port.
tasks.register<JavaExec>("okfExportCheck") {
    group = "application"
    description = "Exports 1,000 LongMemEval-S records as an OKF bundle and validates it."
    mainClass.set("com.integrallis.memory.bench.OkfExportCheck")
    classpath = sourceSets["main"].runtimeClasspath
}

// #134 S1: local fact-extraction fidelity on FactConsolidation chunks, scored without a reader.
tasks.register<JavaExec>("factExtractionProbe") {
    group = "application"
    description = "Scores local models' fact extraction against FactConsolidation's own sentences."
    mainClass.set("com.integrallis.memory.bench.FactExtractionProbe")
    classpath = sourceSets["main"].runtimeClasspath
    // The models runtime sizes a session to the model's full native context unless bounded, and
    // Qwen3.5's 262,144-token fp32 attention cache exceeds the heap (S1 amendment A6).
    // -PprobeMaxContext=N bounds it, per load (#392); unset keeps the runtime default.
    providers.gradleProperty("probeMaxContext").orNull?.let { environment("PROBE_MAX_CONTEXT", it) }
}

// The gate on the predicate-equivalence proposal: does any cosine threshold separate relations
// that mean the same thing from relations that only look alike? Written to be able to fail.
tasks.register<JavaExec>("predicateSweep") {
    group = "application"
    description = "Sweeps cosine thresholds for predicate equivalence against hand-labelled pairs."
    mainClass.set("com.integrallis.memory.bench.PredicateEquivalenceSweep")
    classpath = sourceSets["main"].runtimeClasspath
}

// Prints the runtime classpath, so a probe can be launched as a plain JVM on a bench box.
tasks.register("printProbeClasspath") {
    val cp = sourceSets["main"].runtimeClasspath
    doLast { println(cp.asPath) }
}

// The local reader includes its small generation marker beside the normal probe runtime.
tasks.register("printLocalReaderClasspath") {
    val cp = sourceSets["main"].runtimeClasspath + localReaderModels
    doLast { println(cp.asPath) }
}

// #85: gold survival under each profile's decay constants, on LongMemEval-S and LoCoMo-10.
// Protocol: benchmark-results/2026-11-04-w3.8-gold-survival/README.md. Deterministic, no model.
tasks.register<JavaExec>("goldSurvival") {
    group = "application"
    description = "Measures how much gold evidence the type lifecycle leaves eligible at question time."
    mainClass.set("com.integrallis.memory.bench.GoldSurvival")
    classpath = sourceSets["main"].runtimeClasspath
    args(
        rootProject.layout.projectDirectory
            .file("benchmark-results/2026-11-04-w3.8-gold-survival/result.json").asFile.absolutePath,
        rootProject.projectDir.resolveSibling("memory-datasets/cache/longmemeval-s.json").absolutePath,
        rootProject.projectDir.resolveSibling("memory-datasets/cache/locomo10.json").absolutePath,
    )
}

// #267: derived-record leak rate after a sampled forget, per derived-record policy, on
// LongMemEval-S and LoCoMo-10. Protocol: benchmark-results/2026-11-07-derived-leak/README.md.
// Deterministic, no model. -PleakLabel names the result file; -PleakPolicies the policies to run.
tasks.register<JavaExec>("derivedLeakSweep") {
    group = "application"
    description = "Measures how often a summary still carries a forgotten answer, per policy."
    mainClass.set("com.integrallis.memory.bench.DerivedLeakSweep")
    classpath = sourceSets["main"].runtimeClasspath
    val label = providers.gradleProperty("leakLabel").getOrElse("main")
    val policies = providers.gradleProperty("leakPolicies").getOrElse("off")
    // #267 stage 0 writes into its own record; the default keeps the 2026-11-07 record's command.
    val outDir = providers.gradleProperty("leakOut").getOrElse("benchmark-results/2026-11-07-derived-leak")
    val protocol = providers.gradleProperty("leakProtocol").getOrElse("$outDir/README.md")
    val datasets =
        providers.gradleProperty("memoryDatasets").map { File(it) }
            .getOrElse(rootProject.projectDir.resolveSibling("memory-datasets"))
    // #267 stage 0b: another sampling seed, and the seed whose forget set is excluded. Unset, the
    // sample is stage 0's (seed 267, nothing excluded).
    providers.gradleProperty("leakSeed").orNull?.let { systemProperty("leak.seed", it) }
    providers.gradleProperty("leakExcludeSeed").orNull?.let { systemProperty("leak.excludeSeed", it) }
    // E127: how the sampled turns are removed, forget (unset) or delete.
    providers.gradleProperty("leakRemoval").orNull?.let { systemProperty("leak.removal", it) }
    // #278 (C12 collateral): which datasets run (unset: longmemeval-s,locomo10, the recorded pair),
    // the MemoryAgentBench export mab-ar-lme reads, and the run's time budget in seconds (its stop
    // rule; unset: none).
    providers.gradleProperty("leakDatasets").orNull?.let { systemProperty("leak.datasets", it) }
    systemProperty(
        "leak.mabFile",
        providers.gradleProperty("leakMabFile").map { File(it) }
            .getOrElse(datasets.resolve("cache/mab-ar-lme-turns.json")).absolutePath,
    )
    providers.gradleProperty("leakBudgetSeconds").orNull?.let { systemProperty("leak.budgetSeconds", it) }
    // Which tiers run (unset: server,fine; names from DerivedLeakSweep.TIER_CATALOGUE): #278 (C12
    // MemoryAgentBench re-run) ran server, C16 (#283) fine,section4,server,section16. Which segments
    // run (unset: all; the sample is drawn over the whole dataset first), for a timed pilot. And
    // C16's wall-time stop rule.
    providers.gradleProperty("leakTiers").orNull?.let { systemProperty("leak.tiers", it) }
    providers.gradleProperty("leakSegments").orNull?.let { systemProperty("leak.segments", it) }
    providers.gradleProperty("leakWallSeconds").orNull?.let { systemProperty("leak.wallSeconds", it) }
    args(
        rootProject.layout.projectDirectory
            .file("$outDir/result-$label.json").asFile.absolutePath,
        datasets.resolve("cache/longmemeval-s.json").absolutePath,
        datasets.resolve("cache/locomo10.json").absolutePath,
        policies,
        protocol,
    )
}

// C10 (#276): how often the consolidation tier serves a superseded value, on LongMemEval-S
// knowledge-update and MemoryAgentBench conflict resolution. Protocol:
// benchmark-results/2026-11-08-c10-stale-tier/README.md. Deterministic, no model. The claims export
// is written by memory-bench/harness/export_cr_claims.py.
// E127 part B (#267): trunk options when compacted claims are deleted or forgotten.
tasks.register<JavaExec>("trunkRemovalSweep") {
    group = "application"
    description = "Measures what each trunk option costs and leaves when compacted claims are removed."
    mainClass.set("com.integrallis.memory.bench.TrunkRemovalSweep")
    classpath = sourceSets["main"].runtimeClasspath
    maxHeapSize = providers.gradleProperty("trunkHeap").getOrElse("8g")
    val label = providers.gradleProperty("trunkLabel").getOrElse("trunks")
    val outDir =
        providers.gradleProperty("trunkOut").getOrElse("benchmark-results/2026-11-08-removal-reaches-tier/raw")
    providers.gradleProperty("trunkRemoval").orNull?.let { systemProperty("trunk.removal", it) }
    providers.gradleProperty("trunkDumpNarrated").orNull?.let {
        systemProperty("trunk.dumpNarrated", rootProject.layout.projectDirectory.file(it).asFile.absolutePath)
    }
    val datasets =
        providers.gradleProperty("memoryDatasets").map { File(it) }
            .getOrElse(rootProject.projectDir.resolveSibling("memory-datasets"))
    args(
        rootProject.layout.projectDirectory.file("$outDir/result-$label.json").asFile.absolutePath,
        datasets.resolve("cache/longmemeval-s.json").absolutePath,
        datasets.resolve("cache/mab-cr-claims.json").absolutePath,
    )
}

tasks.register<JavaExec>("trunkForgetSafetySweep") {
    group = "application"
    description = "E128: whether trunks can be made forget-safe, arms a-e (e: the production path, amendment of 2026-11-09), after removal and after a later rebuild."
    mainClass.set("com.integrallis.memory.bench.TrunkForgetSafetySweep")
    classpath = sourceSets["main"].runtimeClasspath
    maxHeapSize = providers.gradleProperty("trunkHeap").getOrElse("8g")
    val label = providers.gradleProperty("trunkLabel").getOrElse("arms")
    val outDir =
        providers.gradleProperty("trunkOut").getOrElse("benchmark-results/2026-11-08-trunk-forget-safety/raw")
    providers.gradleProperty("trunkRemoval").orNull?.let { systemProperty("trunk.removal", it) }
    val datasets =
        providers.gradleProperty("memoryDatasets").map { File(it) }
            .getOrElse(rootProject.projectDir.resolveSibling("memory-datasets"))
    args(
        rootProject.layout.projectDirectory.file("$outDir/result-$label.json").asFile.absolutePath,
        datasets.resolve("cache/longmemeval-s.json").absolutePath,
        datasets.resolve("cache/mab-cr-claims.json").absolutePath,
    )
}

tasks.register<JavaExec>("summarySurvivalSweep") {
    group = "application"
    description = "Measures gold-answer survival through each summarising pass (#265, C6/C23)."
    mainClass.set("com.integrallis.memory.bench.SummarySurvivalSweep")
    classpath = sourceSets["main"].runtimeClasspath
    maxHeapSize = providers.gradleProperty("survivalHeap").getOrElse("6g")
    // -Psurvival.arms=extractive,consolidate,fanin:8,wm  -Psurvival.limit=10
    // -Psurvival.datasets=longmemeval-s,locomo  -Psurvival.summarizer=verbatim|<coordinate>
    // -Psurvival.wmTokens=1500
    // -Psurvival.caseIds=<id,id,..>  or  -Psurvival.sample=<n>:<seed>
    // -Psurvival.arms=claims,claims:spo-episodic,claims:bare-episodic (C11, #277; verbatim only)
    // -Psurvival.protocol=benchmark-results/<record>/README.md
    // -Psurvival.readAt=question|latest-event (where the claims arms read validity; #277 follow-up)
    // -Psurvival.passAt=question|latest-event (where the claims arms run the pass; needs readAt=latest-event)
    listOf("arms", "limit", "datasets", "summarizer", "wmTokens", "caseIds", "sample", "protocol", "wallSeconds", "readAt", "passAt").forEach { key ->
        providers.gradleProperty("survival.$key").orNull?.let { systemProperty("memory.bench.survival.$key", it) }
    }
    val datasets =
        providers.gradleProperty("memoryDatasets").map { File(it) }
            .getOrElse(rootProject.projectDir.resolveSibling("memory-datasets"))
    val out = providers.gradleProperty("survivalOut").getOrElse("build/survival/result.json")
    args(datasets.absolutePath, out, out.removeSuffix(".json") + ".md")
}

tasks.register<JavaExec>("staleTierSweep") {
    group = "application"
    description = "Measures how often a consolidation summary carries a superseded value."
    mainClass.set("com.integrallis.memory.bench.StaleTierSweep")
    classpath = sourceSets["main"].runtimeClasspath
    // The store keeps every summary version, and with the verbatim summariser a re-derived global
    // is the whole context so far: after the fix the 262k context holds thousands of them, which
    // ran out of an 8 GB heap. -PstaleHeap raises it.
    maxHeapSize = providers.gradleProperty("staleHeap").getOrElse("8g")
    val label = providers.gradleProperty("staleLabel").getOrElse("main")
    // Diagnostic subsets: -Pstale.only=<dataset>, -Pstale.tiers=server,fine, -Pstale.diagnose=true.
    listOf("only", "tiers", "diagnose").forEach { key ->
        providers.gradleProperty("stale.$key").orNull?.let { systemProperty("memory.bench.stale.$key", it) }
    }
    val datasets =
        providers.gradleProperty("memoryDatasets").map { File(it) }
            .getOrElse(rootProject.projectDir.resolveSibling("memory-datasets"))
    args(
        rootProject.layout.projectDirectory
            .file("benchmark-results/2026-11-08-c10-stale-tier/result-$label.json").asFile.absolutePath,
        datasets.resolve("cache/longmemeval-s.json").absolutePath,
        datasets.resolve("cache/mab-cr-claims.json").absolutePath,
    )
}

// #210: replays LongMemEval ingest and recall on both score scales of the vectors route (pre- and
// post-#209). Protocol: benchmark-results/2026-11-04-index-scale-impact/README.md. Reads vectors
// from the embedding cache only; no model is opened. Paths default to the sibling checkouts and
// can be overridden with -PmemoryDatasets=<dir> and -PmemoryResearch=<dir>.
tasks.register<JavaExec>("indexScaleReplay") {
    group = "application"
    description = "Replays recorded LongMemEval ingests on the raw and the (1+cos)/2 score scales."
    mainClass.set("com.integrallis.memory.bench.IndexScaleReplay")
    classpath = sourceSets["main"].runtimeClasspath
    val datasets = providers.gradleProperty("memoryDatasets")
        .orElse(rootProject.projectDir.resolveSibling("memory-datasets").absolutePath).get()
    val research = providers.gradleProperty("memoryResearch")
        .orElse(rootProject.projectDir.resolveSibling("memory-research").absolutePath).get()
    val embeddings = "$datasets/embeddings"
    args(
        rootProject.layout.projectDirectory
            .file("benchmark-results/2026-11-04-index-scale-impact/raw/replay.jsonl").asFile.absolutePath,
        layout.buildDirectory.dir("index-scale-cache").get().asFile.absolutePath,
        "longmemeval-s=$datasets/cache/longmemeval-s.json",
        "longmemeval-oracle=$research/reference_repos/graphiti/tests/evals/data/longmemeval_data/longmemeval_oracle.json",
        "--sources",
        "$embeddings/8abc2805873cd76c6771768874f08411.vec",
        "$embeddings/q184-2026-11-05/gemma-300m/none/longmemeval/8abc2805873cd76c6771768874f08411.vec",
        "$embeddings/w0.1-2026-11-01/gemma-300m-box-a-final.vec",
        "$embeddings/w0.1-2026-11-01/gemma-300m-shard-a-snapshot.vec",
        "$embeddings/w0.1-2026-11-01/gemma-300m-shard-b2.vec",
    )
}

// #339: vector generations and bytes per memory operation on the persistent route, with every
// recall's ranking recorded. Protocol: benchmark-results/2026-11-09-vector-commit-cadence/README.md.
tasks.register<JavaExec>("vectorCommitCadence") {
    group = "application"
    description = "Measures vector generations and bytes per memory operation on the persistent route."
    mainClass.set("com.integrallis.memory.bench.VectorCommitCadence")
    classpath = sourceSets["main"].runtimeClasspath
}

// #25: prepared published-code citations; no model, network or timing claim.
tasks.register<JavaExec>("citationValidationSweep") {
    group = "application"
    description = "Checks labelled source citations with the shipped file validator."
    systemProperty("citation.commit", providers.gradleProperty("citationCommit").getOrElse("unrecorded"))
    mainClass.set("com.integrallis.memory.bench.CitationValidationSweep")
    classpath = sourceSets["main"].runtimeClasspath
    doFirst {
        args(
            providers.gradleProperty("citationCorpus").get(),
            providers.gradleProperty("citationRoot").get(),
            providers.gradleProperty("citationOutput").get(),
        )
    }
}

// #28: proposal-only applicability, never reader-quality or inference timing.
tasks.register<JavaExec>("dreamStageApplicability") {
    group = "application"
    description = "Observes each shipped dreaming stage on native conversation snapshots."
    mainClass.set("com.integrallis.memory.bench.DreamStageApplicability")
    classpath = sourceSets["main"].runtimeClasspath
}

// #522: isolated native-corpus packing comparison, with the published tokenizer marker.
tasks.register<JavaExec>("contextSliceCoverage") {
    group = "application"
    description = "Compares optional intent budget slices on native published corpora."
    mainClass.set("com.integrallis.memory.bench.ContextSliceCoverage")
    classpath = sourceSets["main"].runtimeClasspath + localReaderModels
    maxHeapSize = "4g"
}

// #521: native session representation and scoped expansion qualification.
tasks.register<JavaExec>("tieredContextCoverage") {
    group = "application"
    description = "Measures full, summary and pointer coverage through scoped expansion."
    mainClass.set("com.integrallis.memory.bench.TieredContextCoverage")
    classpath = sourceSets["main"].runtimeClasspath + localReaderModels
}
