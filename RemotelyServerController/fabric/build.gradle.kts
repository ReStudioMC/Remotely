plugins {
    id("net.fabricmc.fabric-loom-remap") version "1.17.12"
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
    val modVersion = project.version.toString()
    inputs.property("modVersion", modVersion)
    filesMatching("fabric.mod.json") {
        expand("modVersion" to modVersion)
    }
}
