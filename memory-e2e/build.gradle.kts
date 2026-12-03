// memory-e2e — The end-to-end suite (#186). It boots memory-server's bootJar as its own process,
// with the flags the container and `memory up` use, on a free port and a temporary data directory,
// and drives it over HTTP through scenarios written as YAML (src/e2eTest/resources/scenarios).
// Real in-process models through ModelJars: the first run downloads their weights.
//
// Never published, and deliberately outside `build` and `check`: it needs model weights and takes
// minutes. Run it with ./gradlew :memory-e2e:e2eTest. It compiles against nothing in this
// repository: the server is a black box reached over HTTP, exactly as a user reaches it.

plugins {
    java
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

// The bootJar task belongs to memory-server, so that project is configured first.
evaluationDependsOn(":memory-server")
// The `cli` step runs the installed command line (memory-cli's installDist) against the server.
evaluationDependsOn(":memory-cli")
// The `mcp` step runs memory-mcp-server's installed launcher over stdio (McpStep).
evaluationDependsOn(":memory-mcp-server")

val e2eTest: SourceSet by sourceSets.creating

dependencies {
    "e2eTestImplementation"("org.junit.jupiter:junit-jupiter:5.11.4")
    "e2eTestImplementation"("org.junit.jupiter:junit-jupiter-params:5.11.4")
    "e2eTestImplementation"("org.assertj:assertj-core:3.27.2")
    "e2eTestImplementation"("com.fasterxml.jackson.core:jackson-databind:2.21.4")
    "e2eTestImplementation"("com.fasterxml.jackson.dataformat:jackson-dataformat-yaml:2.21.4")
    // The MCP Java SDK's stock client (MIT), the one memory-mcp-server's own tests drive it with.
    "e2eTestImplementation"("io.modelcontextprotocol.sdk:mcp:2.1.0")
    "e2eTestRuntimeOnly"("org.junit.platform:junit-platform-launcher:1.11.4")
}

val bootJar = project(":memory-server").tasks.named<Jar>("bootJar")
val serverJava =
    javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(25) }

val e2eTestTask =
    tasks.register<Test>("e2eTest") {
        description =
            "Boots memory-server's bootJar as a process and runs the YAML scenarios against it (#186)"
        group = "verification"
        testClassesDirs = e2eTest.output.classesDirs
        classpath = e2eTest.runtimeClasspath
        useJUnitPlatform()
        dependsOn(bootJar)
        val installCli = project(":memory-cli").tasks.named<Sync>("installDist")
        dependsOn(installCli)
        val cliLauncher =
            providers
                .gradleProperty("e2e.cli")
                .orElse(installCli.map { it.destinationDir.resolve("bin/memory").absolutePath })
        val installMcp = project(":memory-mcp-server").tasks.named<Sync>("installDist")
        dependsOn(installMcp)
        val mcpLauncher =
            installMcp.map { it.destinationDir.resolve("bin/memory-mcp-server").absolutePath }

        val jar = bootJar.flatMap { it.archiveFile }
        inputs.file(jar).withPropertyName("bootJar").withPathSensitivity(PathSensitivity.NONE)
        val java = serverJava.map { it.executablePath.asFile.absolutePath }
        val workDir = layout.buildDirectory.dir("e2e")
        // The dataset cache shared with memory-bench's DatasetSource default (../memory-datasets/
        // cache, outside the repository); CI points it at its own cached directory.
        val datasetCache =
            providers
                .gradleProperty("e2e.datasetCache")
                .orElse(providers.environmentVariable("MEMORY_E2E_DATASET_CACHE"))
                .orElse(rootProject.layout.projectDirectory.dir("../memory-datasets/cache").asFile.absolutePath)
        // A jar built elsewhere, e.g. from main, to show a new scenario failing there before the
        // change that makes it pass: -Pe2e.bootJar=/path/to/memory-server.jar.
        val otherJar = providers.gradleProperty("e2e.bootJar")
        doFirst {
            systemProperty(
                "memory.e2e.bootJar",
                otherJar.map { File(it).absolutePath }.getOrElse(jar.get().asFile.absolutePath),
            )
            systemProperty("memory.e2e.java", java.get())
            systemProperty("memory.e2e.cli", File(cliLauncher.get()).absolutePath)
            systemProperty("memory.e2e.mcp", File(mcpLauncher.get()).absolutePath)
            systemProperty("memory.e2e.workDir", workDir.get().asFile.absolutePath)
            systemProperty("memory.e2e.datasetCache", File(datasetCache.get()).absolutePath)
        }
        // A scenario selector for local work, e.g. -Pe2e.scenario=isolation,restart.
        providers.gradleProperty("e2e.scenario").orNull?.let {
            systemProperty("memory.e2e.scenario", it)
        }
        // Scenarios marked `slow:` (real generation-model weights, minutes of inference) are
        // reported as skipped unless -Pe2e.slow=true. CI's default run leaves them out, so a cold
        // model cache does not turn the job into a multi-gigabyte download; -Pe2e.slow=only runs
        // them alone, as the nightly e2e-slow workflow does.
        systemProperty("memory.e2e.slow", providers.gradleProperty("e2e.slow").getOrElse("false"))
        // The server's port, its data directory and its models are external state: never cached.
        outputs.upToDateWhen { false }
        testLogging {
            events("passed", "skipped", "failed", "standardOut", "standardError")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            showStandardStreams = true
        }
    }

