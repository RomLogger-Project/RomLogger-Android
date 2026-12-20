plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "io.github.zawa356.romlogger"
    // AGP 8.13 supports compileSdk 36. targetSdk 35 = current Play requirement level.
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.zawa356.romlogger"
        // Provisional (X10 head unit API/ABI not yet confirmed): 26 = Android 8.0, gives
        // notification channels + foreground services + java.time without desugaring.
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0-s1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        debug {
            // Debug builds are signed with the runner's debug key: NOT update-compatible
            // across CI runs. No release signing config exists in this repository.
        }
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
    lint {
        abortOnError = true
        warningsAsErrors = false
        checkDependencies = true
        disable += setOf("GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion", "OldTargetApi")
    }
    packaging {
        resources.excludes += setOf("META-INF/AL2.0", "META-INF/LGPL2.1", "META-INF/versions/9/OSGI-INF/MANIFEST.MF")
    }
}

// Robolectric SDK jars are resolved by Gradle (cached by setup-gradle, Gradle's own transient
// retry) instead of Robolectric's MavenArtifactFetcher downloading them inside the test JVM,
// which failed CI with IOException at HttpURLConnection (runs 50584288381, 50593014229).
// With robolectric.dependency.dir set, Robolectric never touches the network.
// One configuration per SDK: the jars are versions of the same module, so a single
// configuration would let Gradle's conflict resolution keep only the newest one.
val robolectricSdkConfigs = listOf(
    libs.robolectric.android.all.sdk28,
    libs.robolectric.android.all.sdk33,
    libs.robolectric.android.all.sdk34,
).mapIndexed { i, dep ->
    configurations.create("robolectricSdkJars$i") {
        isCanBeConsumed = false
        isCanBeResolved = true
        isTransitive = false
    }.also { dependencies.addProvider(it.name, dep) }
}

val syncRobolectricSdkJars = tasks.register<Sync>("syncRobolectricSdkJars") {
    from(robolectricSdkConfigs)
    into(layout.buildDirectory.dir("robolectric-sdk-jars"))
}

tasks.withType<Test>().configureEach {
    dependsOn(syncRobolectricSdkJars)
    inputs.files(syncRobolectricSdkJars).withPropertyName("robolectricSdkJars").withNormalizer(ClasspathNormalizer::class)
    systemProperty("robolectric.dependency.dir", layout.buildDirectory.dir("robolectric-sdk-jars").get().asFile.absolutePath)
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":core"))
    implementation(libs.coroutines.android)
    implementation(libs.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.core.ktx)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.service)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.work.runtime)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)
    // Registers the empty ComponentActivity used by createComposeRule (debug/test only).
    debugImplementation(libs.compose.ui.test.manifest)

    testImplementation(libs.junit)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.work.testing)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
}
