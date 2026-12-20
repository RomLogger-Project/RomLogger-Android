// RomRaider interop PoC — Issue #50 (J3). OPT-IN: only part of the build with
// -Pj2534.romraider=true (see settings.gradle.kts).
//
// GPL-2.0 boundary: RomRaider sources are fetched from a pinned commit into build/ at build
// time and compiled there. Nothing from RomRaider is committed to this repository and the
// outputs of this module must not be distributed or linked into the product APK.
import java.io.ByteArrayOutputStream
import javax.inject.Inject
import org.gradle.process.ExecOperations

plugins {
    java
}

val romraiderRepo = "https://github.com/RomRaider/RomRaider"
val romraiderCommit = "275f5ef0e15236b062f9c0732350aedbb00746f4"

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

/** Checks out exactly [commit] (shallow) or verifies a user-supplied local clone. */
abstract class FetchRomRaider @Inject constructor(private val execOps: ExecOperations) : DefaultTask() {
    @get:Input abstract val repoUrl: Property<String>
    @get:Input abstract val commit: Property<String>
    @get:Input @get:Optional abstract val localSource: Property<String>
    @get:OutputFile abstract val marker: RegularFileProperty
    @get:Internal abstract val checkoutDir: DirectoryProperty

    private fun git(dir: File, vararg args: String): String {
        val out = ByteArrayOutputStream()
        execOps.exec {
            workingDir = dir
            commandLine(listOf("git") + args)
            standardOutput = out
        }
        return out.toString().trim()
    }

    @TaskAction
    fun fetch() {
        val dir: File
        if (localSource.isPresent) {
            dir = File(localSource.get())
        } else {
            dir = checkoutDir.get().asFile
            dir.mkdirs()
            if (!File(dir, ".git").exists()) git(dir, "init", "-q")
            git(dir, "fetch", "-q", "--depth", "1", repoUrl.get(), commit.get())
            git(dir, "checkout", "-q", "--detach", "FETCH_HEAD")
        }
        val head = git(dir, "rev-parse", "HEAD")
        check(head == commit.get()) { "RomRaider source at $dir is $head, expected pinned ${commit.get()}" }
        marker.get().asFile.writeText("${dir.absolutePath}\n$head\n")
    }
}

val localSrc = providers.gradleProperty("j2534.romraider.src")
val romraiderDir: Provider<File> = localSrc.map { file(it) }
    .orElse(layout.buildDirectory.dir("romraider-checkout").map { it.asFile })

val fetchRomRaider by tasks.registering(FetchRomRaider::class) {
    description = "Fetches RomRaider at the pinned commit into build/ (or verifies -Pj2534.romraider.src)."
    repoUrl.set(romraiderRepo)
    commit.set(romraiderCommit)
    localSource.set(localSrc)
    checkoutDir.set(layout.buildDirectory.dir("romraider-checkout"))
    marker.set(layout.buildDirectory.file("romraider-checkout.marker"))
}

/** Copies exactly the allowlisted RomRaider files; fails when upstream no longer has one. */
fun registerSelect(name: String, listFile: String, into: String) = tasks.register<Sync>(name) {
    dependsOn(fetchRomRaider)
    val wanted = file(listFile).readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
    inputs.file(listFile)
    from(romraiderDir.map { File(it, "src/main/java") }) { include(wanted) }
    val target = layout.buildDirectory.dir(into)
    into(target)
    doLast {
        val missing = wanted.filter { !File(target.get().asFile, it).isFile }
        check(missing.isEmpty()) { "RomRaider files missing at pinned commit: $missing" }
    }
}

val selectLevel1 = registerSelect("selectRomRaiderLevel1", "romraider-sources-level1.txt", "romraider/level1")
val selectLevel2 = registerSelect("selectRomRaiderLevel2", "romraider-sources-level2.txt", "romraider/level2")

// RomRaider's SettingsManager loads its message bundle from "./i18n" relative to the working
// directory; the level-2 tests therefore run inside a directory prepared here.
val prepareTestCwd by tasks.registering(Sync::class) {
    dependsOn(fetchRomRaider)
    from(romraiderDir.map { File(it, "i18n") }) {
        include("com/romraider/util/SettingsManager*.properties")
        into("i18n")
    }
    into(layout.buildDirectory.dir("romraider/testcwd"))
}

sourceSets {
    // Level 1: our adapter + shims + RomRaider J2534 ISO9141 connection and SSM protocol.
    // No java.awt / javax.swing / JNA (checked by the verifyLevel1NoDesktop task).
    main {
        java.srcDir("src/shim/java")
        java.srcDir(selectLevel1)
    }
    // Level 2: RomRaider's logger-side SSMLoggerConnection, which drags in Settings (java.awt),
    // SettingsManager (Swing dialogs, ./i18n, settings.xml) — desktop JVM only.
    val desktop by creating {
        java.srcDir(selectLevel2)
        compileClasspath += sourceSets.main.get().output + sourceSets.main.get().compileClasspath
        runtimeClasspath += sourceSets.main.get().output + sourceSets.main.get().runtimeClasspath
    }
    test {
        compileClasspath += desktop.output
        runtimeClasspath += desktop.output
    }
}

dependencies {
    implementation(project(":j2534-compat"))
    // Clock / SystemClock used by the device layer constructor.
    testImplementation(project(":core"))
    testImplementation(libs.junit)
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    // Upstream sources carry deprecation/unchecked notes we do not own.
    options.compilerArgs.add("-nowarn")
}

// Evidence for the Android question: the level-1 classes must not reference desktop-only APIs.
val verifyLevel1NoDesktop by tasks.registering {
    description = "Fails if level-1 class files reference java.awt, javax.swing or com.sun.jna."
    val classesDir = sourceSets.main.get().java.classesDirectory
    dependsOn(tasks.named("classes"))
    inputs.dir(classesDir)
    doLast {
        val banned = listOf("java/awt/", "javax/swing/", "com/sun/jna/")
        val hits = classesDir.get().asFile.walkTopDown().filter { it.extension == "class" }.flatMap { f ->
            val text = String(f.readBytes(), Charsets.ISO_8859_1)
            banned.filter { text.contains(it) }.map { "${f.name} -> $it" }
        }.toList()
        check(hits.isEmpty()) { "Desktop-only references in level 1: $hits" }
        println("verifyLevel1NoDesktop: ${classesDir.get().asFile.walkTopDown().count { it.extension == "class" }} class files, no java.awt/javax.swing/com.sun.jna references")
    }
}

tasks.test {
    dependsOn(prepareTestCwd, verifyLevel1NoDesktop)
    // Evidence run: always execute, never restore from the build cache.
    outputs.cacheIf { false }
    workingDir = layout.buildDirectory.dir("romraider/testcwd").get().asFile
    // No java.awt.headless override: with a display (e.g. xvfb-run) the level-2 tests run,
    // without one they are skipped and the HeadlessException evidence test runs instead.
    environment("DISPLAY", System.getenv("DISPLAY") ?: "")
    inputs.property("display", System.getenv("DISPLAY") ?: "")
    testLogging {
        events("passed", "failed", "skipped")
        showStandardStreams = true
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

// Never produce a distributable artifact by accident.
tasks.jar {
    archiveClassifier.set("DO-NOT-DISTRIBUTE-gpl-linked")
}
