plugins {
    java
    `java-library`
    `maven-publish`
    signing
    id("com.github.spotbugs") version "6.4.4" apply false
    id("com.diffplug.spotless") version "6.25.0" apply false
    id("com.integrallis.mfcqi") version "0.7.0"
    jacoco
}

// Maven Central coordinates: group comes from `allprojects`, version from gradle.properties.
// Publishing is configured in the `configure(publishedProjects)` block below; no repository
// is configured unless the caller provides the required credentials, so `./gradlew publish`
// is safe to run in development (it resolves locally and exits because no repo is reachable).

val releasedArtifactsOnly =
    providers.gradleProperty("releasedArtifactsOnly").map(String::toBoolean).getOrElse(false)

allprojects {
    group = "com.integrallis"

    repositories {
        // The Integrallis JVM-AI artifacts (vectors, models, modeljars) are published locally
        // during development. Evidence runs opt out explicitly so a same-version local build
        // cannot masquerade as the release whose coordinate is recorded in the report.
        if (!releasedArtifactsOnly) {
            mavenLocal()
        }
        mavenCentral()
    }
}

// vectors and models reach this library only through modeljars, so the versions in
// gradle.properties describe rather than control them. That is a fine arrangement and a terrible
// silent one: the properties said 0.1.18 and 0.3.23 for some time while the jar shipped
// vectors-core 0.1.18 and models 0.3.21, and updating the properties changed nothing but the
// properties. This makes the claim checkable.
val declaredVectors = providers.gradleProperty("vectorsVersion").get()
val declaredModels = providers.gradleProperty("modelsVersion").get()

subprojects {
    configurations.matching { it.name == "runtimeClasspath" }.configureEach {
        incoming.afterResolve {
            resolutionResult.allComponents {
                val id = moduleVersion ?: return@allComponents
                if (id.group != "com.integrallis") return@allComponents
                val expected = when {
                    id.name == "vectors-core" || id.name.startsWith("vectors") -> declaredVectors
                    id.name.startsWith("models") || id.name.startsWith("backend") -> declaredModels
                    else -> return@allComponents
                }
                check(id.version == expected) {
                    "${id.name} resolves to ${id.version} but gradle.properties declares " +
                        "$expected. The versions reach this build through modeljars; bump " +
                        "modeljarsVersion to a release that carries the intended ones, or correct " +
                        "the property. A version recorded but not resolved is worse than none."
                }
            }
        }
    }
}

// Runnable benchmark applications (and the end-to-end suite, which drives one) are held to the
// same formatting/license policy as library sources but are excluded from the published-library
// gates.
val benchmarkProjectNames =
    setOf("memory-bench", "demos", "workbench", "memory-server", "memory-e2e")
val libraryProjects = subprojects.filterNot { it.name in benchmarkProjectNames }
val benchmarkProjects = subprojects.filter { it.name in benchmarkProjectNames }

// Modules intended for Maven Central once implemented. The framework adapters and stores publish;
// the server and bench applications do not. memory-mcp-server is a library project (it carries
// the gates) left out of this set: it is a runnable SDK binding, published when a release wants it. Enforcement (publish plumbing) is wired when the first
// module is release-ready; the set is declared here so the coverage gate can target it.
val publishedModuleNames =
    setOf(
        "memory-api",
        "memory-core",
        "memory-store-vectors",
        "memory-store-embedded",
        "memory-inference",
        "memory-security",
        "memory-facade",
        "memory-mcp",
        "memory-spring-ai",
        "memory-spring-ai-session",
        "memory-langchain4j",
    )
val publishedProjects = libraryProjects.filter { it.name in publishedModuleNames }

// The aggregate MFCQI score covers the published modules' production sources, staged as one tree.
// Derived from publishedModuleNames, never listed again in the workflow, so the scored surface
// cannot drift from the published one (vectors' hand-written list drifted to 15 of 33 modules).
val mfcqiStageDir =
    providers
        .gradleProperty("mfcqi.stageDir")
        .orElse(provider { "${System.getProperty("java.io.tmpdir")}/memory-mfcqi-src" })

