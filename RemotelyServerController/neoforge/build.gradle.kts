plugins {
    java
    id("net.neoforged.moddev") version "2.0.148"
}

base {
    archivesName.set("remotely-link-neoforge")
}

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(21))
}

sourceSets.main {
    java.srcDir(rootProject.file("mojang/src/main/java"))
    resources.srcDir(rootProject.file("mojang/src/main/resources"))
}

neoForge {
    version = "21.10.64"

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
    val modVersion = project.version.toString()
    inputs.property("modVersion", modVersion)
    filesMatching("META-INF/neoforge.mods.toml") {
        expand("modVersion" to modVersion)
    }
}
