import java.util.Properties

plugins {
    id("com.android.application")
}

val designProperties = Properties().apply {
    rootProject.file("design-config.properties").inputStream().use { load(it) }
}
val designHeight = designProperties.getProperty("design.height").toInt().also { require(it > 0) }

val playbackSdkDir = rootProject.layout.projectDirectory.dir("../PlaybackSDK").asFile
fun buildPlaybackSdk(variant: String) = tasks.register<Exec>("buildPlaybackSdk$variant") {
    workingDir(playbackSdkDir)
    val args = listOf(":android:assemble$variant", "--no-daemon", "-Pkotlin.compiler.execution.strategy=in-process")
    if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
        commandLine(listOf("cmd", "/c", "gradlew.bat") + args)
    } else {
        commandLine(listOf("./gradlew") + args)
    }
}
val playbackDebug = files(playbackSdkDir.resolve("android/build/outputs/aar/android-debug.aar"))
    .builtBy(buildPlaybackSdk("Debug"))
val playbackRelease = files(playbackSdkDir.resolve("android/build/outputs/aar/android-release.aar"))
    .builtBy(buildPlaybackSdk("Release"))

android {
    namespace = "com.earthpanda.qishuimusictv"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "com.earthpanda.qishuimusictv"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
        buildConfigField("int", "DESIGN_HEIGHT", designHeight.toString())
    }

    buildTypes {
        getByName("debug") {
            isMinifyEnabled = false
            isShrinkResources = false
        }
        getByName("release") {
            isMinifyEnabled = false
            isShrinkResources = false
        }
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("androidx.leanback:leanback:1.2.0")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    implementation("com.github.bumptech.glide:glide:4.16.0")
    debugImplementation(playbackDebug)
    releaseImplementation(playbackRelease)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
