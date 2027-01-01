// memory-server — The library as a bootable REST server: the reference system's API surface
// (read from its controllers, ledgered in PORTING.md) over the facade, so external harnesses —
// MemoryAgentBench first — can benchmark this system and the reference apples-to-apples.
// An application: excluded from the library gates, never published.

import java.util.Properties

plugins {
    java
    jacoco
    id("org.springframework.boot") version "4.1.0"
    id("io.spring.dependency-management") version "1.1.7"
}

dependencies {
    // Optional projection token counter: marker only; weights load when a budget is configured.
    runtimeOnly("org.modeljars.huggingface:ggml-org.qwen3-0.6b-gguf.q4_0:3.0.0-q4_0.1")
    implementation(project(":memory-facade")) // api-exposes memory-api, memory-core, memory-security
    implementation(project(":memory-store-vectors"))
    implementation(project(":memory-mcp"))
    // MCP over HTTP (#46): the stdio server's own binding of the catalog and the projection
    // (memory-mcp-server), served on the SDK's Streamable HTTP servlet transport. The SDK (MIT) is
    // the version memory-mcp-server compiles against.
    implementation(project(":memory-mcp-server"))
    implementation("io.modelcontextprotocol.sdk:mcp:2.1.0")
    implementation(project(":memory-store-embedded"))
    implementation(project(":memory-inference"))
    // memory.server.storage.backend=s3 (#61): vectors-storage compiles S3StorageBackend against the
    // AWS SDK but leaves it to the application (compileOnly there). The version vectors 0.1.36
    // builds against (vectors-storage/build.gradle.kts awsSdkVersion).
    implementation("software.amazon.awssdk:s3:2.55.16")

    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    // Readiness and liveness (#187): /actuator/health is the one path served without the API
    // token, so a container orchestrator or a test harness can wait for the server without one.
    implementation("org.springframework.boot:spring-boot-starter-actuator")

    // The two qualified in-process embedders, selectable via memory.server.embedder.
    runtimeOnly("org.modeljars.huggingface:ggml-org.embeddinggemma-300m-gguf.q8_0:3.0.0-q8_0.1")
    runtimeOnly(
        "org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2"
    )
    // The default local models of the model-backed stages (#201), markers only: the weights
    // download on first use, and `memory up` pulls them up front. Extraction and the summarizer:
    // Qwen3.5 4B (the #134 S1 winner). Rerank: MS MARCO MiniLM-L6 (#134 S3).
    runtimeOnly("org.modeljars.huggingface:unsloth.qwen3.5-4b-gguf.q4_k_m:3.5.0-q4_k_m.2")
    runtimeOnly(
        "org.modeljars.huggingface:cstr.ms-marco-minilm-l-6-v2-gguf.q4_k_imatrix_g7c_f7:2.0.0-q4_k_imatrix_g7c_f7.2"
    )

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    // RealWeightsTrap and RealWeightsDiscovery (the real-weights split) use the launcher API.
    testImplementation("org.junit.platform:junit-platform-launcher")
    // RealWeightsTrapTest opens a ModelJar with an explicit cache directory, which memory-inference
    // never offers; the same pinned version memory-inference brings.
    testImplementation("org.modeljars:modeljars:${property("modeljarsVersion")}")
    // The object-store floor's restore against a real S3-compatible server (#61): SeaweedFS in a
    // container, version from Spring Boot's dependency management. Skipped without Docker
    // locally; CI (ubuntu runners, Docker present) runs it and fails if Docker is missing there.
    testImplementation("org.testcontainers:testcontainers")
    testImplementation("com.integrallis:vectors-storage-testkit:${property("vectorsVersion")}")
    // Assert that S3 cold restore and erasure actually exercise the segmented on-disk format.
    testImplementation("com.integrallis:vectors-db:${property("vectorsVersion")}")
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    // The CLI's parity gate (#128): every command, embedded and against this server on a real port.
    testImplementation(project(":memory-cli"))
    // The turn-cadence parity test (#306): every path that adds a turn, both framework adapters
    // included, against this server's one Memory. Test scope only, at the adapters' baselines.
    testImplementation(project(":memory-langchain4j"))
    testImplementation(project(":memory-spring-ai"))
    testImplementation("dev.langchain4j:langchain4j-core:${property("langchain4jVersion")}")
    testImplementation("dev.langchain4j:langchain4j:${property("langchain4jVersion")}")
    testImplementation("org.springframework.ai:spring-ai-client-chat:${property("springAiVersion")}")
    testImplementation("org.springframework.ai:spring-ai-model:${property("springAiVersion")}")
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

// The source commit this artifact was built from, as a resource the server reads back into its
// construction record and /config (#55). The jar's own version is a SNAPSHOT string that names no
// commit, so two arms built from different commits reported the same build. "unknown" when git is
// unavailable, never a guess. HEAD only: uncommitted changes are not reflected.
val buildCommit: Provider<String> =
    providers
        .exec {
            commandLine("git", "rev-parse", "HEAD")
            isIgnoreExitValue = true
        }
        .standardOutput
        .asText
        .map { it.trim().ifEmpty { "unknown" } }

val generateBuildInfo by tasks.registering {
    val commit = buildCommit
    val output = layout.buildDirectory.dir("generated/build-info")
    inputs.property("commit", commit)
    outputs.dir(output)
    doLast {
        val file = output.get().file("META-INF/memory-server-build.properties").asFile
        file.parentFile.mkdirs()
        file.writeText("commit=" + commit.get() + "\n")
    }
}

sourceSets.main {
    resources.srcDir(generateBuildInfo)
}

tasks.withType<org.springframework.boot.gradle.tasks.run.BootRun> {
    jvmArgs("--add-modules=jdk.incubator.vector", "--enable-native-access=ALL-UNNAMED", "-Xmx4g")
    // Boot's "optimized launch" pins the JVM at C1 (-XX:TieredStopAtLevel=1). C1 never
    // intrinsifies the Panama Vector API, so every SIMD op falls back to allocating
    // template code — measured ~100x slower embedding through this task until disabled.
    optimizedLaunch = false
}

tasks.withType<Test> {
    useJUnitPlatform()
    // #680: every test JVM holds a hosted key, so a fallback gated on the key being present would
    // actually run here and be caught by the hosted-client count; the base URL points at TEST-NET-1
    // (RFC 5737), which routes nowhere, so nothing a test does can reach a vendor with it.
    environment("OPENAI_API_KEY", "test-key-not-a-real-one")
    environment("OPENAI_BASE_URL", "http://192.0.2.1:9/v1")
    doFirst {
        systemProperty("structured.test.classpath", sourceSets.test.get().runtimeClasspath.asPath)
    }
}

// A test that opens real model weights runs in its own JVM with its own heap, one class per JVM, not
// in the shared test JVM beside every cached Spring context, where whether a model fits depended on
// which tests ran first (LocalModelsContextBoundTest: OutOfMemoryError on CI). Such a class carries
// the JUnit tag "real-weights" in any form JUnit honours (inherited, @Nested, meta-annotation).
//
// - `test` excludes the tag, and points ModelJars' weights cache at a path below a regular file, so
//   any route that reaches real weights there fails; RealWeightsTrap records each test whose
//   failure or abort names that path, and `test` fails when any did.
// - realWeightsClasses asks JUnit which classes carry the tag; realWeightsTest runs exactly those,
//   one JVM per class.
// - verifyRealWeightsSplit reads both tasks' results: no class in both, every tagged class in
//   realWeightsTest, and each tag-shape fixture in the task real-weights-fixtures.properties names.
val realWeightsTrapDir = layout.buildDirectory.dir("real-weights-trap")
val realWeightsTrapFile = realWeightsTrapDir.map { it.file("not-a-directory") }
val realWeightsTrapCache = realWeightsTrapFile.map { it.asFile.resolve("cache").absolutePath }
val realWeightsViolations = realWeightsTrapDir.map { it.file("violations.txt") }
val realWeightsClassList = layout.buildDirectory.file("real-weights/classes.txt")

tasks.named<Test>("test") {
    useJUnitPlatform { excludeTags("real-weights") }
    val trapFile = realWeightsTrapFile
    val violations = realWeightsViolations
    systemProperty("modeljars.cache", realWeightsTrapCache.get())
    systemProperty("memory.test.realWeightsTrap", realWeightsTrapCache.get())
    systemProperty("memory.test.realWeightsViolations", violations.get().asFile.absolutePath)
    doFirst {
        val file = trapFile.get().asFile
        file.parentFile.mkdirs()
        file.writeText("A regular file, so no weights cache can be created below it.\n")
        violations.get().asFile.delete()
    }
    doLast {
        val file = violations.get().asFile
        if (file.isFile && file.readText().isNotBlank()) {
            throw GradleException(
                "tests in the shared test JVM tried to open real model weights:\n" + file.readText()
            )
        }
    }
}

val realWeightsClasses =
    tasks.register<JavaExec>("realWeightsClasses") {
        group = "verification"
        description = "Lists the test classes JUnit resolves the real-weights tag on."
        classpath = sourceSets["test"].runtimeClasspath
        mainClass = "com.integrallis.memory.server.realweights.RealWeightsDiscovery"
        val classDirs = sourceSets["test"].output.classesDirs
        val out = realWeightsClassList
        inputs.files(classDirs)
        outputs.file(out)
        argumentProviders.add(
            CommandLineArgumentProvider {
                listOf(out.get().asFile.absolutePath) + classDirs.files.map { it.absolutePath }
            }
        )
    }

val realWeightsTest =
    tasks.register<Test>("realWeightsTest") {
        group = "verification"
        description = "Tests that open real model weights, one class per JVM with its own heap."
        testClassesDirs = sourceSets["test"].output.classesDirs
        classpath = sourceSets["test"].runtimeClasspath
        useJUnitPlatform { includeTags("real-weights") }
        dependsOn(realWeightsClasses)
        val list = realWeightsClassList
        inputs.file(list)
        // Gradle forks per scanned class, and the tag is only seen inside the fork: without this
        // filter forkEvery = 1 would start a JVM for every test class in the module.
        doFirst {
            val tagged = list.get().asFile.readLines().filter { it.isNotBlank() }
            if (tagged.isEmpty()) {
                throw GradleException("realWeightsTest: JUnit resolves the real-weights tag on no class")
            }
            tagged.forEach { (this as Test).filter.includeTestsMatching(it) }
            logger.lifecycle("realWeightsTest: one JVM per class for " + tagged.joinToString())
        }
        forkEvery = 1
        maxHeapSize = "2g"
        jvmArgs("--enable-native-access=ALL-UNNAMED")
        mustRunAfter(tasks.test)
    }

val verifyRealWeightsSplit =
    tasks.register("verifyRealWeightsSplit") {
        group = "verification"
        description = "Every test class ran in exactly one of test and realWeightsTest, as tagged."
        dependsOn(tasks.test, realWeightsTest, realWeightsClasses)
        val shared = layout.buildDirectory.dir("test-results/test")
        val alone = layout.buildDirectory.dir("test-results/realWeightsTest")
        val list = realWeightsClassList
        val fixtures = layout.projectDirectory.file("src/test/resources/real-weights-fixtures.properties")
        inputs.dir(shared)
        inputs.dir(alone)
        inputs.file(list)
        inputs.file(fixtures)
        doLast {
            fun ran(dir: File): Set<String> {
                val factory = javax.xml.parsers.DocumentBuilderFactory.newInstance()
                return (dir.listFiles { f -> f.name.endsWith(".xml") } ?: emptyArray()).flatMap { xml ->
                    val cases = factory.newDocumentBuilder().parse(xml).getElementsByTagName("testcase")
                    (0 until cases.length).map { cases.item(it).attributes.getNamedItem("classname").nodeValue }
                }.toSet()
            }
            val inShared = ran(shared.get().asFile)
            val inAlone = ran(alone.get().asFile)
            val tagged = list.get().asFile.readLines().filter { it.isNotBlank() }.toSet()
            val problems = mutableListOf<String>()
            (inShared intersect inAlone).forEach {
                problems +=
                    if (it in tagged) {
                        // JUnit tags some of its methods but not the class: the split is per class.
                        "$it ran in both test and realWeightsTest: the real-weights tag is on some of its " +
                            "methods only. Put @Tag(\"real-weights\") on the class, or move the tagged " +
                            "methods to a class of their own; realWeightsTest runs whole classes, one per JVM."
                    } else {
                        "$it ran in both test and realWeightsTest"
                    }
            }
            (tagged - inAlone).forEach { problems += "$it carries the real-weights tag but did not run in realWeightsTest" }
            (inAlone - tagged).forEach { problems += "$it ran in realWeightsTest but JUnit resolves no real-weights tag on it" }
            val expected = Properties().apply { fixtures.asFile.reader().use { load(it) } }
            for (name in expected.stringPropertyNames().sorted()) {
                val want = expected.getProperty(name)
                val where = listOfNotNull("test".takeIf { name in inShared }, "realWeightsTest".takeIf { name in inAlone })
                if (where != listOf(want)) {
                    problems += "fixture $name ran in $where, expected [$want]"
                }
            }
            if (problems.isNotEmpty()) {
                throw GradleException("real-weights split:\n" + problems.joinToString("\n"))
            }
            logger.lifecycle(
                "real-weights split: ${inAlone.size} classes alone, ${inShared.size} shared, " +
                    "${expected.size} fixtures where expected"
            )
        }
    }

tasks.named("check") { dependsOn(realWeightsTest, verifyRealWeightsSplit) }

tasks.jacocoTestReport {
    dependsOn(tasks.test, realWeightsTest)
    executionData(tasks.test.get(), realWeightsTest.get())
    reports {
        xml.required = true
        html.required = true
    }
}
