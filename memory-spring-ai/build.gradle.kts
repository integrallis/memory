// memory-spring-ai — Spring AI adapters: an advisor that captures each exchange into working
// memory, an advisor that grounds answers in recalled memories, and auto-configuration. The
// library does not implement ChatMemory: history stays with Spring AI's own short-term mechanism
// (chat memory today, Spring AI Session's event-sourced history as it replaces it); this is the
// long-term layer beside it.
//
// Family pattern (vectors/models): ONE artifact across Spring AI 1.1.x, 2.0.x and 2.1. Framework
// dependencies are compileOnly so the application's BOM owns versions at runtime; the baseline
// below is what we compile against, and -PspringAiVersion lets the compat matrix rebuild against
// every supported line. Never add org.springframework.* to the published POM (verifyPomFrameworkGroups,
// in the root build, fails the build if one appears).
//
// Both versions come from gradle.properties with no literal fallback, so the baseline lives in one
// place, and both are overridable: Spring Boot must move with Spring AI (each Spring AI line's own
// POMs name the Boot it was built on), so the compat matrix passes -PspringBootVersion alongside
// -PspringAiVersion. The root build's verifyFrameworkVersions asserts what actually resolves.

val springAiVersion = providers.gradleProperty("springAiVersion").get()
val springBootVersion = providers.gradleProperty("springBootVersion").get()

dependencies {
    api(project(":memory-api"))
    implementation(project(":memory-core"))
    implementation(project(":memory-security"))

    api(project(":memory-facade"))

    compileOnly("org.springframework.boot:spring-boot-autoconfigure:$springBootVersion")
    compileOnly("org.springframework.ai:spring-ai-client-chat:$springAiVersion")
    compileOnly("org.springframework.ai:spring-ai-model:$springAiVersion")

    testImplementation("org.springframework.boot:spring-boot-autoconfigure:$springBootVersion")
    testImplementation("org.springframework.boot:spring-boot-test:$springBootVersion")
    testImplementation("org.springframework.ai:spring-ai-client-chat:$springAiVersion")
    testImplementation("org.springframework.ai:spring-ai-model:$springAiVersion")
    testImplementation(project(":memory-store-embedded"))
    // #13: AutoMemoryTools reads the projection fixture in a test. Pinned: the format's contract
    // with it is the prose in this version's @Tool descriptions, which the test reads from the jar.
    testImplementation("org.springaicommunity:spring-ai-agent-utils:0.13.0")
}

// SessionAdvisors is the 2.1 session recipe. Keep its dependency and integration fixtures
// test-only so the same production artifact still compiles on the 1.1 and 2.0 lines.
if (springAiVersion.startsWith("2.1.")) {
    dependencies {
        testImplementation("org.springframework.ai:spring-ai-session-advisor:$springAiVersion")
    }
    sourceSets.test {
        java.srcDir("src/sessionTest/java")
    }
}

// Format the version-specific fixtures even in the baseline build, which does not compile them.
configure<com.diffplug.gradle.spotless.SpotlessExtension> {
    java {
        target("src/**/*.java")
    }
}
