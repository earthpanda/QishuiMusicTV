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
        exclusiveContent {
            forRepository { maven { name = "playbackSdkBundled"; url = uri("sdk-maven") } }
            filter { includeGroup("com.ai.media") }
        }
        google()
        mavenCentral()
    }
}

rootProject.name = "QishuiMusicTV"
include(":app", ":app-updater")
