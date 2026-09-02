// memory-inference — Embedder, Reranker, ChatCompleter, and Extractor implementations over models and modeljars.

dependencies {
    api(project(":memory-api"))

    // ModelJars resolves a model marker on the classpath, verifies its weights, and hands back a
    // ready backend — so inference runs in this process with no server to stand up.
    implementation("org.modeljars:modeljars:${providers.gradleProperty("modeljarsVersion").get()}")
}
