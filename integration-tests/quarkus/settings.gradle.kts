pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}
rootProject.name = "memory-quarkus-smoke"
// Compile the application against this checkout, never a previously published Memory jar.
includeBuild("../..")
