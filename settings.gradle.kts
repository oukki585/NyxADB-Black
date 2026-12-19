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
        // JitPack нужен для libadb-android, sun-security-android и библиотеки терминала Termux
        maven("https://jitpack.io")
    }
}
rootProject.name = "NyxADB"
include(":app")
