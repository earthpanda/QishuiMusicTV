import java.util.Properties

plugins {
    id("com.android.application")
}

val designProperties = Properties().apply {
    rootProject.file("design-config.properties").inputStream().use { load(it) }
}
val designHeight = designProperties.getProperty("design.height").toInt().also { require(it > 0) }

val signingPropertiesFile = gradle.gradleUserHomeDir.resolve("qishui-music-tv-signing.properties")
val localSigningProperties = signingPropertiesFile.takeIf { it.isFile }?.let { propertiesFile ->
    Properties().apply { propertiesFile.inputStream().use { load(it) } }
}

val playbackSdkDir = rootProject.layout.projectDirectory.dir("../PlaybackSDK").asFile
fun buildPlaybackSdk(variant: String) = tasks.register<Exec>("buildPlaybackSdk$variant") {
    workingDir(playbackSdkDir)
    inputs.files(fileTree(playbackSdkDir) {
        include("android/src/**", "android/*.gradle*", "android/consumer-rules.pro")
        include("*.gradle*", "gradle.properties", "local.properties", "gradlew*", "gradle/**", "upstream.lock.json")
        include("third_party/**", "tools/**", ".upstream/android/**", ".upstream/java/**", ".upstream/assets/**")
        exclude("**/build/**", "**/.gradle/**", "**/.git/**")
    })
    inputs.property("javaHome", System.getProperty("java.home"))
    inputs.property("androidHome", System.getenv("ANDROID_HOME") ?: "")
    val userGradleProperties = File(System.getenv("GRADLE_USER_HOME") ?: "${System.getProperty("user.home")}/.gradle", "gradle.properties")
    if (userGradleProperties.exists()) inputs.file(userGradleProperties)
    val sdkProperties = Properties().apply {
        listOf(playbackSdkDir.resolve("gradle.properties"), userGradleProperties).filter { it.isFile }.forEach { file ->
            file.inputStream().use { load(it) }
        }
    }
    val projectEnvironment = System.getenv().filterKeys { it.startsWith("ORG_GRADLE_PROJECT_") }
    inputs.properties(projectEnvironment)
    // A custom GStreamer tree may be outside the SDK directory; let the SDK inspect it each time.
    outputs.upToDateWhen {
        sdkProperties.getProperty("gstreamerAndroidRoot") == null &&
            projectEnvironment["ORG_GRADLE_PROJECT_gstreamerAndroidRoot"] == null
    }
    outputs.file(playbackSdkDir.resolve("android/build/outputs/aar/android-${variant.lowercase()}.aar"))
    val args = listOf(":android:assemble$variant", "--no-daemon", "--max-workers=2", "-Pkotlin.compiler.execution.strategy=in-process")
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

    val localSigning = localSigningProperties?.let { properties ->
        fun requiredProperty(name: String): String =
            requireNotNull(properties.getProperty(name)?.takeIf { it.isNotBlank() }) { "Missing signing property: $name" }

        signingConfigs.create("local") {
            storeFile = signingPropertiesFile.parentFile.resolve(requiredProperty("storeFile"))
            storePassword = requiredProperty("storePassword")
            keyAlias = requiredProperty("keyAlias")
            keyPassword = requiredProperty("keyPassword")
        }
    }

    buildTypes {
        getByName("debug") {
            if (localSigning != null) signingConfig = localSigning
            isMinifyEnabled = false
            isShrinkResources = false
        }
        getByName("release") {
            signingConfig = localSigning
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
    implementation(project(":app-updater"))
    implementation("androidx.leanback:leanback:1.2.0")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    implementation("com.google.zxing:core:3.5.3")
    testImplementation("junit:junit:4.13.2")
    implementation("com.github.bumptech.glide:glide:4.16.0")
    debugImplementation(playbackDebug)
    releaseImplementation(playbackRelease)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
