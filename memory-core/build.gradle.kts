// memory-core — Memory engine: working and long-term services, retrieval orchestration, consolidation, and conflict resolution.

dependencies {
    api(project(":memory-api"))

    // The embedded stores provide the reference implementations the engine is tested against.
    testImplementation(project(":memory-store-embedded"))
}
