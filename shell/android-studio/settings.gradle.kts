pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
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
    }
    versionCatalogs {
        create("deps") {
            from(files("gradle/deps.versions.toml"))
        }
    }
}

rootProject.name = "Flycast"
include(":flycast")
include(":lemuroid-touchinput")
project(":lemuroid-touchinput").apply {
    projectDir = file("/Users/lxyong/Documents/project/retroapp/Lemuroid/lemuroid-touchinput")
    // Keep RetroApp's AGP 8 build script intact; use Flycast's AGP 9 configuration.
    buildFileName = rootDir.resolve("gradle/lemuroid-touchinput.gradle.kts").relativeTo(projectDir).path
}
include(":retrograde-util")
project(":retrograde-util").apply {
    projectDir = file("/Users/lxyong/Documents/project/retroapp/Lemuroid/retrograde-util")
    // Keep RetroApp's AGP 8 build script intact; use Flycast's AGP 9 configuration.
    buildFileName = rootDir.resolve("gradle/retrograde-util.gradle.kts").relativeTo(projectDir).path
}
