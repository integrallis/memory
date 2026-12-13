// memory-mcp-server — the memory-mcp tool catalog and projection resources bound to the official
// MCP Java SDK (io.modelcontextprotocol.sdk:mcp, MIT) as a runnable server (#46). memory-mcp also
// uses the SDK for its legacy stdio entry point; neither binding introduces it into the core.
//
// Transports: stdio here (McpMemoryServerMain). The same McpMemoryServer also builds on the SDK's
// Streamable HTTP transport; memory-server mounts it (HttpServletStreamableServerTransportProvider)
// in its own servlet container behind its credential auth, so this module needs no container.
//
// Held to the library gates (Spotless, SpotBugs, javadoc) but not in publishedModuleNames: it is a
// runnable binding, and whether it ships to Central is decided with the first release that wants
// it, not here.

plugins {
    application
}

dependencies {
    implementation(project(":memory-mcp"))
    implementation(project(":memory-facade"))
    implementation(project(":memory-inference"))
    implementation("io.modelcontextprotocol.sdk:mcp:2.1.0")

    // The default embedder of the runnable main, the same qualified marker memory-server ships.
    // Weights are fetched and verified on first use; no test loads them.
    runtimeOnly(
        "org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2"
    )

    testImplementation(project(":memory-store-embedded"))
}

application {
    mainClass = "com.integrallis.memory.mcp.server.McpMemoryServerMain"
    applicationDefaultJvmArgs =
        listOf("--add-modules=jdk.incubator.vector", "--enable-native-access=ALL-UNNAMED")
}

tasks.named<Jar>("jar") {
    manifest {
        attributes("Implementation-Version" to project.version.toString())
    }
}
