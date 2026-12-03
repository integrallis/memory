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

val e2eTest: SourceSet by sourceSets.creating

dependencies {
    "e2eTestImplementation"("org.junit.jupiter:junit-jupiter:5.11.4")
    "e2eTestImplementation"("org.junit.jupiter:junit-jupiter-params:5.11.4")
    "e2eTestImplementation"("org.assertj:assertj-core:3.27.2")
    "e2eTestImplementation"("com.fasterxml.jackson.core:jackson-databind:2.21.4")
    "e2eTestImplementation"("com.fasterxml.jackson.dataformat:jackson-dataformat-yaml:2.21.4")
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
