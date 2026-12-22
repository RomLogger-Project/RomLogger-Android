plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// S7: product version, managed by hand (docs/release/README.md). productVersionCode must grow with
// every APK handed to a device, also when a release candidate of the same version is replaced.
// productVersion: X.Y.Z-rc.N (release candidate) or X.Y.Z. The release workflow refuses a tag that
// differs from productVersion or a productVersionCode that is not above every earlier tag's; it
// reads productVersionCode from the line below, so keep that line a plain number.
// -Promlogger.updateTestBuild=N (1, 2) makes the Nth following version for the CI in-place update
// test only; the release workflow never passes it.
val productVersion = "0.1.0-rc.1"
val productVersionCode = 100
val updateTestBuild = providers.gradleProperty("romlogger.updateTestBuild").orNull?.toInt() ?: 0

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
        versionCode = productVersionCode + updateTestBuild
        versionName = productVersion + (if (updateTestBuild > 0) "-updatetest$updateTestBuild" else "")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // S4-B: true only in the fieldTest build type (see below). Standard debug/release
        // never contain the field vehicle path; this flag is informational for UI/tests.
        buildConfigField("boolean", "FIELD_VEHICLE_TEST", "false")
        // S6/S7: true only in the daily and release build types (read-only ECU path, src/product).
        buildConfigField("boolean", "DAILY_VEHICLE", "false")
        // Commit the APK was built from (CI sets GITHUB_SHA); shown on the field test banner.
        buildConfigField("String", "SOURCE_SHA", "\"" + (System.getenv("ROMLOGGER_SOURCE_SHA") ?: System.getenv("GITHUB_SHA") ?: "local").take(40) + "\"")
    }

    buildTypes {
        debug {
            // Debug builds are signed with the runner's debug key: NOT update-compatible
            // across CI runs. S7: own applicationId, so a debug build never blocks or replaces the
            // installed product (same ID + different key = install refused).
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        // S7: the product. Same vehicle path as daily (src/product) under the final applicationId.
        // Gradle leaves it unsigned on purpose: signing is a separate apksigner step that runs no
        // build code (.github/workflows/release.yml), so no signing config or key is needed here.
        release {
            isMinifyEnabled = false
            buildConfigField("boolean", "DAILY_VEHICLE", "true")
        }
        // S4-B field vehicle test candidate (docs/vehicle/s4b-field-test-design.md).
        // Separate applicationId so it installs next to the standard app without touching its
        // data; debug-signed (CI run key, not update-compatible across runs); it contains the
        // read-only SSM vehicle path in src/fieldTest, which debug/release never compile.
        create("fieldTest") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".fieldtest"
            versionNameSuffix = "-fieldtest"
            matchingFallbacks += listOf("debug")
            buildConfigField("boolean", "FIELD_VEHICLE_TEST", "true")
        }
        // S6 daily product candidate (docs/progress/S6-contract.md): the normal MainActivity /
        // meter / settings with the read-only ECU path of src/product. Separate applicationId (does
        // not overwrite the standard or the #63 fieldTest app or their data); debug-signed (CI run
        // key, not update-compatible across runs). USB auto-start and GNSS upload default OFF.
        create("daily") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".daily"
            versionNameSuffix = "-daily"
            matchingFallbacks += listOf("debug")
            buildConfigField("boolean", "DAILY_VEHICLE", "true")
        }
    }
    sourceSets {
        // debug has no vehicle path; release and daily compile the same product path.
        getByName("debug").kotlin.srcDir("src/standard/kotlin")
        getByName("release").kotlin.srcDir("src/product/kotlin")
        getByName("daily").kotlin.srcDir("src/product/kotlin")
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
