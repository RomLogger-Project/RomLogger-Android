// Plugins are put on the root buildscript classpath so that the Kotlin and
// Android Gradle plugins share one classloader. AGP is only added when :app
// is part of the build (see settings.gradle.kts), so :core builds without
// Google Maven / the Android SDK.
buildscript {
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
    dependencies {
        classpath(libs.kotlin.gradle)
        classpath(libs.kotlin.serialization.gradle)
        if (findProject(":app") != null) {
            classpath(libs.agp)
            classpath(libs.compose.compiler.gradle)
        }
    }
}
