// memory-mcp — the memory system as agent-callable tools, framework-neutral.
// #46: MCP SDK is a compile dependency for the runnable server.

dependencies {
    api(project(":memory-facade"))
    // MCP SDK (MIT) for the runnable server; test-only before #46.
    implementation("io.modelcontextprotocol.sdk:mcp:2.1.0")
    testImplementation(project(":memory-store-embedded"))
}
