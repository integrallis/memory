// memory-cli — one `memory` command over the facade (embedded, --store) or memory-server (remote,
// --server), with a tested machine contract: versioned JSON/NDJSON/YAML output, documented exit
// codes, and a command schema generated from the parser (#128, phase C0).
//
// picocli 4.7.7 (Apache-2.0) parses; Jackson 3 (Apache-2.0) writes JSON and YAML and reads the
// server's responses. Held to the library gates but not in publishedModuleNames: it is a runnable
// application, and whether it ships to Central is decided with the first release that wants it.

plugins {
    application
}

dependencies {
    implementation(project(":memory-facade"))
    implementation(project(":memory-store-embedded"))
    // The embedded store's embedder: in process, no hosted API (#128 C1).
    implementation(project(":memory-inference"))
    // The persisted vector index (#199): the same VectorCollectionIndex memory-server uses under a
    // data directory, bound to the embedder's recipe.
    implementation(project(":memory-store-vectors"))
    // The default embedder's marker, the same qualified model memory-mcp-server ships; weights are
    // fetched and verified on first use, and no test loads them (tests pass a stub embedder).
    runtimeOnly(
        "org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2"
    )
    implementation("info.picocli:picocli:4.7.7")
    implementation("tools.jackson.core:jackson-databind:3.1.4")
    implementation("tools.jackson.dataformat:jackson-dataformat-yaml:3.1.4")
}

// The embedder needs the Vector API and native access. The JVM prints its incubator-module warning
// on stderr at startup; stdout carries only documents, so json and ndjson consumers are unaffected,
// which ChildProcessTest proves by launching with exactly these flags.
val launcherJvmArgs = listOf("--add-modules=jdk.incubator.vector", "--enable-native-access=ALL-UNNAMED")

application {
    applicationName = "memory"
    mainClass = "com.integrallis.memory.cli.MemoryCliMain"
    applicationDefaultJvmArgs = launcherJvmArgs
}

tasks.named<Jar>("jar") {
    manifest {
        attributes("Implementation-Version" to project.version.toString())
    }
}

// The published command schema and reference, which SchemaDriftTest compares to the parser.
val cliDocs = rootProject.layout.projectDirectory.dir("docs/cli")

tasks.withType<Test>().configureEach {
    systemProperty("memory.cli.docs", cliDocs.asFile.absolutePath)
    systemProperty("memory.cli.jvmArgs", launcherJvmArgs.joinToString(" "))
    inputs.dir(cliDocs).withPropertyName("cliDocs")
}

// Regenerates docs/cli/schema.json from the parser. The drift test fails until this is run after
// a change to any command or option, and the diff is then reviewed like any other.
val writeCliSchema by tasks.registering(JavaExec::class) {
    group = "documentation"
    description = "Write docs/cli/schema.json from the parser"
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass = "com.integrallis.memory.cli.MemoryCliMain"
    args("schema", "-o", "json")
    environment("MEMORY_HOME", layout.buildDirectory.dir("cli-home").get().asFile.absolutePath)
    val target = cliDocs.file("schema.json").asFile
    doFirst { standardOutput = target.outputStream() }
}
