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
        // usb-serial-for-android 通过 JitPack 发布
        maven { url = uri("https://jitpack.io") }
    }
}
rootProject.name = "ai-passport-flasher-android"
include(":app")
