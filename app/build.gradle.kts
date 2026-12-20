plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// S3-C Lab: optional debug-only extra trust anchor for the isolated Lab HTTPS server.
// Set romlogger.debugExtraCa=/abs/path/lab-ca.pem in ~/.gradle/gradle.properties (or pass
// -Promlogger.debugExtraCa=...). Unset (CI, normal builds) = debug trusts system CAs only,
// exactly like main. Never affects release: the generated res dir is registered for the debug
// variant only, and only src/debug/AndroidManifest.xml points at the generated config.
// No CA is ever committed; see docs/testing/s3-live-server-test.md §7.
val debugExtraCaPath: String? = providers.gradleProperty("romlogger.debugExtraCa").orNull?.trim()?.ifEmpty { null }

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
            manifestPlaceholders["debugNetworkSecurityConfig"] =
                if (debugExtraCaPath != null) "@xml/network_security_config_lab" else "@xml/network_security_config"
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

androidComponents {
    onVariants(selector().withBuildType("debug")) { variant ->
        val caPath = debugExtraCaPath ?: return@onVariants
        val gen = tasks.register<GenerateLabCaResTask>("generate${variant.name.replaceFirstChar { it.uppercase() }}LabCaRes") {
            caFile.set(file(caPath))
            mainNetworkSecurityConfig.set(layout.projectDirectory.file("src/main/res/xml/network_security_config.xml"))
        }
        variant.sources.res?.addGeneratedSourceDirectory(gen, GenerateLabCaResTask::outputDirectory)
    }
}

/**
 * Writes raw/lab_ca.pem and xml/network_security_config_lab.xml (= main config + a
 * debug-overrides block trusting only that CA). debug-overrides is honoured by Android only
 * when the app is debuggable, so even a mis-wired release could not use it.
 */
abstract class GenerateLabCaResTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val caFile: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val mainNetworkSecurityConfig: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        val ca = caFile.get().asFile
        if (!ca.isAbsolute || !ca.isFile) {
            throw GradleException("romlogger.debugExtraCa must be an absolute path to an existing PEM file: $ca")
        }
        val pem = ca.readText()
        if (!pem.contains("-----BEGIN CERTIFICATE-----") || pem.contains("PRIVATE KEY")) {
            throw GradleException(
                "romlogger.debugExtraCa ($ca) must contain a PEM certificate (-----BEGIN CERTIFICATE-----) and no private key",
            )
        }
        val main = mainNetworkSecurityConfig.get().asFile.readText()
        val closing = "</network-security-config>"
        if (!main.contains(closing) || main.contains("<debug-overrides")) {
            throw GradleException("unexpected main network_security_config.xml; update GenerateLabCaResTask")
        }
        val overrides = """    <!-- GENERATED for the S3-C Lab only (romlogger.debugExtraCa). Debuggable builds only. -->
    <debug-overrides>
        <trust-anchors>
            <certificates src="@raw/lab_ca" />
        </trust-anchors>
    </debug-overrides>
"""
        val out = outputDirectory.get().asFile
        out.deleteRecursively()
        File(out, "raw").mkdirs()
        File(out, "xml").mkdirs()
        File(out, "raw/lab_ca.pem").writeText(pem)
        File(out, "xml/network_security_config_lab.xml").writeText(main.replace(closing, overrides + closing))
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
