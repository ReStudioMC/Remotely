pluginManagement {
    repositories {
        maven("https://maven.fabricmc.net/")
        maven("https://maven.neoforged.net/releases")
        gradlePluginPortal()
        mavenCentral()
    }
}

rootProject.name = "RemotelyLink"

include(":core", ":bukkit", ":fabric", ":neoforge")

apply(from = file("../../Rebase/gradle/restudio-workspace.settings.gradle"))

includeBuild("../../Rebase") {
    dependencySubstitution {
        substitute(module("dev.restudio:rebase")).using(project(":"))
    }
}

if (providers.gradleProperty("remotely.sunscreenJar").isPresent) {
    includeBuild("..")
}
