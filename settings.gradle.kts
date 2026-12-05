pluginManagement {
    repositories {
        maven("https://maven.fabricmc.net/") {
            name = "Fabric"
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

rootProject.name = "litmus-mods"

include(
    "litmus-server:core",
    "litmus-server:fabric"
)
