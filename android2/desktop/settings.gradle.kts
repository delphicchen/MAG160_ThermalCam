// LibreTherm Desktop (PLAN_DESKTOP.md): its own Gradle build, beside the phone app's — it
// compiles the phone's platform-free pipeline sources in place (build.gradle.kts), and the
// phone build never sees this one.
pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
        google()
    }
}
dependencyResolutionManagement {
    repositories {
        mavenCentral()
        google()
    }
}
rootProject.name = "LibreThermDesktop"
