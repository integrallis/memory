pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

rootProject.name = "memory"

// --- Core (framework-neutral) ---
include("memory-api")
include("memory-core")

// --- Stores (SPI implementations) ---
include("memory-store-vectors")
include("memory-store-graph")
include("memory-store-embedded")

// --- Inference (JVM-encapsulated, via models/modeljars) ---
include("memory-inference")

// --- Access control ---
include("memory-security")
include("memory-facade")

// --- Framework adapters ---
include("memory-mcp")
include("memory-spring-ai")
include("memory-langchain4j")

// --- Server & benchmarks ---
include("memory-server")
include("memory-bench")
include("demos")
include("demos:workbench")

// Enable build cache
buildCache {
    local {
        isEnabled = true
    }
}
