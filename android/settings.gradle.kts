// The Android build of Hulk Recompiled (arm64-v8a). It is a separate Gradle build from the desktop CMake project: see
// android/README.md. Building it needs the Android SDK with NDK r26+ and a JDK 17.
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "HulkRecompiled"
include(":app")
