// memory-mcp — the memory system as agent-callable tools, framework-neutral.
// No MCP SDK, no Spring, no serialization library: adapters bind these specs to their host.

dependencies {
    api(project(":memory-facade"))
    testImplementation(project(":memory-store-embedded"))
}
