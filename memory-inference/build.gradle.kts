// memory-inference — Embedder, Reranker, ChatCompleter, and Extractor implementations over models and modeljars.

dependencies {
    api(project(":memory-api"))

    // ModelJars resolves a model marker on the classpath, verifies its weights, and hands back a
    // ready backend — so inference runs in this process with no server to stand up.
    implementation("org.modeljars:modeljars:${providers.gradleProperty("modeljarsVersion").get()}")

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
}
