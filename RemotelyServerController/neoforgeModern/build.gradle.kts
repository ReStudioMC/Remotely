plugins {
    java
    id("net.neoforged.moddev")
}

val minecraftVersion = "26.4"
val loaderVersion = "26.4.0.0-beta"

base {
    archivesName.set("remotely-link-neoforge")
}

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(25))
}

sourceSets.main {
    java.srcDirs(rootProject.file("neoforge/src/main/java"), rootProject.file("mojang/src/main/java"),
        rootProject.file("mojang/src/modern/java"), rootProject.file("mojang/src/stdinConsole/java"))
    resources.srcDirs(rootProject.file("neoforge/src/main/resources"), rootProject.file("mojang/src/main/resources"))
}

neoForge {
    version = loaderVersion

    mods {
        register("remotely_server_controller") {
            sourceSet(sourceSets.main.get())
        }
    }
}

dependencies {
    implementation(project(":core"))
    jarJar(project(":core"))
}

tasks.processResources {
    val metadata = mapOf("modVersion" to project.version.toString(), "loaderRange" to "[$loaderVersion,26.4.1)",
        "minecraftVersion" to minecraftVersion)
    inputs.properties(metadata)
    filesMatching("META-INF/neoforge.mods.toml") {
        expand(metadata)
    }
}

tasks.jar {
    archiveVersion.set("${project.version}+$minecraftVersion")
}
