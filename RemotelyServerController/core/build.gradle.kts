import org.gradle.api.attributes.LibraryElements
import org.gradle.api.attributes.Usage

plugins {
    `java-library`
}

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(21))
}

repositories {
    mavenCentral()
    maven("https://packages.jetbrains.team/maven/p/ij/intellij-dependencies")
    maven("https://repo.gradle.org/gradle/libs-releases")
}

val serverLibraries by configurations.creating {
    isCanBeConsumed = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.CLASSES))
    }
}

dependencies {
    compileOnly(project(path = ":bootstrap", configuration = "linkApi"))
    serverLibraries("dev.restudio:rebase:1.0-SNAPSHOT")
    compileOnly(files(serverLibraries))
}

val packager = rootProject.file("../../ReStudio/scripts/packaging")
val packageScript = layout.projectDirectory.file("package_runtime.py")
val bundledRuntime = layout.buildDirectory.file("embedded/runtime.jar")
val packageRuntime by tasks.registering(Exec::class) {
    dependsOn(tasks.compileJava)
    inputs.file(packageScript)
    inputs.file(packager.resolve("controller.py"))
    inputs.files(sourceSets.main.get().output.classesDirs, serverLibraries)
    outputs.file(bundledRuntime)
    notCompatibleWithConfigurationCache("Runtime Packaging Uses The Resolved Dependency Files")
    doFirst {
        val roots = sourceSets.main.get().output.classesDirs.files.filter(File::isDirectory)
        val libraries = serverLibraries.files.filter(File::exists)
        commandLine(listOf("python3", "-B", packageScript.asFile.absolutePath, packager.absolutePath, bundledRuntime.get().asFile.absolutePath) +
                roots.flatMap { listOf("--roots", it.absolutePath) } + libraries.sortedBy(File::getAbsolutePath).map(File::getAbsolutePath))
    }
}

tasks.jar {
    dependsOn(packageRuntime)
    from(bundledRuntime.map { zipTree(it) })
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    archiveBaseName.set("remotely-link-core")
}
