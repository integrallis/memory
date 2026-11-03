// memory-mcp — the memory system as agent-callable tools, framework-neutral.
// No MCP SDK, no Spring, no serialization library: adapters bind these specs to their host.

dependencies {
    api(project(":memory-facade"))
    testImplementation(project(":memory-store-embedded"))
    // #17: a stock MCP client and server, test scope only (MIT). The module itself stays SDK-free.
    testImplementation("io.modelcontextprotocol.sdk:mcp:2.1.0")
}
