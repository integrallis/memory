// memory-security — Access-control and PII-protection: SPI, default evaluator, and the secured
// store decorator that every serving surface (plain Java, REST, MCP, framework adapters) fronts
// the engine with.

dependencies {
    api(project(":memory-api"))
    api(project(":memory-core"))

    testImplementation(project(":memory-store-embedded"))
    // Attachment conformance (#23) runs on both index implementations.
    testImplementation(project(":memory-store-vectors"))
}
