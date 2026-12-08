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
    // `memory mcp` (#46): the MCP server (memory-mcp-server, over the MCP Java SDK, MIT) served
    // over stdio on the embedded store this command line opens.
    implementation(project(":memory-mcp-server"))
    implementation(project(":memory-mcp"))
    // The default embedder's marker, the same qualified model memory-mcp-server ships; weights are
    // fetched and verified on first use, and no test loads them (tests pass a stub embedder).
    runtimeOnly(
        "org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2"
    )
    // The reranker's marker (#468), the cross-encoder memory-server runs when its rerank stage is
    // on. Only the marker ships: the weights are fetched and verified on first use, and only when
    // rerank is turned on (it is off by default). Tests rerank with a fixture.
    runtimeOnly(
        "org.modeljars.huggingface:cstr.ms-marco-minilm-l-6-v2-gguf.q4_k_imatrix_g7c_f7:2.0.0-q4_k_imatrix_g7c_f7.2"
    )
    implementation("info.picocli:picocli:4.7.7")
    // picocli's annotation processor (Apache-2.0, compile time only) writes the reflection
    // configuration native-image needs for the command classes (#409): without it the native
    // binary starts and fails creating the version provider by reflection.
    annotationProcessor("info.picocli:picocli-codegen:4.7.7")
    // JLine 3: interactive shell (#402). We use only the terminal + reader modules, not the fat
    // jar that bundles JNI/JNA/Jansi/FFM providers, and jline-native (JNI stubs) is excluded: the
    // exec (dumb) provider is pure Java and sufficient for the CLI shell, and native-image would
    // otherwise register the JNI providers' types. (These were tried against #409's shared-library
    // output, which they did not cause: see sharedLibrary in graalvmNative below.)
    implementation("org.jline:jline-terminal:3.29.0") {
      exclude(group = "org.jline", module = "jline-native")
    }
    implementation("org.jline:jline-reader:3.29.0") {
      exclude(group = "org.jline", module = "jline-native")
    }
    implementation("tools.jackson.core:jackson-databind:3.1.4")
    implementation("tools.jackson.dataformat:jackson-dataformat-yaml:3.1.4")
    // The MCP Java SDK's stock client (MIT), which McpCommandTest drives `memory mcp` with.
    testImplementation("io.modelcontextprotocol.sdk:mcp:2.1.0")
}

