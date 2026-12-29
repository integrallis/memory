// memory-mcp — the memory system as agent-callable tools, framework-neutral.
// #46: MCP SDK is a compile dependency for the runnable server.

dependencies {
    api(project(":memory-facade"))
    // MCP SDK (MIT) for the runnable server; test-only before #46.
    implementation("io.modelcontextprotocol.sdk:mcp:2.1.0")
    // Maven's nearest-wins mediation otherwise selects mcp-core's 2.0.16 while Gradle's
    // highest-version mediation selects 2.0.17. Publish the runtime we actually test (#49).
    runtimeOnly("org.slf4j:slf4j-api:2.0.17")
    testImplementation(project(":memory-store-embedded"))
}
