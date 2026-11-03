// memory-langchain4j — LangChain4j adapters: ChatMemoryStore over working-memory sessions and a
// ContentRetriever over secured recall.
//
// Same family pattern as memory-spring-ai: one artifact, compileOnly framework deps, application
// owns the version, baseline overridable with -Plangchain4jVersion for the compat matrix.
// LangChain4j 0.x is out of scope (different store interfaces), as in vectors and models.

val langchain4jVersion = providers.gradleProperty("langchain4jVersion").getOrElse("1.23.0")

dependencies {
    api(project(":memory-api"))
    implementation(project(":memory-core"))
    implementation(project(":memory-security"))

    compileOnly("dev.langchain4j:langchain4j-core:$langchain4jVersion")

    testImplementation("dev.langchain4j:langchain4j-core:$langchain4jVersion")
    testImplementation(project(":memory-store-embedded"))
}
