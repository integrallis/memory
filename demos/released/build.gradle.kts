plugins { application }

repositories { mavenCentral() }

val memoryVersion = providers.gradleProperty("memoryVersion").orElse("0.1.0").get()
require(memoryVersion.matches(Regex("[0-9]+\\.[0-9]+\\.[0-9]+(?:-[A-Za-z0-9.-]+)?")))
require(!memoryVersion.contains("SNAPSHOT", ignoreCase = true))

dependencies {
    implementation("com.integrallis:memory-facade:$memoryVersion")
    implementation("com.integrallis:memory-inference:$memoryVersion")
    runtimeOnly("org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2")
}

java { toolchain { languageVersion.set(JavaLanguageVersion.of(25)) } }
application {
    mainClass.set("MemoryDemo")
    applicationDefaultJvmArgs = listOf("--add-modules=jdk.incubator.vector", "--enable-native-access=ALL-UNNAMED")
}

tasks.withType<JavaCompile>().configureEach {
    options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror"))
}
