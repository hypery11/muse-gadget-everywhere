import javax.inject.Inject
import org.gradle.process.ExecOperations

plugins {
    id("com.android.application")
    id("com.chaquo.python")
}

val modernRuntime = providers.gradleProperty("modernRuntime").orNull == "true"
// One set of ABIs per build flavour; the native libraries are built for exactly these.
val packagedAbis = if (modernRuntime) listOf("arm64-v8a", "x86_64") else listOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
val nativeNdkVersion = "28.2.13676358"

// libmuse_wakeword.so and libopus.so, built from pinned sources by scripts/build_native.py.
abstract class BuildNativeLibs : DefaultTask() {
    @get:InputFile @get:PathSensitive(PathSensitivity.RELATIVE) abstract val script: RegularFileProperty
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val wakewordSources: DirectoryProperty
    @get:InputFile @get:PathSensitive(PathSensitivity.RELATIVE) abstract val resampler: RegularFileProperty
    @get:Input abstract val ndkPath: Property<String>
    @get:Input abstract val abis: ListProperty<String>
    @get:Internal abstract val offline: Property<Boolean>
    @get:OutputDirectory abstract val outputDir: DirectoryProperty
    @get:Inject abstract val execOperations: ExecOperations

    @TaskAction
    fun build() {
        execOperations.exec {
            commandLine(
                listOf(
                    "python3", script.get().asFile.path,
                    "--abis", abis.get().joinToString(","),
                    "--out", outputDir.get().asFile.path,
                    "--ndk", ndkPath.get(),
                ) + if (offline.get()) listOf("--offline") else emptyList()
            )
        }
    }
}

// The repository's NOTICE is the single copy; the app ships it as an asset for its licenses screen.
abstract class CopyNotice : DefaultTask() {
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val notice: RegularFileProperty
    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    @TaskAction
    fun copy() {
        val target = outputDir.get().dir("licenses").asFile
        target.mkdirs()
        notice.get().asFile.copyTo(target.resolve("NOTICE"), overwrite = true)
    }
}

