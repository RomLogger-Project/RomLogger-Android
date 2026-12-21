// Experimental J2534 (SAE J2534-1 04.04 style) compatibility layer — Issue #50.
// Research only: :app does not depend on this module and nothing here is wired into the APK.
plugins {
    id("org.jetbrains.kotlin.jvm")
    `java-library`
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    // Reuses the product OpenPort transport, SSM codec and read-only allowlist unchanged.
    implementation(project(":core"))

    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit)
}

tasks.test {
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
