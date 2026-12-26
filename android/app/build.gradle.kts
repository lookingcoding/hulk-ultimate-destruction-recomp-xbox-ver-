import java.io.File
import java.net.URI
import java.security.KeyStore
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
            // AGP puts CMake's build tree in <module>/.cxx. The workstation keeps build output off the system drive, so
            // -PandroidNativeBuildDir=/some/where redirects it; unset, AGP's own default stands.
            (findProperty("androidNativeBuildDir") as String?)?.let { buildStagingDirectory = File(it) }
        }
    }

    signingConfigs {
        getByName("debug") {
            storeFile = file("hulk-debug.keystore")
            storePassword = "android"
            keyAlias = "hulkdebug"
            keyPassword = "android"
        }
    }

    packaging {
        jniLibs {
            // Extract native executables (libxbe_recomp.so, libclang.so, liblld.so) to nativeLibraryDir
            // so ProcessBuilder can exec them on-device under Android 10+ SELinux rules.
            useLegacyPackaging = true
        }
    }

    // Package the hook lists from this variant's actual native libraries.
    buildTypes.configureEach {
        val hookAssets = layout.buildDirectory.dir("generated/guestHooks/$name").get().asFile
        externalNativeBuild.cmake.arguments += "-DHULK_HOOK_ASSETS=" + hookAssets.invariantSeparatorsPath
        sourceSets.getByName(name).assets.srcDir(hookAssets)
        val suffix = name.replaceFirstChar { it.uppercaseChar() }
        tasks.matching { it.name == "merge${suffix}Assets" }.configureEach {
            dependsOn("externalNativeBuild$suffix")
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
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
    implementation("com.android.tools.build:apksig:8.7.3")
}

// The preview already ships this debug signing identity for on-device updates. Export it on
// the build host so Android does not have to open a PKCS#12 store with device-specific providers.
abstract class ExportPreviewSigner : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val keystore: RegularFileProperty

    @get:OutputDirectory
    abstract val assets: DirectoryProperty

    @TaskAction
    fun export() {
        val password = "android".toCharArray()
        val store = KeyStore.getInstance("PKCS12")
        keystore.get().asFile.inputStream().use { store.load(it, password) }
        val key = store.getKey("hulkdebug", password)
        val chain = store.getCertificateChain("hulkdebug")
        check(key.algorithm == "RSA" && key.format == "PKCS#8" && chain.size == 1) {
            "Expected a self-signed RSA debug identity"
        }
        val destination = assets.dir("preview-signer").get().asFile.apply { mkdirs() }
        destination.resolve("key.pk8").writeBytes(key.encoded)
        destination.resolve("cert.der").writeBytes(chain.single().encoded)
    }
}

androidComponents.onVariants(androidComponents.selector().withBuildType("debug")) { variant ->
    val signer = tasks.register<ExportPreviewSigner>("exportPreviewSigner") {
        keystore.set(layout.projectDirectory.file("hulk-debug.keystore"))
        assets.set(layout.buildDirectory.dir("generated/previewSignerAssets"))
    }
    variant.sources.assets?.addGeneratedSourceDirectory(signer, ExportPreviewSigner::assets)
}

// The APK's native libraries.
//
// externalNativeBuild builds libmain.so, which has DT_NEEDED libSDL3.so, and prefab shows CMake where SDL3's package is,
// but prefab does not package anything: AGP's merge*JniLibFolders only collects jniLibs and the AAR's `jni/` folder. SDL3's
// archive keeps the library at prefab/modules/SDL3-shared/libs/android.<abi>/libSDL3.so, so AGP never copied it and the
// APK shipped without libSDL3.so at all. Extract it into a generated jniLibs folder that is part of the main source set,
// so it is merged and packaged next to libmain.so (lib/arm64-v8a/ in the APK).
val sdl3JniLibsDir = layout.buildDirectory.dir("generated/sdl3JniLibs")
val packagedAbis = android.defaultConfig.ndk.abiFilters.toList().ifEmpty { listOf("arm64-v8a") }
val sdl3AarInput = if (sdl3AarOverride != null) file(sdl3AarOverride) else sdl3AarFile

val extractSdl3JniLibs = tasks.register("extractSdl3JniLibs") {
    group = "hulk"
    description = "Extracts SDL3-shared's android libs from the SDL3 archive into build/generated/sdl3JniLibs"
    if (sdl3AarOverride == null) {
        dependsOn(fetchSdl3AndroidArchive)
    }
    inputs.file(sdl3AarInput)
    outputs.dir(sdl3JniLibsDir)
    doLast {
        val archive = sdl3AarInput
        if (!archive.isFile) {
            throw GradleException("SDL3 archive not found: ${archive.absolutePath} (run fetchSdl3AndroidArchive, or pass -Psdl3Aar=<path>)")
        }
        val destRoot = sdl3JniLibsDir.get().asFile
        destRoot.deleteRecursively()
        // prefab/modules/<module>/libs/android.<abi>/<library>.so is the only place SDL3's prebuilt shared library lives.
        val sharedLibEntry = Regex("""^prefab/modules/([^/]+)/libs/android\.([^/]+)/([^/]+\.so)$""")
        val wanted = packagedAbis.toSet()
        var extracted = 0
        ZipFile(archive).use { zip ->
            zip.entries().asSequence().forEach { entry ->
                val (module, abi, name) = sharedLibEntry.matchEntire(entry.name)?.destructured ?: return@forEach
                if (module != "SDL3-shared" || abi !in wanted) return@forEach
                val target = File(destRoot, "$abi/$name")
                target.parentFile.mkdirs()
                zip.getInputStream(entry).use { input -> target.outputStream().use { input.copyTo(it) } }
                logger.lifecycle("sdl3JniLibs: ${entry.name} -> ${target.relativeTo(destRoot)}")
                extracted++
            }
        }
        if (extracted == 0) {
            throw GradleException("${archive.name} has no prefab/modules/SDL3-shared/libs/android.<abi>/*.so for ${wanted.joinToString()}")
        }
        // libmain.so's DT_NEEDED is libSDL3.so, so a build without it is an APK that dies in System.loadLibrary("main").
        val missing = wanted.filter { abi -> !File(destRoot, "$abi/libSDL3.so").isFile }
        if (missing.isNotEmpty()) {
            throw GradleException("SDL3-shared has no libSDL3.so for ${missing.joinToString()}")
        }
    }
}

// The AAR's prefab library, added to the source set the same way app/src/main/jniLibs would be.
android.sourceSets["main"].jniLibs.srcDir(extractSdl3JniLibs.map { sdl3JniLibsDir.get().asFile })
tasks.matching { it.name.startsWith("merge") && it.name.endsWith("JniLibFolders") }.configureEach { dependsOn(extractSdl3JniLibs) }
tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(extractSdl3JniLibs) }
