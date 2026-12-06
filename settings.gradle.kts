pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io")
    }
}

rootProject.name = "Randroid"
include(":app")
val r2pipeBuild = file("vendor/radare2-r2pipe/kotlin")
check(r2pipeBuild.resolve("settings.gradle.kts").isFile) {
    "Kotlin r2pipe is missing. Run git submodule update --init --recursive -- vendor/radare2-r2pipe"
}
includeBuild(r2pipeBuild) { name = "r2pipe-kotlin" }
include(":terminal-emulator")
include(":terminal-view")