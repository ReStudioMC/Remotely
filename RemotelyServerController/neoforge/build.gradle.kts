plugins {
    java
    id("net.neoforged.moddev")
}

val minecraftVersion = "1.21.10"
val loaderVersion = "21.10.64"

base {
    archivesName.set("remotely-link-neoforge")
}

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(21))
}

sourceSets.main {
    java.srcDir(rootProject.file("mojang/src/main/java"))
    java.srcDir(rootProject.file("mojang/src/legacy/java"))
    java.srcDir(rootProject.file("mojang/src/commandSourceConsole/java"))
    java.srcDir(rootProject.file("variants/src/main/java"))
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
    implementation(project(":bootstrap"))
    jarJar(project(":bootstrap"))
}

tasks.processResources {
    val metadata = mapOf("modVersion" to project.version.toString(), "loaderRange" to "[$loaderVersion,21.11)",
        "minecraftVersion" to minecraftVersion)
    inputs.properties(metadata)
    filesMatching("META-INF/neoforge.mods.toml") {
        expand(metadata)
    }
}
