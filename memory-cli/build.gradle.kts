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
    implementation("info.picocli:picocli:4.7.7")
    implementation("tools.jackson.core:jackson-databind:3.1.4")
    implementation("tools.jackson.dataformat:jackson-dataformat-yaml:3.1.4")
}

application {
    applicationName = "memory"
    mainClass = "com.integrallis.memory.cli.MemoryCliMain"
    // No JVM flags yet: no C0 command embeds, so the Vector API module and native access are not
    // needed, and the incubator warning would land on stderr, where error documents go. The
    // embedded memory verbs add them with the embedder.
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
