pluginManagement {
    repositories {
        maven("https://maven.fabricmc.net/")
        maven("https://maven.neoforged.net/releases")
        gradlePluginPortal()
        mavenCentral()
    }
    plugins {
        id("net.fabricmc.fabric-loom") version "1.19.7"
        id("net.fabricmc.fabric-loom-remap") version "1.19.7"
        id("net.neoforged.moddev") version "2.0.148"
    }
}

rootProject.name = "RemotelyLink"

include(":bootstrap", ":core", ":bukkit", ":fabric", ":fabricModern", ":neoforge", ":neoforgeModern")

apply(from = file("../../Rebase/gradle/restudio-workspace.settings.gradle"))

includeBuild("../../Rebase") {
    dependencySubstitution {
        substitute(module("dev.restudio:rebase")).using(project(":"))
    }
}

if (providers.gradleProperty("remotely.sunscreenJar").isPresent) {
    includeBuild("..")
}
