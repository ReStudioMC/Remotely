pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
    plugins {
        id("com.android.application") version "8.13.2"
        id("com.android.library") version "8.13.2"
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "RemotelyAndroid"
fun androidProject(name: String, property: String, fallback: String) {
    val directory = file(providers.gradleProperty(property).getOrElse(fallback)).canonicalFile
    require(directory.resolve("build.gradle.kts").isFile && directory.resolve("src/main/java").isDirectory) {
        "Android Project Is Missing: $directory"
    }
    include(":$name")
    project(":$name").projectDir = directory
}
androidProject("rescreen", "restudio.rescreenAndroid", "../../ReScreen/android")
androidProject("rebase", "restudio.rebaseAndroid", "../../Rebase/android")
includeBuild(file(providers.gradleProperty("restudio.rertcDir").getOrElse("../../ReRTC")).resolve("android"))
