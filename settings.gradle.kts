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
// memory-store-vectors and memory-store-graph were module skeletons holding nothing but a
// package-info: no VectorIndex over the vectors library, no GraphStore. Removed 2026-09-07 rather
// than left in the build, because a module that names a binding it does not contain is a claim
// nobody can check -- the failure this project already pays a version guard to prevent. The
// bindings are E-series work; the modules come back with an implementation in them.
include("memory-store-embedded")

// --- Inference (JVM-encapsulated, via models/modeljars) ---
include("memory-inference")

// --- Access control ---
include("memory-security")
include("memory-facade")

// --- Framework adapters ---
include("memory-mcp")
include("memory-mcp-server")
include("memory-spring-ai")
include("memory-spring-ai-session")
include("memory-langchain4j")

// --- Command line ---
include("memory-cli")

// --- Server & benchmarks ---
include("memory-server")
include("memory-bench")
// End-to-end suite (#186): the bootJar as a child process, driven over HTTP by YAML scenarios.
// Never published; its e2eTest task is outside `build`.
include("memory-e2e")
include("demos")
include("demos:workbench")

// Enable build cache
buildCache {
    local {
        isEnabled = true
    }
}
