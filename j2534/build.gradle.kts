// J2534 layer, OpenPort CAN, ELM327, OBD-II and manufacturer reads (read only; Issue #50). Pure Kotlin/JVM, used by :app.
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
    api(project(":core"))

    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit)
}

// The sources of the shipped definitions go with the product.
tasks.processResources { from(rootProject.file("THIRD_PARTY_NOTICES.md")) }

tasks.test {
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
