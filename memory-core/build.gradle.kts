// memory-core — Memory engine: working and long-term services, retrieval orchestration, consolidation, and conflict resolution.

dependencies {
    api(project(":memory-api"))

    // JGraphT for the claim-graph layer: traversal, connectivity and PageRank, rather than three
    // hand-rolled mechanisms. `implementation` and not `api` on purpose — JGraphT is dual
    // LGPL-2.1/EPL-2.0 (verified from its published POM, unlike the Apache-2 of everything else
    // here), so no consumer compiles against it and no JGraphT type appears in a public signature.
    implementation("org.jgrapht:jgrapht-core:1.5.2")

    // The embedded stores provide the reference implementations the engine is tested against.
    testImplementation(project(":memory-store-embedded"))
    // Test-only decoding of the pinned cross-language structured-memory conformance fixtures.
    testImplementation("com.fasterxml.jackson.core:jackson-databind:2.19.4")
    // Test-only parsing of the projection fixture's YAML front matter (#13); 2.6 is the version
    // memory-server already resolves through Spring Boot.
    testImplementation("org.yaml:snakeyaml:2.6")
}

// TranscriptReadersTest (#296) scans every module's main sources for readers of the working-memory
// transcript. Those files are not otherwise inputs to this module's tests, so without this a new
// reader elsewhere would leave the test task up to date and the guard would never run on it.
tasks.named<Test>("test") {
    // #13: the pinned third-party `okf` validator (okf-agent-memory v0.7.2, MIT) is fetched by the
    // tests into this build directory, checksum-verified, and never packaged (PinnedOkfBinary).
    systemProperty("okf.validator.cache", layout.buildDirectory.dir("okf-validator").get().asFile.absolutePath)
    systemProperty("okf.property.cases", providers.gradleProperty("okfPropertyCases").orElse("2000").get())
    inputs.files(
        rootProject.fileTree(rootProject.projectDir) {
            include("**/src/main/java/**/*.java")
            exclude("**/build/**", ".*/**")
        }
    ).withPropertyName("transcriptReaderSources").withPathSensitivity(PathSensitivity.RELATIVE)
}