graalvmNative {
    binaries {
        named("main") {
            imageName.set("memory")
            mainClass.set("com.integrallis.memory.cli.MemoryCliMain")
            // An executable, stated (#409). The native build tools plugin (0.10.6) sets the main
            // binary's sharedLibrary convention to true whenever `java-library` is applied, and the
            // root build applies it to every module, so the plugin passed `--shared` and native-image
            // wrote memory.dylib / memory.so instead of a command.
            sharedLibrary.set(false)
            buildArgs.add("--add-modules=jdk.incubator.vector")
            buildArgs.add("--enable-native-access=ALL-UNNAMED")
            // The embedded store maps its files through shared FFM arenas (Arena.ofShared); the
            // image refuses them at run time without this (smoke test: "Support for Arena.ofShared
            // is not active"). It needs GraalVM 25.1.3 or later (the workflow pins 25.6): on 25.0.4
            // the image build failed in SubstrateOptimizeSharedArenaAccessPhase ("After inserting
            // all session checks call ...AbstractLayout.varHandleInternal was not inlined and could
            // access a session"), fixed by oracle/graal#13334 (#509).
            buildArgs.add("-H:+SharedArenaSupport")
            // GraalVM refuses shared arenas together with its Vector API intrinsics (GR-65162: "Support
            // for Arena.ofShared ... is not available with Vector API support"). VectorAPISupport
            // defaults to on from 25.1 and was off on 25.0.4, so turning it off keeps the image's
            // Vector API code where it was on 25.0.4. The JVM build is unaffected.
            // The release ships the image without the jsvml/sleef library nativeCompile writes
            // beside it, which rests partly on this flag (packaging/native/README.md);
            // packaging/test/test_templates.py fails if the effective setting is not "-".
            buildArgs.add("-H:-VectorAPISupport")
            // The embedder's FFM downcalls (Models' NativeKernelLibrary) are registered in
            // src/main/resources/META-INF/native-image/com.integrallis/memory-cli/
            // reachability-metadata.json: one entry per FunctionDescriptor constant in
            // NativeKernelLibrary (models 0.5.22), the ones it links with Linker.Option.critical(true)
            // marked critical, so lazily linked kernels are covered too, not only the nine the
            // smoke's remember and recall link ("MissingForeignRegistrationError: Cannot perform
            // downcall with leaf type (long)int" without it). A Models upgrade that adds or changes
            // a descriptor needs this file updated; the smoke catches the descriptors it reaches.
            // The embedder loads a native library through JNI; GraalVM needs to see those classes.
            buildArgs.add("-H:+ReportExceptionStackTraces")
            // The embedder's resources (#509, found by the smoke's embedded remember): ModelJars
            // reads the model marker's META-INF/modeljars/*, and Models its native kernel under
            // META-INF/models/native/<os-arch>/; the image held neither ("No ModelJars RAG
            // qualification resources found", then "no Models native-kernel artifact").
            buildArgs.add("-H:IncludeResources=META-INF/modeljars/.*")
            buildArgs.add("-H:IncludeResources=META-INF/models/.*")
            // The weights are fetched over https on first use; native-image enables only http and
            // file by default ("Accessing a URL protocol that was not enabled").
            buildArgs.add("--enable-url-protocols=https")
            // JLine terminal + reader modules are pure Java; the fat jar's bundled JNI/JNA/FFM
            // providers are excluded. If JLine's auto-discovery still fires, force dumb.
            buildArgs.add("-Djline.terminal.type=dumb")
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

// The JVM build install.sh falls back to where a release has no native image for the platform
// (#509): installDist's tree as one gzipped tar, memory-cli.tar.gz with top directory memory-cli/,
// named here once. native-image.yml uploads it from this path and release-assets publishes it as
// memory-<tag>-jvm.tar.gz; ReleaseAssetsTest runs that step and install.sh against its output, so
// the names cannot drift apart.
val jvmArchive = tasks.named<Tar>("distTar") {
    compression = Compression.GZIP
    // The distribution plugin names the archive's top directory after the file name less its
    // extension, so stating the extension makes that directory memory-cli/.
    archiveExtension = "tar.gz"
    archiveFileName = "memory-cli.tar.gz"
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
    // InstallScriptTest installs the real JVM archive; ReleaseAssetsTest runs the workflow's
    // release-assets step, and both read the build's Java toolchain version (#509).
    inputs.file(jvmArchive.flatMap { it.archiveFile }).withPropertyName("jvmArchive")
    systemProperty("memory.cli.jvmArchive", jvmArchive.get().archiveFile.get().asFile.absolutePath)
    val nativeWorkflow = rootProject.layout.projectDirectory.file(".github/workflows/native-image.yml")
    val rootBuild = rootProject.layout.projectDirectory.file("build.gradle.kts")
    systemProperty("memory.native.workflow", nativeWorkflow.asFile.absolutePath)
    systemProperty("memory.root.build", rootBuild.asFile.absolutePath)
    inputs.file(nativeWorkflow).withPropertyName("nativeWorkflow")
    inputs.file(rootBuild).withPropertyName("rootBuild")
    inputs.dir(cliDocs).withPropertyName("cliDocs")
    // InstallScriptTest runs this script: a change to it reruns the tests rather than reusing them.
    inputs.file(rootProject.layout.projectDirectory.file("install.sh")).withPropertyName("installScript")
}

// -Pcli.realReranker=true runs RealRerankerCliTest, which fetches and loads the shipped reranker
// (#468); without it that test skips, and every other test reranks with a fixture.
tasks.named<Test>("test") {
    if (providers.gradleProperty("cli.realReranker").getOrElse("false").toBoolean()) {
        systemProperty("memory.cli.realReranker", "true")
        jvmArgs(launcherJvmArgs)
        outputs.upToDateWhen { false }
    }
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

// picocli-codegen names its generated native-image configuration after the project (#409).
tasks.named<JavaCompile>("compileJava") {
    options.compilerArgs.add("-Aproject=com.integrallis/memory-cli")
}
