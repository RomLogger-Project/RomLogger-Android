// J2534 lab harness (Issue #50): an isolated debug app that runs :j2534-compat on Android ART.
// Separate applicationId, no USB attach filter, no INTERNET (Bluetooth only), no dependency from :app.
// Included only when an Android SDK is present (see settings.gradle.kts).
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.github.zawa356.romlogger.j2534lab"
    compileSdk = 36

    defaultConfig {
        // Must differ from the product (io.github.zawa356.romlogger): own data, own USB permission.
        applicationId = "io.github.zawa356.romlogger.j2534lab"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0-j2534lab"
    }

    buildTypes {
        debug {
            // Signed with the runner's/Lab's debug key; research build, never distributed.
        }
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging {
        resources.excludes += setOf("META-INF/AL2.0", "META-INF/LGPL2.1", "META-INF/versions/9/OSGI-INF/MANIFEST.MF")
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":j2534-compat"))
    // UsbBulkIo, Clock, SSM parameter types, USB descriptor helpers (product code, unchanged).
    implementation(project(":core"))

    testImplementation(libs.junit)
    testImplementation(libs.kotlin.test)
}

tasks.withType<Test>().configureEach {
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
