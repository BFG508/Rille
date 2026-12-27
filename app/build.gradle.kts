import java.io.File
import java.util.Properties
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import javax.inject.Inject

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

val signing = Properties().apply {
    val text = providers.fileContents(rootProject.layout.projectDirectory.file("secrets/keystore.properties")).asText.orNull
    if (text != null) load(text.reader())
}

/** The VERSION file is the only place the number is written; 1.2.3 becomes build 10203. */
val appVersion = providers.fileContents(rootProject.layout.projectDirectory.file("VERSION")).asText.get().trim()
val appBuild = appVersion.substringBefore('-').split('.').map(String::toInt).let { (major, minor, patch) -> major * 10_000 + minor * 100 + patch }
val rilleNdkVersion = "28.2.13676358"

val localPropsText = providers.fileContents(rootProject.layout.projectDirectory.file("local.properties")).asText.orNull
val sdkDirPath: String = providers.environmentVariable("ANDROID_HOME").orNull
    ?: providers.environmentVariable("ANDROID_SDK_ROOT").orNull
    ?: localPropsText?.let {
        Properties().apply { load(it.reader()) }.getProperty("sdk.dir")
    }
    ?: error("Android SDK path not found in ANDROID_HOME, ANDROID_SDK_ROOT, or local.properties")

abstract class BuildRustTask : DefaultTask() {
    @get:Inject
    abstract val execOperations: ExecOperations

    @get:Input
    abstract val manifestPath: Property<String>

    @get:Input
    abstract val targetDirPath: Property<String>

    @get:Input
    abstract val sdkPath: Property<String>

    @get:Input
    abstract val ndkVersion: Property<String>

    @get:Input
    abstract val cargoProfile: Property<String>

    @get:Input
    abstract val abis: ListProperty<String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun build() {
        val osName = System.getProperty("os.name").lowercase()
        val isWin = osName.contains("win")
        val hostTag = when {
            isWin -> "windows-x86_64"
            osName.contains("mac") -> "darwin-x86_64"
            else -> "linux-x86_64"
        }
        val ndkBin = File(sdkPath.get(), "ndk/${ndkVersion.get()}/toolchains/llvm/prebuilt/$hostTag/bin")
        val cargoExe = if (isWin) "cargo.exe" else "cargo"
        val profile = cargoProfile.get()
        val outRoot = outputDir.get().asFile
        val targetRoot = File(targetDirPath.get())

        val mapping = mapOf(
            "arm64-v8a" to Triple("aarch64-linux-android", "aarch64-linux-android21-clang", "AARCH64_LINUX_ANDROID", true),
            "armeabi-v7a" to Triple("armv7-linux-androideabi", "armv7a-linux-androideabi21-clang", "ARMV7_LINUX_ANDROIDEABI", false),
            "x86_64" to Triple("x86_64-linux-android", "x86_64-linux-android21-clang", "X86_64_LINUX_ANDROID", true),
            "x86" to Triple("i686-linux-android", "i686-linux-android21-clang", "I686_LINUX_ANDROID", false),
        )

        outRoot.deleteRecursively()
        for (abi in abis.get()) {
            val spec = mapping[abi] ?: error("Unsupported ABI: $abi")
            val linkerName = if (isWin) "${spec.clang}.cmd" else spec.clang
            val linker = File(ndkBin, linkerName)
            check(linker.exists()) { "NDK linker not found: ${linker.absolutePath}" }
            val rustFlags = buildString {
                append("-C link-arg=-Wl,--gc-sections -C link-arg=-Wl,--exclude-libs,ALL")
                if (spec.page16k) append(" -C link-arg=-Wl,-z,max-page-size=16384")
            }
            execOperations.exec {
                commandLine(
                    cargoExe, "build",
                    "--manifest-path", manifestPath.get(),
                    "--profile", profile,
                    "--lib",
                    "--target", spec.target,
                )
                environment("CARGO_TARGET_DIR", targetRoot.absolutePath)
                environment("CARGO_TARGET_${spec.envKey}_LINKER", linker.absolutePath)
                environment("CARGO_TARGET_${spec.envKey}_RUSTFLAGS", rustFlags)
            }
            val built = File(targetRoot, "${spec.target}/$profile/librille.so")
            val dest = File(outRoot, "$abi/librille.so")
            dest.parentFile.mkdirs()
            built.copyTo(dest, overwrite = true)
        }
    }

    private data class Triple(val target: String, val clang: String, val envKey: String, val page16k: Boolean)
}

android {
    namespace = "app.rille.dj"
    compileSdk = 36
    ndkVersion = rilleNdkVersion

    defaultConfig {
        applicationId = "app.rille.dj"
        minSdk = 21
        targetSdk = 36
        versionCode = appBuild
        versionName = appVersion
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86") }
    }

    androidResources {
        localeFilters += "es"
        // Demo tracks and sampler sounds are read straight from the APK, which only works if they are stored as they are.
        noCompress += listOf("mp3", "flac")
    }

    signingConfigs {
        if (signing.containsKey("storeFile")) create("release") {
            storeFile = rootProject.file(signing.getProperty("storeFile"))
            storePassword = signing.getProperty("storePassword")
            keyAlias = signing.getProperty("keyAlias")
            keyPassword = signing.getProperty("keyPassword")
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
        debug {
            applicationIdSuffix = ".debug"
            ndk {
                abiFilters.clear()
                abiFilters += listOf("x86_64", "arm64-v8a")
            }
        }
    }

    // Every test lives in /tests, one folder per kind.
    sourceSets {
        named("test") { kotlin.directories += "../tests/unit" }
        named("androidTest") { kotlin.directories += "../tests/device" }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        // Stored as they are: Android 6 and later map them straight from the APK instead of unpacking a copy.
        jniLibs.useLegacyPackaging = false
        resources.excludes += setOf("META-INF/*.version", "META-INF/**/LICENSE.txt", "kotlin/**", "DebugProbesKt.bin", "**/*.kotlin_builtins", "kotlin-tooling-metadata.json")
    }

    lint {
        checkReleaseBuilds = false
        warningsAsErrors = false
    }
}

val rustManifest = rootProject.file("rust/Cargo.toml").absolutePath
val rustTargetDir = rootProject.layout.projectDirectory.dir("build/rust-target").asFile.absolutePath

androidComponents {
    onVariants { variant ->
        val isDebug = variant.buildType == "debug"
        val variantCap = variant.name.replaceFirstChar { it.uppercase() }
        val cargoTask = tasks.register<BuildRustTask>("buildRust$variantCap") {
            manifestPath.set(rustManifest)
            targetDirPath.set(rustTargetDir)
            sdkPath.set(sdkDirPath)
            ndkVersion.set(rilleNdkVersion)
            cargoProfile.set(if (isDebug) "android-dev" else "android")
            abis.set(if (isDebug) listOf("arm64-v8a", "x86_64") else listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86"))
            outputs.upToDateWhen { false }
        }
        variant.sources.jniLibs?.addGeneratedSourceDirectory(cargoTask, BuildRustTask::outputDir)
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        freeCompilerArgs.addAll("-opt-in=androidx.compose.foundation.ExperimentalFoundationApi", "-jvm-default=no-compatibility")
    }
}

ksp {
    arg("room.generateKotlin", "true")
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    implementation(libs.androidx.core)
    implementation(libs.androidx.activity)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)
    implementation(libs.coroutines)
    implementation(libs.profileinstaller)
    testImplementation(libs.junit)
    androidTestImplementation(libs.test.core)
    androidTestImplementation(libs.test.runner)
    androidTestImplementation(libs.test.junit)
}
