plugins {
    id("net.fabricmc.fabric-loom")
}

val minecraftVersion = providers.gradleProperty("remotely.link.minecraftVersion").orElse("26.4").get()
val loaderVersion = "0.20.1"
val javaVersion = 25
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
    java.srcDirs(rootProject.file("fabric/src/main/java"), rootProject.file("mojang/src/main/java"),
        rootProject.file("mojang/src/modern/java"), rootProject.file("variants/src/main/java"))
    val console = if (minecraftVersion.contains("-snapshot-")) "commandSourceConsole" else "stdinConsole"
    java.srcDir(rootProject.file("mojang/src/$console/java"))
    resources.srcDir(rootProject.file("fabric/src/main/resources"))
}

dependencies {
    minecraft("com.mojang:minecraft:$minecraftVersion")
    implementation("net.fabricmc:fabric-loader:$loaderVersion")
    implementation(project(":bootstrap"))
    include(project(":bootstrap"))
}

tasks.processResources {
    val metadata = mapOf("modVersion" to project.version.toString(), "loaderVersion" to loaderVersion, "minecraftVersion" to loaderMinecraft,
        "javaVersion" to javaVersion.toString())
    inputs.properties(metadata)
    filesMatching("fabric.mod.json") {
        expand(metadata)
    }
}

tasks.jar {
    archiveVersion.set("${project.version}+$minecraftVersion")
}
