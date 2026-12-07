import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.util.zip.ZipFile

// The app module: SDL3's activity (org.libsdl.app.SDLActivity, from the official SDL3 Android archive) plus the port's
// native library. The game itself is C++ in app/src/main/cpp; there is no Java game code.
//
// SDL3 is the release artifact `SDL3-devel-<version>-android.zip`'s SDL3-<version>.aar: it carries the Java classes, the
// arm64-v8a libSDL3.so and the prefab package CMake's find_package(SDL3) reads. It is downloaded once into app/libs
// (git-ignored, never committed: it is a 16 MiB binary and its own release is the source of truth) and checked against
// the SHA-256 of the release asset. Pass -Psdl3Aar=/path/to/SDL3-<version>.aar, or set SDL3_AAR, to use a local copy.
val sdl3Version = "3.4.16"
val sdl3AarName = "SDL3-$sdl3Version.aar"
val sdl3DevelDefaultUrl = "https://github.com/libsdl-org/SDL/releases/download/release-$sdl3Version/SDL3-devel-$sdl3Version-android.zip"
val sdl3DevelDefaultSha256 = "e1da8d9298471ea4ab8c6d48a804c0ac5415f35f30fcf7eba61aa7357e165765"
val sdl3AarOverride: String? = (findProperty("sdl3Aar") as String?) ?: System.getenv("SDL3_AAR")
val sdl3AarFile = layout.projectDirectory.file("libs/$sdl3AarName").asFile

// One download serves both this build and android/README.md's stand-alone CMake build.
val fetchSdl3AndroidArchive = tasks.register("fetchSdl3AndroidArchive") {
    group = "hulk"
    description = "Downloads the official SDL3 $sdl3Version Android archive into app/libs"
    outputs.file(sdl3AarFile)
    onlyIf { !sdl3AarFile.isFile }
    doLast {
        val url = providers.gradleProperty("sdl3Url").getOrElse(sdl3DevelDefaultUrl)
        val expected = providers.gradleProperty("sdl3Sha256").getOrElse(sdl3DevelDefaultSha256)
        val work = temporaryDir.apply { mkdirs() }
        val zip = File(work, "SDL3-devel-$sdl3Version-android.zip")
        logger.lifecycle("Downloading $url")
        URI(url).toURL().openStream().use { input -> zip.outputStream().use { input.copyTo(it) } }
        val sha256 = MessageDigest.getInstance("SHA-256").digest(zip.readBytes())
            .joinToString("") { byte -> "%02x".format(byte) }
        if (!sha256.equals(expected, ignoreCase = true)) {
            throw GradleException("$url: SHA-256 $sha256 does not match the pinned $expected")
        }
        ZipFile(zip).use { archive ->
            val entry = archive.getEntry(sdl3AarName)
                ?: throw GradleException("$url does not contain $sdl3AarName")
            sdl3AarFile.parentFile.mkdirs()
            archive.getInputStream(entry).use { input -> sdl3AarFile.outputStream().use { input.copyTo(it) } }
        }
        logger.lifecycle("SDL3 $sdl3Version for Android: ${sdl3AarFile.absolutePath}")
    }
}

plugins {
    id("com.android.application")
}

android {
    namespace = "org.hulkrecompiled"
    compileSdk = 35

    // A preinstalled NDK (CI sets ANDROID_NDK_LATEST_HOME) is used as it is; otherwise the plugin's own default applies.
    sequenceOf("ANDROID_NDK_LATEST_HOME", "ANDROID_NDK_HOME", "ANDROID_NDK_ROOT")
        .mapNotNull { System.getenv(it) }
        .map { File(it).name }
        .firstOrNull { Regex("""\d+\.\d+\.\d+""").matches(it) }
        ?.let { ndkVersion = it }

    defaultConfig {
        applicationId = "org.hulkrecompiled"
        // API 29 is the floor: SDL3's Android backend and a GL ES 3.0 surface are both well inside it, and it keeps the
        // scoped-storage rules the player's game files and saves rely on.
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "0.1-android"

        // one ABI: the port targets arm64-v8a (devices and most handhelds running the game)
        ndk { abiFilters += "arm64-v8a" }

        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=c++_static")
            }
        }
    }

    buildFeatures {
        // prefab makes the SDL3 archive's package visible to find_package(SDL3 CONFIG) in the native build
        prefab = true
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        abortOnError = false
    }
}

dependencies {
    if (sdl3AarOverride != null) {
        implementation(files(sdl3AarOverride))
    } else {
        implementation(files(fetchSdl3AndroidArchive))
    }
}