val stageAggregateMfcqiSources by tasks.registering(Sync::class) {
    description = "Stage the published modules' production sources for the aggregate MFCQI score"
    group = "verification"
    // Outside the project tree on purpose: the analyser ignores build output directories, so a
    // corpus staged under build/ is empty and every metric reads 0.000.
    into(mfcqiStageDir)
    publishedProjects.forEach { module ->
        val main = module.file("src/main/java")
        if (main.isDirectory) {
            from(main)
        }
    }
}

val apacheLicenseHeader = """
    /*
     * Copyright 2026 Integrallis Software, LLC
     *
     * Licensed under the Apache License, Version 2.0 (the "License");
     * you may not use this file except in compliance with the License.
     * You may obtain a copy of the License at
     *
     *     https://www.apache.org/licenses/LICENSE-2.0
     *
     * Unless required by applicable law or agreed to in writing, software
     * distributed under the License is distributed on an "AS IS" BASIS,
     * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
     * See the License for the specific language governing permissions and
     * limitations under the License.
     */
""".trimIndent()

// MFCQI (Multi-Factor Code Quality Index, https://github.com/integrallis/mfcqi-java) scores each
// source-bearing module, and the aggregate over the published modules (stageAggregateMfcqiSources,
// .github/workflows/mfcqi.yml, the README badge; #129). Decision (memory-server-refactor-plan §7.8):
// hard floor 0.85, failOnGate true. It still runs advisory: switching the gate on is decided against
// the first published scores, not before them.
mfcqi {
    source.set(
        layout.projectDirectory.dir(providers.gradleProperty("mfcqi.sourceDir").getOrElse("."))
    )
    bytecodeSecurity.set(false)
    failOnGate.set(false)
}

configure(libraryProjects) {
    apply(plugin = "java")
    apply(plugin = "java-library")
    apply(plugin = "com.github.spotbugs")
    apply(plugin = "com.diffplug.spotless")
    apply(plugin = "jacoco")
    apply(plugin = "com.integrallis.mfcqi")

    configure<com.integrallis.mfcqi.gradle.MfcqiExtension> {
        source.set(layout.projectDirectory.dir("src/main/java"))
        bytecodeSecurity.set(false)
        failOnGate.set(false) // → true at 0.85 in Phase 1 (see root note)
    }

    java {
        toolchain {
            languageVersion = JavaLanguageVersion.of(25)
        }
    }

    tasks.withType<JavaCompile> {
        options.encoding = "UTF-8"
        options.compilerArgs.addAll(
            listOf(
                "-parameters",
                "-Xlint:all",
                "-Xlint:-processing",
                "-Xlint:-incubating",
                "-Xlint:-classfile",
                "-Werror",
            )
        )
    }

    tasks.withType<Test> {
        useJUnitPlatform()
        testLogging {
            events("passed", "skipped", "failed")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        }
        // The embedders reach Panama through models/modeljars, so any test that loads one needs
        // the incubating module on the graph.
        jvmArgs("--add-modules", "jdk.incubator.vector")
    }

    configure<com.diffplug.gradle.spotless.SpotlessExtension> {
        java {
            googleJavaFormat("1.35.0")
            removeUnusedImports()
            trimTrailingWhitespace()
            endWithNewline()
            licenseHeader(apacheLicenseHeader)
        }
    }

    tasks.withType<com.github.spotbugs.snom.SpotBugsTask> {
        excludeFilter.set(file("${rootProject.projectDir}/spotbugs-exclude.xml"))
    }
    tasks.named("spotbugsTest") {
        enabled = false
    }

    tasks.jacocoTestReport {
        dependsOn(tasks.test)
        reports {
            xml.required = true
            html.required = true
        }
    }

    // Coverage floor 0.80 (plan §7.8). Declared now; attached to `check` in Phase 1, when modules
    // carry executable code — an empty scaffold has no classes to measure.
    tasks.jacocoTestCoverageVerification {
        dependsOn(tasks.test)
        violationRules {
            rule {
                limit {
                    minimum = "0.80".toBigDecimal()
                }
            }
        }
    }

    tasks.withType<Jar>().configureEach {
        manifest {
            attributes(
                "Build-Jdk-Spec" to "25",
                "Created-By" to "Gradle ${gradle.gradleVersion}",
            )
        }
    }

    dependencies {
        "testImplementation"("org.junit.jupiter:junit-jupiter:5.11.4")
        "testImplementation"("org.assertj:assertj-core:3.27.2")
        "testRuntimeOnly"("org.junit.platform:junit-platform-launcher:1.11.4")
    }
}

