plugins {
    java
    `java-library`
    id("com.github.spotbugs") version "6.4.4" apply false
    id("com.diffplug.spotless") version "6.25.0" apply false
    id("com.integrallis.mfcqi") version "0.7.0"
    jacoco
}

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

// Runnable benchmark applications are held to the same formatting/license policy as library
// sources but are excluded from the published-library gates.
val benchmarkProjectNames = setOf("memory-bench", "demos", "workbench", "memory-server")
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
        "testImplementation"("org.mockito:mockito-core:5.23.0")
        "testImplementation"("org.mockito:mockito-junit-jupiter:5.23.0")
        "testRuntimeOnly"("org.junit.platform:junit-platform-launcher:1.11.4")
    }
}

configure(benchmarkProjects) {
    apply(plugin = "java")
    apply(plugin = "com.diffplug.spotless")

    // The harness is excluded from the published-library gates, but its own correctness still
    // needs testing: a benchmark that loses a day of embedding is a defect like any other.
    // memory-server is a Spring Boot 4 application: its test starter manages an aligned
    // JUnit 6; injecting the library group's JUnit 5 here would split the platform versions.
    if (name != "memory-server") {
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
