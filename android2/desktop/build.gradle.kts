import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

plugins {
    kotlin("jvm") version "2.0.21"
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.21"
    id("org.jetbrains.compose") version "1.7.3"
}

group = "io.github.delphicchen.openthermal"
version = "0.3.5"

/** The phone app's sources: only the platform-free pipeline files below are compiled here. */
val phoneSrc = "../app/src/main/java"

kotlin {
    jvmToolchain(21)
    sourceSets["main"].kotlin.apply {
        srcDir(phoneSrc)
        include(
            "com/magnity/desktop/**",
            "android/**",                     // stand-ins for the Android classes the phone sources name
            "com/magnity/viewer/usb/ThermalSourcesDesktop.kt",   // ThermalSources: the desktop's own
            "com/magnity/viewer/pipeline/Palettes.kt",
            "com/magnity/viewer/pipeline/ImageOps.kt",
            "com/magnity/viewer/pipeline/TemporalDenoise.kt",
            "com/magnity/viewer/pipeline/FlatField.kt",     // a bigger lens's ring, per camera
            "com/magnity/viewer/pipeline/DetailEnhance.kt",
            "com/magnity/viewer/pipeline/AutoDisplay.kt",   // auto range glide, AUTO γ
            "com/magnity/viewer/media/MgtFormat.kt",        // the .mgt format, read and written
            // the HIK 4117 (Hik), on the Android USB stand-ins (android/hardware/usb)
            "com/magnity/viewer/usb/ThermalSource.kt",
            "com/magnity/viewer/usb/Hik4117Source.kt",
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
            packageName = "LibreTherm"
            packageVersion = project.version.toString()
            description = "Thermal camera viewer"
            vendor = "LibreTherm"
            modules(*runtimeModules.toTypedArray())
            linux { shortcut = true; menuGroup = "Graphics"; iconFile.set(project.file("src/main/resources/icon.png")) }
            appResourcesRootDir.set(layout.buildDirectory.dir("app-res"))   // legal/ (appLegal)
        }
    }
}

/** The camera library (native/, UvcRaw): Linux with this machine's g++, Windows with MinGW-w64
 *  in Docker; both ride in the jar under /native/<os>-x64/, so either OS's build has both. */
