// memory-langchain4j — LangChain4j adapters: a listener that captures each AI Service invocation
// into working memory, a ContentRetriever over secured recall, and an optional ChatMemoryStore over
// working-memory sessions, plus a ToolProvider over memory-mcp's shared catalog.
//
// Same family pattern as memory-spring-ai: one artifact, compileOnly framework deps, application
// owns the version, baseline overridable with -Plangchain4jVersion for the compat matrix.
// The baseline lives only in gradle.properties; verifyFrameworkVersions (root build) asserts what
// resolves. LangChain4j 0.x is out of scope (different store interfaces), as in vectors and models.
//
// Main code compiles against langchain4j-core (the listener and event types live there) and, for
// ChatMemoryProvider, the langchain4j module; the tests use both for a real AiServices proxy.

val langchain4jVersion = providers.gradleProperty("langchain4jVersion").get()

dependencies {
    api(project(":memory-api"))
    api(project(":memory-mcp"))
    implementation(project(":memory-core"))
    implementation(project(":memory-security"))
    implementation("tools.jackson.core:jackson-databind:3.1.4")

    compileOnly("dev.langchain4j:langchain4j-core:$langchain4jVersion")
    // ChatMemoryProvider, which MemoryChatMemoryProvider implements (#349), lives in the AI
    // Services module on every supported line, not in langchain4j-core. compileOnly, as core is:
    // an application using AI Services has it already.
    compileOnly("dev.langchain4j:langchain4j:$langchain4jVersion")

    testImplementation("dev.langchain4j:langchain4j-core:$langchain4jVersion")
    testImplementation("dev.langchain4j:langchain4j:$langchain4jVersion")
    testImplementation(project(":memory-store-embedded"))
    // Secret redaction on write (#463) is installed on the facade's sessions; the adapter test
    // writes through memory.sessions() as an application using the facade does.
    testImplementation(project(":memory-facade"))
}

// Tests that need LangChain4j 1.17.0+ at compile time (@CompensateFor, #349) live in their own
// directory, compiled only for those lines.
val langchain4jMinor = langchain4jVersion.split(".").let { it[0].toInt() * 1000 + it[1].toInt() }
if (langchain4jMinor >= 1017) {
    sourceSets.named("test") { java.srcDir("src/test-compensation/java") }
}
