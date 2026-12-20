import org.gradle.api.attributes.LibraryElements
import org.gradle.api.attributes.Usage
import java.security.MessageDigest
import java.util.HexFormat

plugins {
    `java-library`
}

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(21))
}

repositories {
    mavenCentral()
}

val linkApi by configurations.creating {
    isCanBeResolved = false
    outgoing.artifact(tasks.compileJava.flatMap { it.destinationDirectory }) {
        builtBy(tasks.compileJava)
        type = LibraryElements.CLASSES
    }
}

val bootstrapLibraries by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.CLASSES))
    }
}

val linkRuntime by configurations.creating {
    isCanBeConsumed = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
    }
}

dependencies {
    bootstrapLibraries("dev.restudio:rebase:1.0-SNAPSHOT")
    compileOnly(files(bootstrapLibraries))
    compileOnly("com.google.code.gson:gson:2.10.1")
    linkRuntime(project(":core"))
}

val packager = rootProject.file("../../ReStudio/scripts/packaging")
val packageScript = rootProject.file("core/package_runtime.py")
val bundledLibraries = layout.buildDirectory.file("embedded/bootstrap-libraries.jar")
val libraryRoots = listOf("restudio.rebase.controller.ControllerPatch", "restudio.rebase.util.VerifiedDelta", "restudio.rebase.restudio.ReStudioEnvironment",
    "restudio.rebase.resource.provider.ResourceCompatibilityTokens")
val packageLibraries by tasks.registering(Exec::class) {
    inputs.file(packageScript)
    inputs.file(packager.resolve("controller.py"))
    inputs.files(bootstrapLibraries)
    inputs.property("libraryRoots", libraryRoots)
    outputs.file(bundledLibraries)
    notCompatibleWithConfigurationCache("Bootstrap Packaging Uses The Resolved Dependency Files")
    doFirst {
        commandLine(listOf("python3", "-B", packageScript.absolutePath, packager.absolutePath, bundledLibraries.get().asFile.absolutePath) +
                libraryRoots.flatMap { listOf("--class", it) } + bootstrapLibraries.files.filter(File::exists).sortedBy(File::getAbsolutePath).map(File::getAbsolutePath))
    }
}

val runtimeDigest = layout.buildDirectory.file("embedded/link-runtime.sha256")
val digestRuntime by tasks.registering {
    inputs.files(linkRuntime)
    outputs.file(runtimeDigest)
    doLast {
        val digest = MessageDigest.getInstance("SHA-256")
        linkRuntime.singleFile.inputStream().use { source ->
            val buffer = ByteArray(64 * 1024)
            var count = source.read(buffer)
            while (count != -1) {
                digest.update(buffer, 0, count)
                count = source.read(buffer)
            }
        }
        runtimeDigest.get().asFile.apply {
            parentFile.mkdirs()
            writeText(HexFormat.of().formatHex(digest.digest()) + "\n")
        }
    }
}

tasks.processResources {
    dependsOn(digestRuntime)
    into("remotely") {
        from(linkRuntime) { rename { "link-runtime.jar" } }
        from(runtimeDigest)
    }
}

tasks.jar {
    dependsOn(packageLibraries)
    from(bundledLibraries.map { zipTree(it) })
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    archiveBaseName.set("remotely-link-bootstrap")
}
