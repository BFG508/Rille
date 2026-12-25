import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

val signing = Properties().apply {
    val file = rootProject.file("secrets/keystore.properties")
    if (file.exists()) file.inputStream().use(::load)
}

/** The VERSION file is the only place the number is written; 1.2.3 becomes build 10203. */
val appVersion = providers.fileContents(rootProject.layout.projectDirectory.file("VERSION")).asText.get().trim()
val appBuild = appVersion.split('.').map(String::toInt).let { (major, minor, patch) -> major * 10_000 + minor * 100 + patch }

android {
    namespace = "app.rille.dj"
    compileSdk = 36
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "app.rille.dj"
        minSdk = 21
        targetSdk = 36
        versionCode = appBuild
        versionName = appVersion
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86") }
        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=c++_shared", "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON")
                targets += "rille"
            }
        }
    }

    androidResources { localeFilters += "es" }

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

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.6"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        prefab = true
        buildConfig = true
    }

    packaging {
        // Stored as they are: Android 6 and later map them straight from the APK instead of unpacking a copy.
        jniLibs.useLegacyPackaging = false
        resources.excludes += setOf("META-INF/*.version", "META-INF/**/LICENSE.txt", "kotlin/**", "DebugProbesKt.bin", "**/*.kotlin_builtins", "kotlin-tooling-metadata.json")
    }

    // Demo tracks and sampler sounds are read straight from the APK, which only works if they are stored as they are.
    androidResources { noCompress += listOf("mp3", "flac") }

    lint {
        checkReleaseBuilds = false
        warningsAsErrors = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        freeCompilerArgs.addAll("-opt-in=androidx.compose.foundation.ExperimentalFoundationApi", "-jvm-default=no-compatibility")
    }
}

ksp { arg("room.generateKotlin", "true") }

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
    implementation(libs.oboe)
    testImplementation(libs.junit)
    androidTestImplementation(libs.test.core)
    androidTestImplementation(libs.test.runner)
    androidTestImplementation(libs.test.junit)
}
