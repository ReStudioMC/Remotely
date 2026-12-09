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
    resources.srcDir(rootProject.file("mojang/src/main/resources"))
}

dependencies {
    minecraft("com.mojang:minecraft:1.21.10")
    mappings(loom.officialMojangMappings())
    modImplementation("net.fabricmc:fabric-loader:0.18.4")

    listOf("fabric-api-base:1.0.0+14b92d896f", "fabric-lifecycle-events-v1:2.6.9+33df5e6e6f").forEach { module ->
        val dependency = "net.fabricmc.fabric-api:$module"
        modImplementation(dependency)
        include(dependency)
    }

    implementation(project(":core"))
    include(project(":core"))
}

tasks.processResources {
    val metadata = mapOf("modVersion" to project.version.toString(), "loaderVersion" to "0.18.4", "minecraftVersion" to "1.21.10",
        "javaVersion" to "21", "lifecycleVersion" to "2.6.9")
    inputs.properties(metadata)
    filesMatching("fabric.mod.json") {
        expand(metadata)
    }
}