configure(benchmarkProjects) {
    apply(plugin = "java")
    apply(plugin = "com.diffplug.spotless")

    // The harness is excluded from the published-library gates, but its own correctness still
    // needs testing: a benchmark that loses a day of embedding is a defect like any other.
    // memory-server and the workbench are Spring Boot 4 applications: their test starter manages
    // an aligned JUnit 6; injecting the library group's JUnit 5 here would split the platform
    // versions (the workbench's first test, #201, failed discovery exactly that way).
    if (name !in setOf("memory-server", "workbench")) {
        dependencies {
            "testImplementation"("org.junit.jupiter:junit-jupiter:5.11.4")
            "testImplementation"("org.assertj:assertj-core:3.27.2")
            "testRuntimeOnly"("org.junit.platform:junit-platform-launcher:1.11.4")
        }
    }

    tasks.withType<Test> {
        useJUnitPlatform()
        jvmArgs("--add-modules", "jdk.incubator.vector")
    }

    java {
        toolchain {
            languageVersion = JavaLanguageVersion.of(25)
        }
    }

    configure<com.diffplug.gradle.spotless.SpotlessExtension> {
        java {
            googleJavaFormat("1.35.0")
            removeUnusedImports()
            trimTrailingWhitespace()
            endWithNewline()
            licenseHeader(apacheLicenseHeader)
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Framework compatibility (#48). The adapters compile against whatever -PspringAiVersion,
// -PspringBootVersion and -Plangchain4jVersion say, and .github/workflows/framework-compat.yml
// rebuilds them across the supported lines. A property that silently does nothing would let every
// matrix cell pass while testing the baseline each time, so the effect is asserted, not the
// declaration: verifyFrameworkVersions reads the resolved compile and test-runtime classpaths and
// fails unless each framework coordinate resolved to exactly the requested version. It runs before
// every adapter test task, and writes what it found to build/framework-compat/resolved.txt.
// ---------------------------------------------------------------------------------------------
val frameworkPins =
    mapOf(
        "memory-spring-ai" to
            mapOf(
                "org.springframework.ai:spring-ai-client-chat" to "springAiVersion",
                "org.springframework.ai:spring-ai-model" to "springAiVersion",
                "org.springframework.boot:spring-boot-autoconfigure" to "springBootVersion",
            ),
        "memory-spring-ai-session" to
            mapOf(
                "org.springframework.ai:spring-ai-session" to "springAiSessionVersion",
                "org.springframework.ai:spring-ai-client-chat" to "springAiSessionVersion",
                "org.springframework.boot:spring-boot-autoconfigure" to "springBootSessionVersion",
            ),
        "memory-langchain4j" to mapOf("dev.langchain4j:langchain4j-core" to "langchain4jVersion"),
    )

frameworkPins.forEach { (moduleName, pins) ->
    project(":$moduleName") {
        val module = this
        val expected = pins.mapValues { (_, property) -> providers.gradleProperty(property).get() }
        val verifyFrameworkVersions =
            tasks.register("verifyFrameworkVersions") {
                group = "verification"
                description = "Assert the framework versions this adapter actually resolves"
                val report = layout.buildDirectory.file("framework-compat/resolved.txt")
                outputs.file(report)
                outputs.upToDateWhen { false }
                doLast {
                    val lines = mutableListOf<String>()
                    val problems = mutableListOf<String>()
                    listOf("compileClasspath", "testRuntimeClasspath").forEach { name ->
                        val resolved =
                            module.configurations
                                .getByName(name)
                                .incoming
                                .resolutionResult
                                .allComponents
                                .mapNotNull { it.moduleVersion }
                                .associate { "${it.group}:${it.name}" to it.version }
                        expected.forEach { (coordinate, version) ->
                            val actual = resolved[coordinate]
                            lines += "$moduleName $name $coordinate requested=$version resolved=$actual"
                            if (actual != version) {
                                problems +=
                                    "$name resolves $coordinate to $actual, not the requested $version"
                            }
                        }
                    }
                    val file = report.get().asFile
                    file.parentFile.mkdirs()
                    file.writeText(lines.joinToString("\n", postfix = "\n"))
                    lines.forEach { logger.lifecycle(it) }
                    check(problems.isEmpty()) {
                        "The requested framework version did not take effect, so a compat run " +
                            "would test something other than what it names:\n  " +
                            problems.joinToString("\n  ")
                    }
                }
            }
        tasks.withType<Test>().configureEach { dependsOn(verifyFrameworkVersions) }
    }
}

// ---------------------------------------------------------------------------------------------
// POM framework-groupId leak check (#48), the memory copy of models' verifyStagedPublications rule.
// Framework dependencies are compileOnly so the application's BOM owns them; one slipping into a
// published POM (an `implementation` added by mistake, or a transitive through another module)
// would pin the application's framework version from inside a library. Each published module gets
// a maven-publish publication solely so its real POM can be generated and read; no repository is
// configured here, so nothing can be published by this. The rule runs under `check`, and
// verifyPomLeakCheckRejectsLeak is its negative test: it must catch a synthetic leak.
// ---------------------------------------------------------------------------------------------
fun leakedFrameworkGroups(pom: String): List<String> =
    Regex("""<dependency>(.*?)</dependency>""", RegexOption.DOT_MATCHES_ALL)
        .findAll(pom)
        .mapNotNull { Regex("""<groupId>\s*([^<\s]+)\s*</groupId>""").find(it.groupValues[1]) }
        .map { it.groupValues[1] }
        .filter { group ->
            listOf("org.springframework", "dev.langchain4j").any { forbidden ->
                group == forbidden || group.startsWith("$forbidden.")
            }
        }
        .distinct()
        .toList()

configure(publishedProjects) {
    apply(plugin = "maven-publish")
    apply(plugin = "signing")
    val module = this

    // Required by Maven Central: every published artifact carries its sources and javadoc.
    configure<JavaPluginExtension> {
        withSourcesJar()
        withJavadocJar()
    }

    configure<PublishingExtension> {
        publications {
            create<MavenPublication>("maven") {
                from(module.components["java"])
                // Standard POM metadata required by Maven Central.
                pom {
                    name.set(module.name)
                    description.set("Integrallis memory library — " + module.name)
                    url.set("https://github.com/integrallis/memory")
                    licenses {
                        license {
                            name.set("The Apache License, Version 2.0")
                            url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                        }
                    }
                    developers {
                        developer {
                            id.set("integrallis")
                            name.set("Integrallis Software, LLC")
                        }
                    }
                    scm {
                        connection.set("scm:git:git://github.com/integrallis/memory.git")
                        developerConnection.set("scm:git:ssh://github.com:integrallis/memory.git")
                        url.set("https://github.com/integrallis/memory")
                    }
                }
            }
        }
        // Sonatype (Maven Central) staging repository. The URL and credentials are supplied
        // by environment or gradle.properties; if absent, the repository is not reachable and
        // publish tasks are no-ops, so this config is safe to include in every build.
        repositories {
            maven {
                name = "sonatype"
                url =
                    if (version.toString().endsWith("SNAPSHOT")) {
                        uri("https://s01.oss.sonatype.org/content/repositories/snapshots/")
                    } else {
                        uri("https://s01.oss.sonatype.org/service/local/staging/deploy/maven2/")
                    }
                credentials {
                    username =
                        providers.gradleProperty("sonatypeUsername")
                            .orElse(providers.environmentVariable("SONATYPE_USERNAME"))
                            .orNull
                    password =
                        providers.gradleProperty("sonatypePassword")
                            .orElse(providers.environmentVariable("SONATYPE_PASSWORD"))
                            .orNull
                }
            }
        }
    }

    // Signing is conditional: only when a signing key is present. This keeps `./gradlew build`
    // working on every machine, while `./gradlew publish` signs only when configured.
    val signingKey =
        providers.gradleProperty("signingKey")
            .orElse(providers.environmentVariable("SIGNING_KEY"))
            .orNull
    val signingPassword =
        providers.gradleProperty("signingPassword")
            .orElse(providers.environmentVariable("SIGNING_PASSWORD"))
            .orNull
    if (signingKey != null && signingPassword != null) {
        val publication = the<PublishingExtension>().publications["maven"] as MavenPublication
        configure<SigningExtension> {
            useInMemoryPgpKeys(signingKey, signingPassword)
            sign(publication)
        }
    }

    val verifyPomFrameworkGroups =
        tasks.register("verifyPomFrameworkGroups") {
            group = "verification"
            description =
                "Fail if the generated POM names an org.springframework.* or dev.langchain4j groupId"
            val generate = tasks.named<GenerateMavenPom>("generatePomFileForMavenPublication")
            dependsOn(generate)
            val pomFile = generate.map { it.destination }
            inputs.file(pomFile)
            doLast {
                val leaks = leakedFrameworkGroups(pomFile.get().readText())
                check(leaks.isEmpty()) {
                    "${module.name}'s published POM declares $leaks. Framework dependencies must " +
                        "be compileOnly so the application's BOM owns their versions."
                }
            }
        }
    tasks.named("check") { dependsOn(verifyPomFrameworkGroups) }
}

val verifyPomLeakCheckRejectsLeak by tasks.registering {
    group = "verification"
    description = "Negative test: the POM leak rule must reject a framework groupId and pass a clean POM"
    doLast {
        fun dependency(group: String) =
            "<dependency><groupId>$group</groupId><artifactId>x</artifactId></dependency>"
        val clean =
            "<project><groupId>com.integrallis</groupId><dependencies>" +
                dependency("com.integrallis") + dependency("org.springaicommunity") +
                "</dependencies></project>"
        check(leakedFrameworkGroups(clean).isEmpty()) { "clean POM was rejected: $clean" }
        listOf(
            "org.springframework",
            "org.springframework.ai",
            "org.springframework.boot",
            "dev.langchain4j",
        ).forEach { group ->
            val leaky = clean.replace("</dependencies>", dependency(group) + "</dependencies>")
            check(leakedFrameworkGroups(leaky) == listOf(group)) {
                "the POM leak rule missed $group"
            }
        }
        logger.lifecycle("POM leak rule rejects all four framework groups and passes a clean POM")
    }
}
tasks.named("check") { dependsOn(verifyPomLeakCheckRejectsLeak) }

// Reachability gate (2026-12-02). A library feature no shipped surface can reach is not a feature:
// about fifteen landed with unit tests and closed issues while the server, CLI, MCP servers and
// framework adapters could not turn them on. tools/reachability/Reachability.java builds a
// conservative call graph from the surfaces' compiled classes and fails on any public library
// method none of them reaches, unless tools/reachability/allowlist.txt says why it is
// library-only. Stale allowlist entries fail too, so the list only shrinks.
val reachabilityLibrary =
    listOf(
        "memory-api",
        "memory-core",
        "memory-store-embedded",
        "memory-store-vectors",
        "memory-inference",
        "memory-security",
        "memory-facade",
    )
val reachabilitySurfaces =
    listOf(
        "memory-mcp",
        "memory-mcp-server",
        "memory-server",
        "memory-cli",
        "memory-spring-ai",
        "memory-spring-ai-session",
        "memory-langchain4j",
    )
val verifyReachability by tasks.registering(Exec::class) {
    group = "verification"
    description = "Fails when a public library method is reachable from no shipped surface"
    val all = reachabilityLibrary + reachabilitySurfaces
    dependsOn(all.map { ":$it:classes" })
    val launcher = javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(25) }
    val script = layout.projectDirectory.file("tools/reachability/Reachability.java")
    val allowlist = layout.projectDirectory.file("tools/reachability/allowlist.txt")
    fun classes(name: String) =
        project(":$name").layout.buildDirectory.dir("classes/java/main").get().asFile
    fun resources(name: String) = project(":$name").layout.projectDirectory.dir("src/main/resources").asFile
    inputs.file(script)
    inputs.file(allowlist)
    all.forEach { inputs.dir(classes(it)).withPropertyName("classes-$it") }
    val marker = layout.buildDirectory.file("reachability/ok")
    outputs.file(marker)
    executable = launcher.get().executablePath.asFile.absolutePath
    args(
        buildList {
            add(script.asFile.absolutePath)
            add("--allowlist")
            add(allowlist.asFile.absolutePath)
            add("--library")
            reachabilityLibrary.forEach { add(classes(it).absolutePath) }
            add("--surface")
            reachabilitySurfaces.forEach { add(classes(it).absolutePath) }
            add("--services")
            all.map { resources(it) }.filter { it.isDirectory }.forEach { add(it.absolutePath) }
        },
    )
    doLast { marker.get().asFile.apply { parentFile.mkdirs(); writeText("ok\n") } }
}
tasks.named("check") { dependsOn(verifyReachability) }

// Negative test, as for the POM leak rule: with an empty allowlist the gate must fail, so a gate
// that silently stopped finding anything cannot pass for a clean tree.
val verifyReachabilityRejectsUnreached by tasks.registering(Exec::class) {
    group = "verification"
    description = "Negative test: with an empty allowlist the reachability gate must fail"
    dependsOn(verifyReachability)
    val empty = layout.buildDirectory.file("reachability/empty-allowlist.txt")
    val log = layout.buildDirectory.file("reachability/negative.log")
    outputs.file(log)
    isIgnoreExitValue = true
    executable = verifyReachability.get().executable
    doFirst {
        empty.get().asFile.apply { parentFile.mkdirs(); writeText("") }
        val original = verifyReachability.get().args!!
        val i = original.indexOf("--allowlist")
        args(original.toMutableList().also { it[i + 1] = empty.get().asFile.absolutePath })
        standardOutput = log.get().asFile.outputStream()
    }
    doLast {
        check(executionResult.get().exitValue == 1) {
            "the reachability gate passed with an empty allowlist; it has stopped finding anything"
        }
        logger.lifecycle("reachability gate fails with an empty allowlist, as it must")
    }
}
tasks.named("check") { dependsOn(verifyReachabilityRejectsUnreached) }

// End-to-end coverage gate (2026-12-02). Every memory.server.* setting the server reads must be
// set by at least one memory-e2e scenario's server.env, so each is exercised against the real
// bootJar the way an operator reaches it. tools/reachability/e2e-allowlist.txt holds the
// properties no scenario covers yet (#448's burn-down); stale entries fail, so it only shrinks.
val verifyE2eCoverage by tasks.registering(Exec::class) {
    group = "verification"
    description = "Fails when a server setting is exercised by no end-to-end scenario"
    val launcher = javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(25) }
    val script = layout.projectDirectory.file("tools/reachability/E2eCoverage.java")
    val yml = layout.projectDirectory.file("memory-server/src/main/resources/application.yml")
    val serverSources = layout.projectDirectory.dir("memory-server/src/main/java")
    val scenarios = layout.projectDirectory.dir("memory-e2e/src/e2eTest/resources/scenarios")
    val allowlist = layout.projectDirectory.file("tools/reachability/e2e-allowlist.txt")
    inputs.file(script)
    inputs.file(yml)
    inputs.dir(serverSources)
    inputs.dir(scenarios)
    inputs.file(allowlist)
    val marker = layout.buildDirectory.file("e2e-coverage/ok")
    outputs.file(marker)
    executable = launcher.get().executablePath.asFile.absolutePath
    args(
        script.asFile.absolutePath,
        yml.asFile.absolutePath,
        serverSources.asFile.absolutePath,
        scenarios.asFile.absolutePath,
        allowlist.asFile.absolutePath,
    )
    doLast { marker.get().asFile.apply { parentFile.mkdirs(); writeText("ok\n") } }
}
tasks.named("check") { dependsOn(verifyE2eCoverage) }

val verifyE2eCoverageRejectsUncovered by tasks.registering(Exec::class) {
    group = "verification"
    description = "Negative test: with an empty allowlist the end-to-end coverage gate must fail"
    dependsOn(verifyE2eCoverage)
    val empty = layout.buildDirectory.file("e2e-coverage/empty-allowlist.txt")
    val log = layout.buildDirectory.file("e2e-coverage/negative.log")
    outputs.file(log)
    isIgnoreExitValue = true
    executable = verifyE2eCoverage.get().executable
    doFirst {
        empty.get().asFile.apply { parentFile.mkdirs(); writeText("") }
        val original = verifyE2eCoverage.get().args!!
        args(original.dropLast(1) + empty.get().asFile.absolutePath)
        standardOutput = log.get().asFile.outputStream()
    }
    doLast {
        check(executionResult.get().exitValue == 1) {
            "the e2e coverage gate passed with an empty allowlist; it has stopped finding anything"
        }
        logger.lifecycle("e2e coverage gate fails with an empty allowlist, as it must")
    }
}
tasks.named("check") { dependsOn(verifyE2eCoverageRejectsUncovered) }
