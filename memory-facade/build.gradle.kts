// memory-facade — The one-stop plain-Java entry point: assembles stores, security, sessions,
// extraction, admission and lifecycle behind a single builder. What an application depends on
// when it wants the memory server as a library; what the server module boots from.

dependencies {
    api(project(":memory-api"))
    api(project(":memory-core"))
    api(project(":memory-security"))

    // The paved road ships batteries: with no stores configured, the embedded in-JVM ones stand
    // up. Applications bringing their own stores pay nothing for these; they are tiny.
    implementation(project(":memory-store-embedded"))

    // The object-store floor (#61) is reached through persistentIn(DurableStorage); its facade
    // tests open it over a real local-file backend. Test scope only: the facade does not depend on
    // vectors.
    testImplementation(project(":memory-store-vectors"))
}

// The README's Java quick starts (#185) are compiled, and the library one is run, by
// ReadmeSnippetsTest against the modules a reader depends on: this one, the inference module, both
// framework adapters at the gradle.properties baselines, and the embedder marker the library quick
// start names. A configuration of its own, so none of it reaches this module's test classpath: the
// test hands the files to javac and to an isolated class loader. The README is a test input, so an
// edited snippet re-runs the test.
val readmeSnippets: Configuration by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
}

dependencies {
    readmeSnippets(project(":memory-inference"))
    readmeSnippets(project(":memory-spring-ai"))
    readmeSnippets(project(":memory-langchain4j"))
    readmeSnippets(
        "org.springframework.ai:spring-ai-client-chat:${providers.gradleProperty("springAiVersion").get()}"
    )
    readmeSnippets(
        "org.springframework.boot:spring-boot-autoconfigure:" +
            providers.gradleProperty("springBootVersion").get()
    )
    readmeSnippets("dev.langchain4j:langchain4j:${providers.gradleProperty("langchain4jVersion").get()}")
    readmeSnippets(
        "org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2"
    )
}

tasks.named<Test>("test") {
    val readme = rootProject.layout.projectDirectory.file("README.md")
    val snippetClasspath = files(sourceSets.main.map { it.output }, readmeSnippets)
    inputs.file(readme).withPropertyName("readme").withPathSensitivity(PathSensitivity.NONE)
    inputs.files(snippetClasspath)
        .withPropertyName("readmeSnippetClasspath")
        .withNormalizer(ClasspathNormalizer::class)
    val version = project.version.toString()
    jvmArgumentProviders.add(
        CommandLineArgumentProvider {
            listOf(
                "-Dmemory.readme=${readme.asFile.absolutePath}",
                "-Dmemory.readme.classpath=${snippetClasspath.asPath}",
                "-Dmemory.readme.version=$version",
            )
        }
    )
}
