plugins {
    java
    id("io.quarkus") version "4.0.0"
    id("com.diffplug.spotless") version "6.25.0"
}

repositories { mavenCentral() }

dependencies {
    implementation(enforcedPlatform("io.quarkus:quarkus-bom:4.0.0"))
    implementation(platform("io.quarkiverse.langchain4j:quarkus-langchain4j-bom:2.0.0"))
    implementation("io.quarkiverse.langchain4j:quarkus-langchain4j-core")
    implementation("com.integrallis:memory-langchain4j:0.0.1-SNAPSHOT")
    testImplementation("io.quarkus:quarkus-junit5")
    testImplementation("org.assertj:assertj-core:3.27.7")
}

java { toolchain { languageVersion = JavaLanguageVersion.of(25) } }
tasks.withType<JavaCompile>().configureEach {
    options.compilerArgs.addAll(listOf("-parameters", "-Xlint:all", "-Xlint:-processing", "-Werror"))
}
tasks.test {
    useJUnitPlatform()
    systemProperty("java.util.logging.manager", "org.jboss.logmanager.LogManager")
    jvmArgs("--add-modules=jdk.incubator.vector", "--enable-native-access=ALL-UNNAMED")
}
spotless {
    java {
        googleJavaFormat("1.33.0")
    }
}
