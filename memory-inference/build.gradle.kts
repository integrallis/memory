// memory-inference — Embedder, Reranker, ChatCompleter, and Extractor implementations over models and modeljars.

dependencies {
    api(project(":memory-api"))

    // ModelJars resolves a model marker on the classpath, verifies its weights, and hands back a
    // ready backend — so inference runs in this process with no server to stand up.
    implementation("org.modeljars:modeljars:${providers.gradleProperty("modeljarsVersion").get()}")
    // Keep inference-only applications on the same tested Vectors runtime as the store.
    // A direct runtime dependency also carries the pin in the published Maven POM.
    runtimeOnly("com.integrallis:vectors-core:${providers.gradleProperty("vectorsVersion").get()}")
    // The chat replay fixture's JSON (ChatReplay). Already on the runtime classpath through
    // ModelJars at this version; declared because this module now calls it directly.
    implementation("com.fasterxml.jackson.core:jackson-core:2.22.3")

    // Exercising the whole pipeline on real vectors needs the engine and its default stores.
    testImplementation(project(":memory-core"))
    testImplementation(project(":memory-store-embedded"))

    // A qualified embedding model, 384 dimensions — the smallest that ships. Present only for
    // tests; weights are fetched and verified on first use, and the test skips without them.
    testRuntimeOnly(
        "org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2"
    )
    // The server's default embedder (#466): its rotary position state is what concurrent calls
    // raced on. Opened offline by ConcurrentEmbeddingTest, so a build without its weights cached
    // skips that case rather than downloading them.
    testRuntimeOnly("org.modeljars.huggingface:ggml-org.embeddinggemma-300m-gguf.q8_0:3.0.0-q8_0.1")

    // The smallest qualified chat model the repository already uses (demos/workbench), for the
    // chat replay fixture RealModelRecordTest re-records on request. Only the marker is fetched
    // by default; its weights load only when that opt-in test runs.
    testRuntimeOnly("org.modeljars.huggingface:huggingfacetb.smollm2-360m-instruct-gguf.q8_0:2.0.0-q8_0.1")
}

// -PchatReplay.record=true re-records the committed chat replay fixture from the real model
// (RealModelRecordTest); without it that test skips and the committed fixture is only replayed.
// models#392: two chat runtimes in one JVM, each with its own per-load context bound. The chat
// fixture's only qualified backend is rust-ffm, which needs native access, as memory-server's launch
// line grants. Its own task, so the module's other tests keep the routing they were written for.
val contextBoundTest =
    tasks.register<Test>("contextBoundTest") {
        group = "verification"
        description = "Per-load context bounds on two real chat runtimes in one JVM (models#392)."
        testClassesDirs = sourceSets["test"].output.classesDirs
        classpath = sourceSets["test"].runtimeClasspath
        filter { includeTestsMatching("com.integrallis.memory.inference.LocalChatModelContextBoundTest") }
        jvmArgs("--enable-native-access=ALL-UNNAMED")
        maxHeapSize = "2g"
    }

tasks.named("check") { dependsOn(contextBoundTest) }

tasks.named<Test>("test") {
    filter { excludeTestsMatching("com.integrallis.memory.inference.LocalChatModelContextBoundTest") }
    if (providers.gradleProperty("chatReplay.record").getOrElse("false").toBoolean()) {
        systemProperty(
            "memory.chatReplay.recordDir",
            layout.projectDirectory.dir("src/test/resources/chat-replay").asFile.absolutePath,
        )
        // The qualified backend is native (rust-ffm), as for memory-server's launch line.
        jvmArgs("--enable-native-access=ALL-UNNAMED")
        maxHeapSize = "2g"
        outputs.upToDateWhen { false }
    }
}
