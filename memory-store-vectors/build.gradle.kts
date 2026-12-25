// memory-store-vectors — VectorIndex over the Integrallis vectors library.
//
// The binding the mandate calls for: memory rides vectors rather than reimplementing it. See
// docs/proposals/riding-vectors.md. Apache, deliberately — an adoption story that needs a
// commercial licence to get off a brute-force scan is not an adoption story.

dependencies {
    api(project(":memory-api"))

    // vectors-db carries VectorCollection; vectors-core carries Document, Filter and MetadataValue.
    // The version is not declared here: the root build's guard checks every com.integrallis
    // artifact against gradle.properties, so a drift is a build failure rather than a surprise.
    implementation("com.integrallis:vectors-db:${property("vectorsVersion")}")
    // api, not implementation: EmbeddingRecipe is part of this module's public surface (the
    // recipe-bound factories and EmbeddingSpaceMismatchException), so callers compile against it.
    api("com.integrallis:vectors-core:${property("vectorsVersion")}")

    // The object-store floor (#61) ships the embedded store's own logs: the working copy stays a
    // FileDocumentStore, so everything the facade does with one (torn-tail repair, compaction)
    // still applies, and the bucket holds the same bytes.
    implementation(project(":memory-store-embedded"))
    // api: StorageBackend is in the signatures of ObjectStoreFloor and the object-store openers.
    api("com.integrallis:vectors-storage:${property("vectorsVersion")}")

    testImplementation(testFixtures(project(":memory-api")))
    // The floor's fault simulation opens a real Memory over restored directories, so the erasure
    // invariant is checked through the facade's own restore guard (#455). Test scope only.
    testImplementation(project(":memory-facade"))
}

// The floor's fault simulation (#455): -Pfloor.sim.seeds=500 -Pfloor.sim.steps=200 is the long run.
tasks.named<Test>("test") {
    listOf("floor.sim.seeds", "floor.sim.steps", "floor.sim.firstSeed", "checkpoint.measure", "checkpoint.grouped").forEach { name ->
        providers.gradleProperty(name).orNull?.let { systemProperty(name, it) }
    }
}
