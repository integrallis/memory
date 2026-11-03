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