val nativeOut = layout.buildDirectory.dir("native-res/native")
fun nativeTask(os: String, jdk: () -> String?) = tasks.register<Exec>("native${os.replaceFirstChar { it.uppercase() }}") {
    inputs.files(fileTree("native") { exclude("*/third_party/**", "*/build*/**") })
    inputs.files("../app/src/main/cpp/sr_core.h", "../app/src/main/cpp/row_pool.h", "../app/src/main/cpp/frame_interp.cpp")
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
/** Thermal SR, into the jar under /sr/ (ThermalSr): v6 and its medium / lite versions, the phone
 *  APK's own models; v7, the phone's NPU model converted to ncnn (models/sr/). */
val srModels = tasks.register<Copy>("srModels") {
    from("../app/src/main/assets/model") { include("thermal_160x120_fp16.param", "thermal_160x120_fp16.bin") }
    from("../app/src/main/assets/model-medium") {
        include("thermal_160x120_fp16.param", "thermal_160x120_fp16.bin")
        rename("thermal_(.*)", "thermal_v6medium_$1")
    }
    from("../app/src/main/assets/model-lite") {
        include("thermal_160x120_fp16.param", "thermal_160x120_fp16.bin")
        rename("thermal_(.*)", "thermal_v6lite_$1")
    }
    from("models/sr")
    into(layout.buildDirectory.dir("sr-res/sr"))
}
sourceSets["main"].resources.srcDir(layout.buildDirectory.dir("sr-res"))
tasks.processResources { dependsOn(nativeLinux, nativeWindows, srModels) }

/** The bundled libraries' licences and THIRD_PARTY_NOTICES.md: legal/ in every package. */
val appLegal = tasks.register<Sync>("appLegal") {
    from("packaging/legal")
    from("../THIRD_PARTY_NOTICES.md")
    into(layout.buildDirectory.dir("app-res/common/legal"))
}
tasks.matching { it.name == "prepareAppResources" }.configureEach { dependsOn(appLegal) }

/** Linux: the app image (createDistributable) as a tar.gz. */
tasks.register<Tar>("linuxTarGz") {
    dependsOn("createDistributable")
    from(layout.buildDirectory.dir("compose/binaries/main/app"))
    archiveFileName.set("LibreTherm-desktop-${project.version}-linux-x64.tar.gz")
    destinationDirectory.set(layout.buildDirectory.dir("dist"))
    compression = Compression.GZIP
}

/**
 * Linux: the .deb (packageDeb, jpackage), made to install anywhere:
 * - built here on Debian 13 it names the 64-bit-time libraries (libasound2t64, libpng16-16t64),
 *   which Debian 12 / Ubuntu 22.04 call libasound2 / libpng16-16; either now satisfies it;
 * - its scripts ran xdg-desktop-menu, which fails (and leaves the package half installed) where
 *   there is no menu folder yet: the menu entry is a plain file of the package instead;
 * - the MAG160 (magbridge) and the HIK 4117 (ltusb): libusb, and a udev rule giving the
 *   logged-in user those cameras.
 */
tasks.register<Exec>("linuxDeb") {
    dependsOn("packageDeb")
    val tmp = layout.buildDirectory.dir("deb-fix").get().asFile
    val out = layout.buildDirectory.file("dist/LibreTherm-desktop-${project.version}-linux-amd64.deb").get().asFile
    inputs.dir(layout.buildDirectory.dir("compose/binaries/main/deb"))   // else a stale .deb counts as done
    outputs.file(out)
    commandLine("sh", "-c", """
        set -e
        deb=$(ls build/compose/binaries/main/deb/*.deb)
        rm -rf "$1"; dpkg-deb -R "${'$'}deb" "$1"
        sed -i -E '/^Depends:/ s/(lib[a-z0-9.-]+)t64([,]|${'$'})/\1t64 | \1\2/g; /^Depends:/ s/, xdg-utils//' "$1/DEBIAN/control"
        sed -i '/xdg-desktop-menu/d' "$1/DEBIAN/postinst" "$1/DEBIAN/prerm"
        sed -i -E '/^Depends:/ s/$/, libusb-1.0-0/' "$1/DEBIAN/control"
        mkdir -p "$1/usr/lib/udev/rules.d"
        printf '%s\n' '# LibreTherm: the logged-in user may open a Magnity MAG160 (USB 833c) and a HIK 4117 (2bdf:0101)' \
            'SUBSYSTEM=="usb", ATTR{idVendor}=="833c", MODE="0660", TAG+="uaccess"' \
            'SUBSYSTEM=="usb", ATTR{idVendor}=="2bdf", ATTR{idProduct}=="0101", MODE="0660", TAG+="uaccess"' \
            > "$1/usr/lib/udev/rules.d/70-libretherm-mag160.rules"
        sed -i '1a command -v udevadm > /dev/null \&\& { udevadm control --reload-rules; udevadm trigger --subsystem-match=usb --attr-match=idVendor=833c; udevadm trigger --subsystem-match=usb --attr-match=idVendor=2bdf; } || true' "$1/DEBIAN/postinst"
        mkdir -p "$1/usr/share/applications"
        sed 's/^Exec=.*/& %f/' "$1/opt/libretherm/lib/libretherm-LibreTherm.desktop" > "$1/usr/share/applications/libretherm.desktop"
        chmod -R go-w "$1/usr"
        dpkg-deb --root-owner-group -Zxz --build "$1" "$2" > /dev/null
        rm -rf "$1"
    """.trimIndent(), "sh", tmp.path, out.path)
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

/** LibreTherm.exe (packaging/windows/launcher): starts the runtime on the jars, no console window. */
val windowsLauncher = tasks.register<Exec>("windowsLauncher") {
    val out = layout.buildDirectory.dir("windows/launcher")
    inputs.files(fileTree("packaging/windows/launcher")); inputs.property("version", project.version)
    outputs.file(out.map { it.file("LibreTherm.exe") })
    executable = "sh"
    argumentProviders.add(CommandLineArgumentProvider {
        listOf("packaging/windows/launcher/build.sh", out.get().asFile.path, project.version.toString())
    })
}

/** The app folder's contents: the runtime and the jars (the launcher is added per layout). */
fun CopySpec.windowsApp() {
    into("runtime") { from(layout.buildDirectory.dir("windows/runtime")) }
    into("legal") { from(appLegal) }
    into("lib") {
        from(tasks.jar)
        from(windowsRuntime)
    }
}

/** The folder layout: LibreTherm\LibreTherm.exe next to runtime\ and lib\. */
tasks.register<Zip>("windowsDist") {
    dependsOn(windowsJre, tasks.jar, windowsLauncher)
    doFirst { require(jdkLinux != null && jdkWindows != null) { "pass -PjdkLinux=… -PjdkWindows=…" } }
    into("LibreTherm") {
        windowsApp()
        from(windowsLauncher)
    }
    archiveFileName.set("LibreTherm-desktop-${project.version}-windows-x64.zip")
    destinationDirectory.set(layout.buildDirectory.dir("dist"))
}

/** The single-file layout's payload: the app folder as a zip, the same bytes for the same content. */
val windowsPayload = tasks.register<Zip>("windowsPayload") {
    dependsOn(windowsJre, tasks.jar)
    windowsApp()
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    archiveFileName.set("payload.zip")
    destinationDirectory.set(layout.buildDirectory.dir("windows"))
}

/**
 * One exe: LibreTherm.exe, the payload zip, then the 48-byte trailer launcher.c reads
 * (zip offset, zip size, the unpack folder's name "<version>-<hash>", "MVPACK01").
 */
tasks.register("windowsExe") {
    dependsOn(windowsLauncher, windowsPayload)
    val launcher = layout.buildDirectory.file("windows/launcher/LibreTherm.exe")
    val payload = layout.buildDirectory.file("windows/payload.zip")
    val out = layout.buildDirectory.file("dist/LibreTherm-desktop-${project.version}-windows-x64.exe")
    inputs.files(launcher, payload); outputs.file(out)
    doLast {
        val exe = launcher.get().asFile.readBytes()
        val zip = payload.get().asFile
        val hash = MessageDigest.getInstance("SHA-256").let { md ->
            zip.inputStream().use { s -> val b = ByteArray(1 shl 16); while (true) { val n = s.read(b); if (n < 0) break; md.update(b, 0, n) } }
            md.digest().take(4).joinToString("") { b: Byte -> "%02x".format(b) }
        }
        val tag = "${project.version}-$hash".toByteArray()
        require(tag.size < 24) { "tag too long: ${String(tag)}" }
        val trailer = ByteBuffer.allocate(48).order(ByteOrder.LITTLE_ENDIAN)
            .putLong(exe.size.toLong()).putLong(zip.length()).put(tag.copyOf(24)).put("MVPACK01".toByteArray())
        out.get().asFile.outputStream().use { o ->
            o.write(exe)
            zip.inputStream().use { it.copyTo(o) }
            o.write(trailer.array())
        }
    }
}
