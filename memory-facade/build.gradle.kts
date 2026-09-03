// memory-facade — The one-stop plain-Java entry point: assembles stores, security, sessions,
// extraction, admission and lifecycle behind a single builder. What an application depends on
// when it wants the memory server as a library; what the server module boots from.

dependencies {
    api(project(":memory-api"))
    api(project(":memory-core"))
    api(project(":memory-security"))

    // The paved road ships batteries: with no stores configured, the embedded in-JVM ones stand
    // up. Applications bringing their own stores pay nothing for these; they are tiny.
    implementation(project(":memory-store-embedded"))
}
