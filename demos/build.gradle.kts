// demos — Runnable end-to-end demonstrations, ported from the reference system's workbench
// scenarios. These are the acceptance harness: if a scenario cannot run against the real stack
// with real in-process models, the library is not yet usable, whatever the unit tests say.

plugins {
    application
}

dependencies {
    implementation(project(":memory-core"))
    implementation(project(":memory-security"))
    implementation(project(":memory-store-embedded"))
    implementation(project(":memory-inference"))

    // The demo drives real generation directly, so it needs the model runtime on its own
    // classpath — memory-inference keeps these implementation-scoped on purpose.
    implementation("org.modeljars:modeljars:${providers.gradleProperty("modeljarsVersion").get()}")
    implementation("com.integrallis:models-runtime:${providers.gradleProperty("modelsVersion").get()}")

    // Local-dev shim, and a finding this demo surfaced: every generation qualification in the
    // local catalog is rust-ffm, and the published backend-native jar ships no platform natives
    // (they are bundled only in aggregate-release builds). Until backend-native publishes
    // per-platform artifacts, the demo takes the models repo's generated resources directly.
    runtimeOnly(
        files(
            "${rootProject.projectDir}/../models/backend-native/build/generated/native-platform-resources"
        )
    )

    // Real in-process models: embeddings and, for extraction and answer synthesis, a small chat
    // model. Marker jars only; weights resolve on first use.
    runtimeOnly(
        "org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2"
    )
    runtimeOnly("org.modeljars.huggingface:ggml-org.qwen3-0.6b-gguf.q4_0:3.0.0-q4_0.1")
}

application {
    mainClass.set("com.integrallis.memory.demos.WorkbenchScenarios")
    applicationDefaultJvmArgs =
        listOf("--add-modules=jdk.incubator.vector", "--enable-native-access=ALL-UNNAMED", "-Xmx6g")
}

tasks.withType<JavaExec> {
    jvmArgs("--add-modules=jdk.incubator.vector", "--enable-native-access=ALL-UNNAMED", "-Xmx6g")
}
