plugins {
    id("net.fabricmc.fabric-loom-remap")
}

base {
    archivesName.set("remotely-link-fabric")
}

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(21))
}

loom {
    mixin {
        useLegacyMixinAp.set(false)
    }
}

sourceSets.main {
    java.srcDir(rootProject.file("mojang/src/main/java"))
    java.srcDir(rootProject.file("mojang/src/legacy/java"))
    java.srcDir(rootProject.file("mojang/src/commandSourceConsole/java"))
    java.srcDir(rootProject.file("variants/src/main/java"))
}

dependencies {
    minecraft("com.mojang:minecraft:1.21.10")
    mappings(loom.officialMojangMappings())
    modImplementation("net.fabricmc:fabric-loader:0.18.4")

    implementation(project(":bootstrap"))
    include(project(":bootstrap"))
}

tasks.processResources {
    val metadata = mapOf("modVersion" to project.version.toString(), "loaderVersion" to "0.18.4", "minecraftVersion" to "1.21.10",
        "javaVersion" to "21")
    inputs.properties(metadata)
    filesMatching("fabric.mod.json") {
        expand(metadata)
    }
}
