// demos/workbench — The flagship demo: the reference system's agentic-memory workbench, ported to
// this library and restyled in the Integrallis design language (the models landing tokens).
// A demo application: excluded from the library gates, never published.

plugins {
    java
    id("org.springframework.boot") version "4.1.0"
    id("io.spring.dependency-management") version "1.1.7"
}

dependencies {
    implementation(project(":memory-core"))
    implementation(project(":memory-security"))
    // Proposal review (#29): ProposalReview, run over this rig's own stores.
    implementation(project(":memory-facade"))
    implementation(project(":memory-store-embedded"))
    implementation(project(":memory-inference"))
    implementation("org.modeljars:modeljars:${providers.gradleProperty("modeljarsVersion").get()}")
    implementation("com.integrallis:models-runtime:${providers.gradleProperty("modelsVersion").get()}")

    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    compileOnly("org.projectlombok:lombok:1.18.42")
    annotationProcessor("org.projectlombok:lombok:1.18.42")
    implementation("org.springframework.boot:spring-boot-starter-thymeleaf")
    implementation("org.webjars.npm:htmx.org:2.0.4")
    implementation("org.webjars.npm:htmx-ext-sse:2.2.2")
    implementation("io.projectreactor:reactor-core:3.7.1")

    // Spring AI chat via our own adapter over the in-process model — the family's Spring AI
    // support, dogfooded in its own flagship demo.
    // Tracks modelsVersion rather than pinning: a hardcoded copy drifts from the runtime it is
    // meant to match, and the two coming from one property is the point of having the property.
    implementation("com.integrallis:models-spring-ai:${providers.gradleProperty("modelsVersion").get()}")
    // The chat adapter brings models-router's vector database transitively. Align this runnable
    // application's database with Memory's tested pin, including inference-only store setups.
    runtimeOnly("com.integrallis:vectors-db:${providers.gradleProperty("vectorsVersion").get()}")
    implementation("org.springframework.ai:spring-ai-client-chat:${providers.gradleProperty("springAiVersion").get()}")
    implementation("org.springframework.ai:spring-ai-model:${providers.gradleProperty("springAiVersion").get()}")
    implementation("org.springframework.ai:spring-ai-openai:${providers.gradleProperty("springAiVersion").get()}")
    // spring-ai-openai depends on the official SDK's core; the OkHttp client entrypoint the
    // builder needs ships separately.
    implementation("com.openai:openai-java-client-okhttp:4.39.1")

    runtimeOnly(
        "org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2"
    )
    runtimeOnly("org.modeljars.huggingface:huggingfacetb.smollm2-360m-instruct-gguf.q8_0:2.0.0-q8_0.1")

    // Boot's test starter: JUnit and AssertJ at the versions Boot's dependency management aligns.
    testImplementation("org.springframework.boot:spring-boot-starter-test")
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

tasks.withType<org.springframework.boot.gradle.tasks.run.BootRun> {
    jvmArgs("--add-modules=jdk.incubator.vector", "--enable-native-access=ALL-UNNAMED", "-Xmx6g")
    // Boot's "optimized launch" pins the JVM at C1 (-XX:TieredStopAtLevel=1). C1 never
    // intrinsifies the Panama Vector API, so every SIMD op falls back to allocating
    // template code — measured ~100x slower embedding through this task until disabled.
    optimizedLaunch = false
}

// The workbench is a demo application, not a library: nothing links to its javadoc, and javadoc
// cannot see the builders Lombok generates (ScenarioStep.ScenarioStepBuilder), so it refuses the
// sources that return them. Every library module is still checked by CI's javadoc task.
tasks.javadoc {
    enabled = false
}

