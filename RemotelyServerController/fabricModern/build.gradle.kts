plugins {
    id("net.fabricmc.fabric-loom")
}

val minecraftVersion = providers.gradleProperty("remotely.link.minecraftVersion").orElse("26.4").get()
val loaderVersion = "0.20.1"
val javaVersion = 25
val apiVersions = mapOf(
    "26.4-snapshot-1" to "0.161.1", "26.4-snapshot-2" to "0.162.1", "26.4-snapshot-3" to "0.162.2",
    "26.4-snapshot-4" to "0.164.0", "26.4-snapshot-5" to "0.165.0", "26.4-snapshot-6" to "0.165.2",
    "26.4-snapshot-7" to "0.166.0", "26.4-snapshot-8" to "0.166.2", "26.4-snapshot-9" to "0.166.2",
    "26.4-snapshot-10" to "0.167.0", "26.4-pre-1" to "0.167.1", "26.4-pre-2" to "0.168.0", "26.4-pre-3" to "0.168.1",
    "26.4-rc-1" to "0.169.2", "26.4-rc-2" to "0.169.2", "26.4" to "0.169.2"
)
val defaultApiVersion = apiVersions[minecraftVersion] ?: error("Unsupported RemotelyLink Minecraft target $minecraftVersion")
val apiVersion = providers.gradleProperty("remotely.link.fabricApiVersion").orElse("$defaultApiVersion+26.4").get()
val loaderMinecraft = Regex("-(snapshot|pre|rc)-(\\d+)$").replace(minecraftVersion) {
    val channel = if (it.groupValues[1] == "snapshot") "alpha" else it.groupValues[1]
    "-$channel.${it.groupValues[2]}"
}

base {
    archivesName.set("remotely-link-fabric")
}

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(javaVersion))
}

loom {
    serverOnlyMinecraftJar()
}

sourceSets.main {
    java.srcDirs(rootProject.file("fabric/src/main/java"), rootProject.file("mojang/src/main/java"), rootProject.file("mojang/src/modern/java"))
    val console = if (minecraftVersion.contains("-snapshot-")) "commandSourceConsole" else "stdinConsole"
    java.srcDir(rootProject.file("mojang/src/$console/java"))
    resources.srcDirs(rootProject.file("fabric/src/main/resources"), rootProject.file("mojang/src/main/resources"))
}

val baseApi = fabricApi.module("fabric-api-base", apiVersion)
val lifecycleApi = fabricApi.module("fabric-lifecycle-events-v1", apiVersion)

dependencies {
    minecraft("com.mojang:minecraft:$minecraftVersion")
    implementation("net.fabricmc:fabric-loader:$loaderVersion")
    for (module in listOf(baseApi, lifecycleApi)) {
        implementation(module)
        include(module)
    }
    implementation(project(":core"))
    include(project(":core"))
}

tasks.processResources {
    val metadata = mapOf("modVersion" to project.version.toString(), "loaderVersion" to loaderVersion, "minecraftVersion" to loaderMinecraft,
        "javaVersion" to javaVersion.toString(), "lifecycleVersion" to requireNotNull(lifecycleApi.version).substringBefore('+'))
    inputs.properties(metadata)
    filesMatching("fabric.mod.json") {
        expand(metadata)
    }
}

tasks.jar {
    archiveVersion.set("${project.version}+$minecraftVersion")
}
