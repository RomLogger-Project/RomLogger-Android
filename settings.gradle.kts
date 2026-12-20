pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
        google {
            content {
                includeGroupByRegex("androidx\\..*")
                includeGroupByRegex("com\\.android(\\..*)?")
                includeGroupByRegex("com\\.google\\..*")
            }
        }
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
        google {
            content {
                includeGroupByRegex("androidx\\..*")
                includeGroupByRegex("com\\.android(\\..*)?")
                includeGroupByRegex("com\\.google\\..*")
            }
        }
    }
}

rootProject.name = "RomLoggerAndroid"

include(":core")

// :app needs the Android SDK and Google Maven. Cloud dev containers without
// the SDK can still build and test :core (pure Kotlin/JVM). CI always has it.
val androidSdkAvailable = System.getenv("ANDROID_HOME") != null ||
    System.getenv("ANDROID_SDK_ROOT") != null ||
    file("local.properties").takeIf { it.exists() }?.readText()?.contains("sdk.dir") == true
if (androidSdkAvailable || providers.gradleProperty("romlogger.forceApp").isPresent) {
    include(":app")
}

// Experimental J2534 compatibility research (Issue #50). Pure JVM; not used by :app.
include(":j2534-compat")
project(":j2534-compat").projectDir = file("experiments/j2534-compat")

// Isolated Android debug harness for :j2534-compat (Issue #50, J-E). Same SDK condition as
// :app; separate applicationId, not referenced by :app. See docs/research/j2534-compat/harness.md.
if (androidSdkAvailable || providers.gradleProperty("romlogger.forceApp").isPresent) {
    include(":j2534-harness")
    project(":j2534-harness").projectDir = file("experiments/j2534-harness")
}

// Opt-in RomRaider interop PoC (Issue #50, J3). Its build fetches GPL-2.0 RomRaider sources
// from a pinned commit into build/ (never committed), so it is excluded from normal and CI
// builds unless -Pj2534.romraider=true is given. See experiments/j2534-romraider-interop/README.md.
if (providers.gradleProperty("j2534.romraider").orNull == "true") {
    include(":j2534-romraider-interop")
    project(":j2534-romraider-interop").projectDir = file("experiments/j2534-romraider-interop")
}
