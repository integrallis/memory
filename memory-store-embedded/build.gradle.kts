// memory-store-embedded — Embedded DocumentStore SPI implementation providing key/value, TTL, and scan.

dependencies {
    api(project(":memory-api"))

    testImplementation(testFixtures(project(":memory-api")))
}
