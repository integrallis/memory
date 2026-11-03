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

    testImplementation(testFixtures(project(":memory-api")))
}
