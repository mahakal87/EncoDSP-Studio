import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.gradle.api.tasks.Exec
import org.gradle.api.tasks.PathSensitivity

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val releaseStoreFile = providers.environmentVariable("ENCODSP_RELEASE_STORE_FILE").orNull
val releaseStorePassword = providers.environmentVariable("ENCODSP_RELEASE_STORE_PASSWORD").orNull
val releaseKeyAlias = providers.environmentVariable("ENCODSP_RELEASE_KEY_ALIAS").orNull
val releaseKeyPassword = providers.environmentVariable("ENCODSP_RELEASE_KEY_PASSWORD").orNull
val releaseSigningValues = listOf(
    releaseStoreFile,
    releaseStorePassword,
    releaseKeyAlias,
    releaseKeyPassword,
)
val hasReleaseSigningValues = releaseSigningValues.any { !it.isNullOrBlank() }
val hasCompleteReleaseSigningValues = releaseSigningValues.all { !it.isNullOrBlank() }
if (hasReleaseSigningValues && !hasCompleteReleaseSigningValues) {
    throw GradleException("Set all ENCODSP_RELEASE_* signing variables or leave them all unset.")
}

android {
    namespace = "com.mahakal87.encodsp"
    compileSdk = 36
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "com.mahakal87.encodsp"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"

        ndk {
            abiFilters += "arm64-v8a"
        }

        externalNativeBuild {
            cmake {
                cppFlags += listOf("-std=c++20", "-O3")
                arguments += "-DANDROID_STL=c++_shared"
            }
        }
    }

    signingConfigs {
        if (hasCompleteReleaseSigningValues) {
            create("environmentRelease") {
                storeFile = file(requireNotNull(releaseStoreFile))
                storePassword = requireNotNull(releaseStorePassword)
                keyAlias = requireNotNull(releaseKeyAlias)
                keyPassword = requireNotNull(releaseKeyPassword)
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName(
                if (hasCompleteReleaseSigningValues) "environmentRelease" else "debug",
            )
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        prefab = true
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    sourceSets.getByName("main").assets.srcDir(
        layout.buildDirectory.dir("generated/ffmpeg-assets"),
    )
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2025.10.00")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("com.google.oboe:oboe:1.11.2")
    implementation("androidx.media3:media3-exoplayer:1.11.2")
    implementation("androidx.media3:media3-session:1.11.2")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    debugImplementation("androidx.compose.ui:ui-tooling")
}

val ffmpegAsset = layout.buildDirectory.file("generated/ffmpeg-assets/ffmpeg")
val ffmpegNdkDirectory = providers.environmentVariable("ANDROID_NDK_HOME")
    .orElse(providers.environmentVariable("ANDROID_NDK_ROOT"))
    .orElse(providers.environmentVariable("ANDROID_SDK_ROOT").map {
        "$it/ndk/${android.ndkVersion}"
    })
    .orElse(providers.environmentVariable("ANDROID_HOME").map {
        "$it/ndk/${android.ndkVersion}"
    })

val buildFfmpegArm64 by tasks.registering(Exec::class) {
    inputs.file("scripts/build_ffmpeg_android.sh")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    outputs.file(ffmpegAsset)
    doFirst {
        val ndkPath = ffmpegNdkDirectory.orNull
            ?: error("Set ANDROID_HOME or ANDROID_NDK_HOME to build FFmpeg 9.1.")
        environment("ANDROID_NDK_HOME", ndkPath)
        commandLine(
            "bash",
            file("scripts/build_ffmpeg_android.sh").absolutePath,
            ndkPath,
            layout.buildDirectory.dir("ffmpeg-9.1").get().asFile.absolutePath,
            ffmpegAsset.get().asFile.absolutePath,
        )
    }
}

tasks.named("preBuild").configure {
    dependsOn(buildFfmpegArm64)
}
