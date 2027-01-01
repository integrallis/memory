// memory-spring-ai-session — Spring AI Session (2.1) on memory's own store (#444): a
// SessionRepository over memory-store-embedded's DocumentStore, so an application's session event
// log and its long-term memory live in one store, and the auto-configuration that registers it.
//
// The Session API exists only from Spring AI 2.1, so this module compiles against that line and has
// one compat cell; memory-spring-ai stays one artifact across 1.1/2.0/2.1. The same family rules
// apply: framework dependencies are compileOnly so the application's BOM owns them at runtime
// (verifyPomFrameworkGroups fails the build if one reaches the POM), and the versions come from
// gradle.properties with no literal fallback, overridable for the matrix.

val springAiSessionVersion = providers.gradleProperty("springAiSessionVersion").get()
val springBootSessionVersion = providers.gradleProperty("springBootSessionVersion").get()

dependencies {
    api(project(":memory-api"))
    api(project(":memory-spring-ai"))
    implementation(project(":memory-core"))
    implementation(project(":memory-inference"))
    implementation(project(":memory-store-embedded"))

    compileOnly("org.springframework.ai:spring-ai-session:$springAiSessionVersion")
    compileOnly("org.springframework.ai:spring-ai-client-chat:$springAiSessionVersion")
    compileOnly("org.springframework.boot:spring-boot-autoconfigure:$springBootSessionVersion")
    // SessionServiceDecorator, through which capture from the session log is applied (#446); the
    // capture auto-configuration is conditional on it being present.
    compileOnly("org.springframework.ai:spring-ai-autoconfigure-model-session:$springAiSessionVersion")

    testRuntimeOnly("org.modeljars.huggingface:ggml-org.qwen3-0.6b-gguf.q4_0:3.0.0-q4_0.1")
    // The #447 dialogue-summary runner (DialogueSummaryRun) reads and writes JSON lines.
    testImplementation("com.fasterxml.jackson.core:jackson-databind:2.21.4")
    testImplementation("org.springframework.ai:spring-ai-session:$springAiSessionVersion")
    testImplementation("org.springframework.ai:spring-ai-client-chat:$springAiSessionVersion")
    testImplementation("org.springframework.ai:spring-ai-autoconfigure-model-session:$springAiSessionVersion")
    // The real advisor loop (SessionAdvisors) the forwarding and capture tests drive (#445, #446).
    testImplementation("org.springframework.ai:spring-ai-session-advisor:$springAiSessionVersion")
    testImplementation("org.springframework.boot:spring-boot-autoconfigure:$springBootSessionVersion")
    testImplementation("org.springframework.boot:spring-boot-test:$springBootSessionVersion")
    // The contract every SessionRepository must pass, run unmodified. Not transitive: the jar's
    // other fixtures pull a servlet container, a mock web server and JUnit 6, none of which the
    // contract class uses; it needs only spring-ai-session, JUnit Jupiter and AssertJ.
    testImplementation("org.springframework.ai:spring-ai-test:$springAiSessionVersion") {
        isTransitive = false
    }
}

// The #447 dialogue-summary qualification's candidates (benchmark-results/2027-01-01-447-dialogue-
// summary-faithfulness). Only the runner's classpath carries these markers; a marker is a small jar
// that names pinned weights, which download on a summary's first open, never at build time.
val dialogueSummaryModels: Configuration by configurations.creating
dependencies {
    listOf(
        "huggingfacetb.smollm2-360m-instruct-gguf.q8_0:2.0.0-q8_0.1",
        "qwen.qwen2.5-0.5b-instruct-gguf.q4_k_m:2.5.0-q4_k_m.1",
        "unsloth.qwen3.5-0.8b-gguf.q4_k_m:3.5.0-q4_k_m.1",
        "huggingfacetb.smollm2-1.7b-instruct-gguf.q4_k_m:2.0.0-q4_k_m.1",
        "qwen.qwen2.5-1.5b-instruct-gguf.q4_k_m:2.5.0-q4_k_m.1",
        "mradermacher.mixture-summarizer-qwen3.5-2b-gguf.q4_k_m:1.0.0-q4_k_m.1",
        "unsloth.qwen3.5-2b-gguf.q4_k_m:3.5.0-q4_k_m.2",
        "qwen.qwen3-1.7b-gguf.q8_0:3.0.0-q8_0.2",
        "ggml-org.smollm3-3b-gguf.q4_k_m:3.0.0-q4_k_m.2",
        "ibm-granite.granite-4.1-3b-gguf.q4_k_m:4.1.0-q4_k_m.2",
        "unsloth.qwen3.5-4b-gguf.q4_k_m:3.5.0-q4_k_m.2",
    ).forEach { dialogueSummaryModels("org.modeljars.huggingface:$it") }
}

// One candidate's summaries: -Pargs="<items.jsonl> <out.jsonl> <modeljars:group:artifact:version>".
tasks.register<JavaExec>("dialogueSummaryRun") {
    description = "Writes one local model's dialogue summaries for the #447 qualification"
    group = "verification"
    classpath = sourceSets["test"].runtimeClasspath + dialogueSummaryModels
    mainClass.set("com.integrallis.memory.spring.ai.session.DialogueSummaryRun")
    jvmArgs("--enable-native-access=ALL-UNNAMED", "--add-modules=jdk.incubator.vector")
    args(providers.gradleProperty("args").getOrElse("").split(" ").filter { it.isNotBlank() })
}

// Explicit live adapter check; the ordinary suite remains offline and model-free.
tasks.named<Test>("test") {
    systemProperty("memory.sessionSummary.live", providers.gradleProperty("sessionSummary.live").getOrElse("false"))
    if (providers.gradleProperty("sessionSummary.live").getOrElse("false").toBoolean()) {
        jvmArgs("--enable-native-access=ALL-UNNAMED")
    }
}
