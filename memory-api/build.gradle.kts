// memory-api — Framework-neutral SPI and domain records for the memory server.

plugins {
    `java-test-fixtures`
}

// The SPI conformance suites (VectorIndexContract, and any that follow) ship as test fixtures so
// every implementation module is held to the same behaviour rather than each testing its own.
// Versions match the root build's test convention deliberately: a fixture compiled against a
// different JUnit than the module consuming it is a confusing failure for no benefit.
dependencies {
    testFixturesApi("org.junit.jupiter:junit-jupiter:5.11.4")
    testFixturesApi("org.assertj:assertj-core:3.27.2")
}
