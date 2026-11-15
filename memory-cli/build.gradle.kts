// memory-cli — one `memory` command over the facade (embedded, --store) or memory-server (remote,
// --server), with a tested machine contract: versioned JSON/NDJSON/YAML output, documented exit
// codes, and a command schema generated from the parser (#128, phase C0).
//
// picocli 4.7.7 (Apache-2.0) parses; Jackson 3 (Apache-2.0) writes JSON and YAML and reads the
// server's responses. Held to the library gates but not in publishedModuleNames: it is a runnable
// application, and whether it ships to Central is decided with the first release that wants it.

plugins {
    application
    id("org.graalvm.buildtools.native") version "0.10.6"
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
    // JLine 3: interactive shell with history, completion, line editing (#402). BSD-2, permissive.
    implementation("org.jline:jline:3.29.0")
    implementation("tools.jackson.core:jackson-databind:3.1.4")
    implementation("tools.jackson.dataformat:jackson-dataformat-yaml:3.1.4")
}

graalvmNative {
    binaries {
        named("main") {
            imageName.set("memory")
            mainClass.set("com.integrallis.memory.cli.MemoryCliMain")
            buildArgs.add("--add-modules=jdk.incubator.vector")
            buildArgs.add("--enable-native-access=ALL-UNNAMED")
            // The embedder loads a native library through JNI; GraalVM needs to see those classes.
            buildArgs.add("-H:+ReportExceptionStackTraces")
            // JLine loads native libraries (JNI/JNA/FFM) and must NOT be initialized at build
            // time: doing so causes macOS to produce a .dylib instead of an executable,
            // and causes Linux to segfault when JLine tries to extract and load its native
            // library during image generation (#409). JLine ships its own reachability
            // metadata (reflection, resources, JNI) which handles inclusion; initialization
            // must be deferred to runtime.
            buildArgs.add("--initialize-at-run-time=org.jline")
            // picocli has its own native-image reachability metadata; our CLI classes do not need
            // build-time init.
            // Jackson 3.x is used for JSON and YAML parsing; its mappers hold static caches that
            // must be resolved at build time or they end up in the heap uninitialized (#409).
            buildArgs.add("--initialize-at-build-time=tools.jackson.core")
            buildArgs.add("--initialize-at-build-time=tools.jackson.databind")
            buildArgs.add("--initialize-at-build-time=tools.jackson.dataformat")
            // Jackson 2.x annotations are pulled in as a transitive dependency and also populate
            // the image heap (JsonInclude.Value constants used by the mapper configuration).
            buildArgs.add("--initialize-at-build-time=com.fasterxml.jackson.annotation")
            // SnakeYAML engine v2 is used by Jackson YAML dataformat; its enum constants are
            // referenced statically during mapper setup.
            buildArgs.add("--initialize-at-build-time=org.snakeyaml.engine")
        }
    }
}

// The embedder needs the Vector API and native access. The JVM prints its incubator-module warning
// on stderr at startup; stdout carries only documents, so json and ndjson consumers are unaffected,
// which ChildProcessTest proves by launching with exactly these flags.
val launcherJvmArgs = listOf("--add-modules=jdk.incubator.vector", "--enable-native-access=ALL-UNNAMED")

application {
    applicationName = "memory"
    mainClass.set("com.integrallis.memory.cli.MemoryCliMain")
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
    systemProperty("memory.install.script", rootProject.layout.projectDirectory.file("install.sh").asFile.absolutePath)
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
