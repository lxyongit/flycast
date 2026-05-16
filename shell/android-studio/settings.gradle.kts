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
project(":lemuroid-touchinput").projectDir = file("/Users/lxyong/Documents/project/retroapp/Lemuroid/lemuroid-touchinput")
include(":retrograde-util")
project(":retrograde-util").projectDir = file("/Users/lxyong/Documents/project/retroapp/Lemuroid/retrograde-util")