android {
    namespace = "ai.muse.gadgeteverywhere"
    compileSdk = 35
    // Pinned: the same NDK builds the wake word and Opus libraries (scripts/build_native.py).
    ndkVersion = nativeNdkVersion

    defaultConfig {
        applicationId = "ai.muse.gadgeteverywhere"
        // 24 is the floor: Chaquopy needs 21+, and BLE peripheral stacks
        // before 24 are too buggy to pair against. Everything 26+ (channels,
        // startForegroundService) is runtime-gated in GadgetService.
        minSdk = 24
        targetSdk = 35
        versionCode = 13
        versionName = if (modernRuntime) "0.6.0-beta.1-modern" else "0.6.0-beta.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk {
            // One APK for every Android device. Python 3.11 is the newest
            // interpreter Chaquopy ships for 32-bit ABIs, and it still
            // covers all four: ARM phones/TV (arm64 + 32-bit userspace
            // like Sabrina), Intel Chromebooks and emulators (x86_64),
            // and legacy 32-bit emulators (x86).
            abiFilters += packagedAbis
        }
    }
    // Device tests reuse upstream's pairing vectors instead of copying them.
    sourceSets.getByName("androidTest").assets.srcDir("../vendor/muse-gadget-sdk/linux/tests/vectors")
    // Release keys stay outside source control. Missing values produce an
    // explicitly unsigned APK, never a release signed with the debug key.
    val releaseStore = providers.environmentVariable("MUSE_RELEASE_STORE").orNull
    if (releaseStore != null) {
        signingConfigs.create("production") {
            storeFile = file(releaseStore)
            storePassword = providers.environmentVariable("MUSE_RELEASE_STORE_PASSWORD").get()
            keyAlias = providers.environmentVariable("MUSE_RELEASE_KEY_ALIAS").get()
            keyPassword = providers.environmentVariable("MUSE_RELEASE_KEY_PASSWORD").get()
        }
    }
    packaging {
        // Upstream loads libmuse_wakeword.so only from a real file in nativeLibraryDir, so the
        // libraries are extracted at install time. This applies to every native library in the app.
        jniLibs.useLegacyPackaging = true
    }
    splits {
        abi {
            isEnable = providers.gradleProperty("splitApks").orNull == "true"
            reset()
            include("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
            isUniversalApk = true
        }
    }
    // The system's per-app language list comes from the values-* folders (res/resources.properties names the default).
    androidResources { generateLocaleConfig = true }
    buildTypes {
        debug {
            // en-XA (long, accented) and ar-XB (right to left) show layouts a translation would break.
            isPseudoLocalesEnabled = true
        }
        release {
            isMinifyEnabled = false
            if (releaseStore != null) signingConfig = signingConfigs.getByName("production")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    lint {
        // Target 35 is the runtime-validated baseline. Newer SDKs and emulator
        // images exist, but their behavior changes have not been validated here.
        // New issues still fail the build; only baselined ones are silent.
        baseline = file("lint-baseline.xml")
        // scripts/check_translations.py decides which languages must be complete.
        warning += "MissingTranslation"
    }
}

val buildNativeLibs = tasks.register<BuildNativeLibs>("buildNativeLibs") {
    script.set(rootProject.file("scripts/build_native.py"))
    wakewordSources.set(rootProject.file("vendor/muse-gadget-sdk/esp32/components/muse_wakeword"))
    resampler.set(rootProject.file("vendor/muse-gadget-sdk/linux/wakeword/ww_resample.c"))
    ndkPath.set(androidComponents.sdkComponents.ndkDirectory.map { it.asFile.absolutePath })
    abis.set(packagedAbis)
    offline.set(gradle.startParameter.isOffline)
    outputDir.set(layout.buildDirectory.dir("native/${if (modernRuntime) "modern" else "universal"}/jniLibs"))
}
val copyNotice = tasks.register<CopyNotice>("copyNoticeAsset") {
    notice.set(rootProject.file("NOTICE"))
    outputDir.set(layout.buildDirectory.dir("generated/notice"))
}
androidComponents {
    onVariants { variant ->
        // Generated source directories carry the task dependency into merge*JniLibFolders and merge*Assets.
        variant.sources.jniLibs?.addGeneratedSourceDirectory(buildNativeLibs, BuildNativeLibs::outputDir)
        variant.sources.assets?.addGeneratedSourceDirectory(copyNotice, CopyNotice::outputDir)
    }
}

chaquopy {
    defaultConfig {
        // Build machine must have this exact Python (Chaquopy looks for
        // `python3.11` on PATH). 3.11 is the newest Python with 32-bit
        // (armeabi-v7a) Chaquopy support; cryptography wheels exist for cp311.
        version = if (modernRuntime) "3.13" else "3.11"
        providers.environmentVariable("MUSE_BUILD_PYTHON").orNull?.let { buildPython(it) }
        pip {
            options("--find-links", project.file("wheels").absolutePath)
            install("-r", "requirements-android.txt")
        }
    }
    sourceSets {
        getByName("main") {
            // Our overlay plus upstream musegadget straight from the submodule:
            // no fork, no copy, `git submodule update` tracks upstream.
            srcDirs("src/main/python", "../vendor/muse-gadget-sdk/linux/src")
        }
    }
}

dependencies {
    implementation("androidx.exifinterface:exifinterface:1.4.2")
    implementation("androidx.media3:media3-exoplayer:1.5.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.5.1")
    implementation("androidx.media3:media3-exoplayer-dash:1.5.1")
    implementation("androidx.media3:media3-ui:1.5.1")
    implementation("androidx.media3:media3-session:1.5.1")
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
    implementation("com.google.mlkit:barcode-scanning:17.3.0")
    implementation("com.google.zxing:core:3.6.0")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
