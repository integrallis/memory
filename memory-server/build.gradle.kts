// memory-server — The library as a bootable REST server: the reference system's API surface
// (read from its controllers, ledgered in PORTING.md) over the facade, so external harnesses —
// MemoryAgentBench first — can benchmark this system and the reference apples-to-apples.
// An application: excluded from the library gates, never published.

plugins {
    java
    jacoco
    id("org.springframework.boot") version "4.1.0"
    id("io.spring.dependency-management") version "1.1.7"
}

dependencies {
    implementation(project(":memory-facade")) // api-exposes memory-api, memory-core, memory-security
    implementation(project(":memory-store-vectors"))
    implementation(project(":memory-mcp"))
    implementation(project(":memory-store-embedded"))
    implementation(project(":memory-inference"))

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
    // Same local-dev shim as the demos, same recorded packaging gap in models.
    runtimeOnly(
        files(
            "${rootProject.projectDir}/../models/backend-native/build/generated/native-platform-resources"
        )
    )

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    // The CLI's parity gate (#128): every command, embedded and against this server on a real port.
    testImplementation(project(":memory-cli"))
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
    doFirst {
        systemProperty("structured.test.classpath", sourceSets.test.get().runtimeClasspath.asPath)
    }
}

tasks.jacocoTestReport {
    dependsOn(tasks.test)
    reports {
        xml.required = true
        html.required = true
    }
}
