import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType

plugins {
    kotlin("jvm") version "2.0.21"
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.21"
    id("org.jetbrains.compose") version "1.7.3"
}

group = "io.github.delphicchen.openthermal"
version = "0.1.0"

/** The phone app's sources: only the platform-free pipeline files below are compiled here. */
val phoneSrc = "../app/src/main/java"

kotlin {
    jvmToolchain(21)
    sourceSets["main"].kotlin.apply {
        srcDir(phoneSrc)
        include(
            "com/magnity/desktop/**",
            "android/graphics/**",            // stand-in for the one Android class ImageOps names
            "com/magnity/viewer/pipeline/Palettes.kt",
            "com/magnity/viewer/pipeline/ImageOps.kt",
            "com/magnity/viewer/pipeline/TemporalDenoise.kt",
            "com/magnity/viewer/pipeline/DetailEnhance.kt",
        )
    }
}

/** Windows build from this Linux machine (windowsDist): the same jars with skiko's Windows natives. */
val windowsRuntime: Configuration by configurations.creating {
    isCanBeConsumed = false
    // resolved as the JVM runtime classpath is (skiko also publishes an Android variant)
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE, objects.named(TargetJvmEnvironment.STANDARD_JVM))
        attribute(KotlinPlatformType.attribute, KotlinPlatformType.jvm)
    }
}

dependencies {
    implementation(compose.desktop.common)
    implementation(compose.material3)
    runtimeOnly(compose.desktop.currentOs)
    windowsRuntime(compose.desktop.windows_x64)
    windowsRuntime(compose.material3)
}

/** A full JDK 21 with jmods (jpackage / jlink): -PjdkLinux=…, -PjdkWindows=… (PLAN_DESKTOP.md). */
val jdkLinux = providers.gradleProperty("jdkLinux").orNull
val jdkWindows = providers.gradleProperty("jdkWindows").orNull

/** What the app needs of the JDK (compose's suggestRuntimeModules, plus prefs). */
val runtimeModules = listOf("java.base", "java.desktop", "java.prefs", "java.logging", "java.management",
                            "java.naming", "jdk.unsupported", "jdk.accessibility", "jdk.zipfs")

compose.desktop {
    application {
        mainClass = "com.magnity.desktop.MainKt"
        jdkLinux?.let { javaHome = it }
        nativeDistributions {
            targetFormats(TargetFormat.Deb)
            packageName = "MagViewer"
            packageVersion = project.version.toString()
            description = "Thermal camera viewer"
            vendor = "OpenThermal"
            modules(*runtimeModules.toTypedArray())
            linux { shortcut = true; menuGroup = "Graphics" }
        }
    }
}

/** The camera library (native/, UvcRaw): Linux with this machine's g++, Windows with MinGW-w64
 *  in Docker; both ride in the jar under /native/<os>-x64/, so either OS's build has both. */
val nativeOut = layout.buildDirectory.dir("native-res/native")
fun nativeTask(os: String, jdk: () -> String?) = tasks.register<Exec>("native${os.replaceFirstChar { it.uppercase() }}") {
    inputs.files(fileTree("native"))
    outputs.dir(nativeOut.map { it.dir("$os-x64") })
    doFirst { require(jdk() != null) { "pass -PjdkLinux=… -PjdkWindows=… (their include/ has jni.h)" } }
    executable = "sh"
    argumentProviders.add(CommandLineArgumentProvider {
        listOf("native/build.sh", os, jdk() ?: "", nativeOut.get().asFile.path)
    })
}
val nativeLinux = nativeTask("linux") { jdkLinux }
val nativeWindows = nativeTask("windows") { jdkWindows }
sourceSets["main"].resources.srcDir(layout.buildDirectory.dir("native-res"))
tasks.processResources { dependsOn(nativeLinux, nativeWindows) }

/** Linux: the app image (createDistributable) as a tar.gz. */
tasks.register<Tar>("linuxTarGz") {
    dependsOn("createDistributable")
    from(layout.buildDirectory.dir("compose/binaries/main/app"))
    archiveFileName.set("MagViewer-desktop-${project.version}-linux-x64.tar.gz")
    destinationDirectory.set(layout.buildDirectory.dir("dist"))
    compression = Compression.GZIP
}

/** Windows: a runtime made by jlink from the Windows JDK's jmods, the jars, a launcher. */
val windowsJre = tasks.register<Exec>("windowsJre") {
    val out = layout.buildDirectory.dir("windows/runtime").get().asFile
    onlyIf { jdkLinux != null && jdkWindows != null }
    doFirst { out.deleteRecursively() }
    executable = "$jdkLinux/bin/jlink"
    args("--module-path", "$jdkWindows/jmods", "--add-modules", runtimeModules.joinToString(","),
         "--output", out.path, "--strip-debug", "--no-header-files", "--no-man-pages", "--compress=zip-6")
}

tasks.register<Zip>("windowsDist") {
    dependsOn(windowsJre, tasks.jar)
    doFirst { require(jdkLinux != null && jdkWindows != null) { "pass -PjdkLinux=… -PjdkWindows=…" } }
    val root = "MagViewer"
    into("$root/runtime") { from(layout.buildDirectory.dir("windows/runtime")) }
    into("$root/lib") {
        from(tasks.jar)
        from(windowsRuntime)
    }
    into(root) { from("packaging/windows") }
    archiveFileName.set("MagViewer-desktop-${project.version}-windows-x64.zip")
    destinationDirectory.set(layout.buildDirectory.dir("dist"))
}