// The Java agent-loop family (agentTest): flows the YAML runner cannot express. Agents whose next
// call is decided by code from the server's responses, several agents at once, and real-model
// turns served by chat replay. It reuses e2eTest's RunningServer and ServerClient (same package,
// compiled into this source set's classpath) and, unlike e2eTest, compiles against one repository
// module: memory-inference, for ChatReplay and LocalChatModel. It boots the same bootJar as its own
// process. ./gradlew :memory-e2e:agentTest; -Pagent.record=true re-records the agents' chat
// fixtures from the real model into src/agentTest/resources/chat-replay. See AGENTS.md.
val agentTest: SourceSet by sourceSets.creating {
    compileClasspath += e2eTest.output
    runtimeClasspath += e2eTest.output
}
configurations["agentTestImplementation"].extendsFrom(configurations["e2eTestImplementation"])
configurations["agentTestRuntimeOnly"].extendsFrom(configurations["e2eTestRuntimeOnly"])

dependencies {
    "agentTestImplementation"(project(":memory-inference"))
    // The model the sample agent's turn was recorded from; only the marker is resolved unless a
    // run re-records (-Pagent.record=true), which loads its weights.
    "agentTestRuntimeOnly"(
        "org.modeljars.huggingface:huggingfacetb.smollm2-360m-instruct-gguf.q8_0:2.0.0-q8_0.1"
    )
}

tasks.register<Test>("agentTest") {
    description = "Scripted agents against memory-server's bootJar as a process (agent-loop family)"
    group = "verification"
    testClassesDirs = agentTest.output.classesDirs
    classpath = agentTest.runtimeClasspath
    useJUnitPlatform()
    dependsOn(bootJar)
    val jar = bootJar.flatMap { it.archiveFile }
    inputs.file(jar).withPropertyName("bootJar").withPathSensitivity(PathSensitivity.NONE)
    val java = serverJava.map { it.executablePath.asFile.absolutePath }
    val workDir = layout.buildDirectory.dir("agent")
    val otherJar = providers.gradleProperty("e2e.bootJar")
    val record = providers.gradleProperty("agent.record").getOrElse("false").toBoolean()
    val fixtures = layout.projectDirectory.dir("src/agentTest/resources/chat-replay").asFile
    doFirst {
        systemProperty(
            "memory.e2e.bootJar",
            otherJar.map { File(it).absolutePath }.getOrElse(jar.get().asFile.absolutePath),
        )
        systemProperty("memory.e2e.java", java.get())
        systemProperty("memory.e2e.workDir", workDir.get().asFile.absolutePath)
    }
    if (record) {
        systemProperty("memory.agent.chatReplay", "record")
        systemProperty("memory.agent.chatReplayDir", fixtures.absolutePath)
        // Recording opens the real model in this JVM; its qualified backend is native (rust-ffm).
        jvmArgs("--add-modules=jdk.incubator.vector", "--enable-native-access=ALL-UNNAMED")
        maxHeapSize = "2g"
    }
    outputs.upToDateWhen { false }
    testLogging {
        events("passed", "skipped", "failed", "standardOut", "standardError")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStandardStreams = true
    }
}
