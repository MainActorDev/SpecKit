// SpecKit for Kotlin: JVM library (usable from Android), kotlinx-coroutines only.
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.4.21"
    `java-library`
    `maven-publish`
}

group = "io.github.mainactordev"
version = "0.1.0"

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
    withSourcesJar()
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    testImplementation("junit:junit:4.13.2")
}

tasks.test {
    // The shared scenarios live at the repository root, next to the Swift package.
    systemProperty("speckit.conformance", rootDir.resolve("../conformance").canonicalPath)
    inputs.dir(rootDir.resolve("../conformance")).withPropertyName("conformanceScenarios")
    testLogging {
        events("passed", "failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            artifactId = "speckit"
            from(components["java"])
        }
    }
}
