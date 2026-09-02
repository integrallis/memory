// memory-bench — Benchmark harness, including MemoryAgentBench integration.

plugins {
    application
}

dependencies {
    implementation(project(":memory-core"))
    implementation(project(":memory-store-embedded"))
    implementation(project(":memory-inference"))

    // The embedding model the sweep measures against, 384 dimensions.
    runtimeOnly(
        "org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.1"
    )
}

application {
    mainClass.set("com.integrallis.memory.bench.RetrievalSweep")
    applicationDefaultJvmArgs = listOf("--add-modules=jdk.incubator.vector", "--enable-native-access=ALL-UNNAMED")
}

tasks.withType<JavaExec> {
    jvmArgs("--add-modules=jdk.incubator.vector", "--enable-native-access=ALL-UNNAMED")
}
