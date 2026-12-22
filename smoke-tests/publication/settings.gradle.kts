pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories {
        exclusiveContent {
            forRepository {
                if (providers.gradleProperty("jitpack").isPresent) maven("https://jitpack.io")
                else mavenLocal()
            }
            filter { includeGroup("com.github.dave08.kacheable") }
        }
        mavenCentral()
    }
    versionCatalogs {
        create("libs") { from(files("../../gradle/libs.versions.toml")) }
    }
}

rootProject.name = "kacheable-publication-smoke"
include(":telemetry")
