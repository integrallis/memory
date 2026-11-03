// memory-spring-ai — Spring AI adapters: an advisor that captures each exchange into working
// memory, an advisor that grounds answers in recalled memories, and auto-configuration. The
// library does not implement ChatMemory: history stays with Spring AI's own short-term mechanism
// (chat memory today, Spring AI Session's event-sourced history as it replaces it); this is the
// long-term layer beside it.
//
// Family pattern (vectors/models): ONE artifact across Spring AI 1.1.x and 2.0.x. Framework
// dependencies are compileOnly so the application's BOM owns versions at runtime; the baseline
// below is what we compile against, and -PspringAiVersion lets the compat matrix rebuild against
// every supported line. Never add org.springframework.* to the published POM.

val springAiVersion = providers.gradleProperty("springAiVersion").getOrElse("2.0.0")

dependencies {
    api(project(":memory-api"))
    implementation(project(":memory-core"))
    implementation(project(":memory-security"))

    api(project(":memory-facade"))

    compileOnly("org.springframework.boot:spring-boot-autoconfigure:4.1.0")
    compileOnly("org.springframework.ai:spring-ai-client-chat:$springAiVersion")
    compileOnly("org.springframework.ai:spring-ai-model:$springAiVersion")

    testImplementation("org.springframework.boot:spring-boot-autoconfigure:4.1.0")
    testImplementation("org.springframework.boot:spring-boot-test:4.1.0")
    testImplementation("org.springframework.ai:spring-ai-client-chat:$springAiVersion")
    testImplementation("org.springframework.ai:spring-ai-model:$springAiVersion")
    testImplementation(project(":memory-store-embedded"))
    // #13: AutoMemoryTools reads the projection fixture in a test. Pinned: the format's contract
    // with it is the prose in this version's @Tool descriptions, which the test reads from the jar.
    testImplementation("org.springaicommunity:spring-ai-agent-utils:0.13.0")
}
