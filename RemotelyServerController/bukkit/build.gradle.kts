import groovy.json.JsonSlurper
import org.gradle.api.attributes.LibraryElements
import org.gradle.api.attributes.Usage
import org.gradle.api.attributes.java.TargetJvmVersion
import java.net.URI
import java.nio.file.Path
import java.util.zip.ZipFile

plugins {
    java
    id("com.gradleup.shadow") version "8.3.11"
}

val sunscreenJar = providers.gradleProperty("remotely.sunscreenJar")

repositories {
    mavenCentral()
    maven("https://hub.spigotmc.org/nexus/repository/snapshots/") {
        content { includeGroup("org.spigotmc") }
    }
}

dependencies {
    implementation(project(":bootstrap"))
    compileOnly("org.spigotmc:spigot-api:1.21-R0.1-SNAPSHOT")
    compileOnly("org.apache.logging.log4j:log4j-core:2.22.1")
}

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(21))
}

tasks.processResources {
    inputs.property("version", project.version)
    filesMatching("plugin.yml") {
        expand("version" to project.version)
    }
}

tasks.jar {
    enabled = false
}

tasks.shadowJar {
    archiveBaseName.set("remotely-link-bukkit")
    archiveClassifier.set("")
    manifest.attributes["paperweight-mappings-namespace"] = "mojang"
    mergeServiceFiles()
}

val sunscreenPack by tasks.registering(Zip::class) {
    group = "distribution"
    archiveFileName.set("sunscreen-pack.zip")
    destinationDirectory.set(layout.buildDirectory.dir("distributions"))
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    inputs.file(layout.projectDirectory.file("src/sunscreenPack/pack.mcmeta"))
    from("src/sunscreenPack")
    doLast {
        ZipFile(archiveFile.get().asFile).use { pack ->
            val effect = "assets/sunscreen/post_effect/remotely_rescreen.json"
            fun required(path: String, owner: String) = requireNotNull(pack.getEntry(path)?.takeIf { it.size > 0 }) {
                "$owner references missing pack asset $path"
            }
            val definition = pack.getInputStream(required(effect, "Sunscreen presentation")).use { JsonSlurper().parse(it) as Map<*, *> }
            val stages = mapOf("vertex_shader" to "vsh", "fragment_shader" to "fsh")
            val include = Regex("""(?m)^[ \t]*#[ \t]*(?:include|moj_import)[ \t]*(?:<remotely:([^>\r\n]+)>|"([^"\r\n]+)")""")
            val comments = Regex("""(?s)/\*.*?\*/|//[^\r\n]*""")
            val guard = Regex("""(?s)^\s*#\s*ifndef\s+(\w+)\s*\n\s*#\s*define\s+\1\s*\n(.*)\n\s*#\s*endif\s*$""")
            val branch = Regex("""^\s*#\s*(if|ifdef|ifndef|elif|else|endif)\b(.*)""")
            val sampler = Regex("""\buniform\s+(?:(?:lowp|mediump|highp)\s+)?[iu]?sampler\w*\s+(\w+)""")
            fun included(path: String, directive: MatchResult): String {
                val shared = directive.groups[1]?.value
                return if (shared != null) "assets/remotely/shaders/include/$shared"
                    else Path.of(path).parent.resolve(directive.groupValues[2]).normalize().toString().replace('\\', '/')
            }
            fun collectSamplers(path: String, seen: MutableSet<String>, names: MutableSet<String>) {
                if (!seen.add(path)) return
                val source = pack.getInputStream(required(path, effect)).bufferedReader().use { comments.replace(it.readText(), " ") }
                val body = guard.matchEntire(source)?.groupValues?.get(2) ?: source
                val active = mutableListOf(true)
                val available = mutableListOf<Boolean>()
                val lines = StringBuilder()
                for (line in body.lineSequence()) {
                    val directive = branch.matchEntire(line)
                    if (directive != null) {
                        val condition = directive.groupValues[2].trim()
                        when (directive.groupValues[1]) {
                            "if", "ifdef", "ifndef" -> {
                                available.add(directive.groupValues[1] == "if" && condition == "0")
                                active.add(active.last() && directive.groupValues[1] == "if" && condition == "1")
                            }
                            "elif", "else" -> {
                                val last = available.lastIndex
                                val otherwise = directive.groupValues[1] == "else"
                                active[active.lastIndex] = active[active.lastIndex - 1] && available[last] && (otherwise || condition == "1")
                                available[last] = available[last] && !otherwise && condition == "0"
                            }
                            "endif" -> {
                                active.removeAt(active.lastIndex)
                                available.removeAt(available.lastIndex)
                            }
                        }
                    } else if (active.last()) {
                        val imported = include.find(line)
                        if (imported == null) lines.appendLine(line)
                        else {
                            val child = included(path, imported)
                            if (child.startsWith("assets/remotely/shaders/")) collectSamplers(child, seen, names)
                        }
                    }
                }
                sampler.findAll(lines).forEach { names.add(it.groupValues[1]) }
            }
            val shaderSamplers = mutableMapOf<String, Set<String>>()
            for ((index, pass) in (definition["passes"] as List<*>).withIndex()) {
                val shader = pass as Map<*, *>
                val inputs = (shader["inputs"] as? List<*>).orEmpty()
                check(inputs.size <= 12) { "$effect pass ${index + 1} exceeds Minecraft's limit of 12 sampler inputs (${inputs.size})" }
                val bound = inputs.map { "${(it as Map<*, *>)["sampler_name"]}Sampler" }.toSet()
                for ((stage, extension) in stages) {
                    val id = shader[stage] as String
                    if (!id.startsWith("remotely:")) continue
                    val path = "assets/remotely/shaders/${id.substringAfter(':')}.$extension"
                    val names = shaderSamplers.getOrPut(path) { buildSet { collectSamplers(path, mutableSetOf(), this) } }
                    val missing = names - bound
                    check(missing.isEmpty()) { "$effect pass ${index + 1} ($id) is missing sampler bindings: ${missing.joinToString()}" }
                }
            }
            for (entry in pack.entries().asSequence()) {
                if (entry.isDirectory || !entry.name.contains("/shaders/") || entry.name.substringAfterLast('.') !in setOf("vsh", "fsh", "glsl")) continue
                val source = pack.getInputStream(entry).bufferedReader().use { it.readText() }
                for (directive in include.findAll(source)) {
                    val path = included(entry.name, directive)
                    if (path.startsWith("assets/remotely/shaders/")) required(path, entry.name)
                }
            }
        }
    }
}

val sunscreenDistribution = tasks.register("sunscreenDistribution") {
    group = "distribution"
    description = "Builds RemotelyLink for Bukkit with the optional Sunscreen presentation and companion resource pack."
    if (!sunscreenJar.isPresent) doLast {
        throw GradleException("Set -Premotely.sunscreenJar to the Sunscreen plugin JAR to build the Sunscreen distribution")
    }
}

sunscreenJar.orNull?.let { path ->
    val api = rootProject.file(path)
    require(api.isFile) { "Sunscreen plugin JAR not found at ${api.absolutePath}" }

    val sunscreen = sourceSets.create("sunscreen") {
        java.srcDir(rootProject.file("../src/sunscreenApi/java"))
        compileClasspath += sourceSets.main.get().output
    }
    configurations.named(sunscreen.compileClasspathConfigurationName) {
        attributes.attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
        attributes.attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 25)
    }
    val sunscreenLibraries = configurations.create("sunscreenLibraries") {
        isCanBeConsumed = false
        attributes {
            attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
            attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.CLASSES))
        }
    }
    repositories {
        maven("https://packages.jetbrains.team/maven/p/ij/intellij-dependencies")
        maven("https://repo.gradle.org/gradle/libs-releases")
        maven("https://repo.papermc.io/repository/maven-public/") {
            content {
                includeGroup("io.papermc.paper")
                includeGroup("net.md-5")
            }
        }
        maven("https://libraries.minecraft.net/") {
            content { includeGroup("com.mojang") }
        }
    }
    dependencies {
        add(sunscreenLibraries.name, "dev.restudio:rebase:1.0-SNAPSHOT")
        add(sunscreen.compileOnlyConfigurationName, project(":bootstrap"))
        add(sunscreen.compileOnlyConfigurationName, files(sunscreenLibraries))
        val paperJar = providers.gradleProperty("remotely.sunscreenPaperJar").orNull
        if (paperJar == null) {
            add(sunscreen.compileOnlyConfigurationName, "io.papermc.paper:paper-api:26.3.build.273-stable")
        } else {
            add(sunscreen.compileOnlyConfigurationName, files(rootProject.file(paperJar)))
            add(sunscreen.compileOnlyConfigurationName, "net.kyori:adventure-api:5.2.0")
            add(sunscreen.compileOnlyConfigurationName, "net.md-5:bungeecord-chat:1.21-R0.2-deprecated+build.21")
        }
        add(sunscreen.compileOnlyConfigurationName, files(api))
    }
    val packager = rootProject.file("../../ReStudio/scripts/packaging")
    val packageScript = rootProject.file("core/package_runtime.py")
    val bundledLibraries = layout.buildDirectory.file("sunscreen/libraries.jar")
    val libraryRoots = listOf("restudio.rebase.platform.jvm.JvmHttpTransport", "restudio.rescreen.util.JsonTreeParser")
    val packageLibraries = tasks.register<Exec>("packageSunscreenLibraries") {
        inputs.file(packageScript)
        inputs.file(packager.resolve("controller.py"))
        inputs.files(sunscreenLibraries)
        inputs.property("libraryRoots", libraryRoots)
        outputs.file(bundledLibraries)
        notCompatibleWithConfigurationCache("Sunscreen Packaging Uses The Resolved Dependency Files")
        doFirst {
            commandLine(listOf("python3", "-B", packageScript.absolutePath, packager.absolutePath, bundledLibraries.get().asFile.absolutePath) +
                    libraryRoots.flatMap { listOf("--class", it) } + sunscreenLibraries.files.filter(File::exists).sortedBy(File::getAbsolutePath).map(File::getAbsolutePath))
        }
    }
    tasks.named<JavaCompile>(sunscreen.compileJavaTaskName) {
        javaCompiler.set(javaToolchains.compilerFor {
            languageVersion.set(JavaLanguageVersion.of(25))
        })
        options.release.set(21)
    }
    val packUrl = providers.gradleProperty("remotely.sunscreenPackUrl")
    val packUrlFile = layout.buildDirectory.file("sunscreen/pack-url/remotely/sunscreen-pack.url")
    val writePackUrl = tasks.register("writeSunscreenPackUrl") {
        inputs.property("packUrl", packUrl.orElse(""))
        outputs.file(packUrlFile)
        doLast {
            val file = packUrlFile.get().asFile
            val url = packUrl.orNull
            if (url == null) file.delete() else {
                val uri = URI(url)
                require(uri.scheme in setOf("https", "http") && !uri.host.isNullOrBlank() && uri.userInfo == null && uri.fragment == null) {
                    "remotely.sunscreenPackUrl must be an HTTP(S) URL"
                }
                file.parentFile.mkdirs()
                file.writeText(url + "\n")
            }
        }
    }
    val addonClasses = "redxax/oxy/remotely/servercontroller/addon/**"
    val sunscreenAddon = tasks.register<Zip>("sunscreenAddon") {
        archiveFileName.set("sunscreen-addon.zip")
        destinationDirectory.set(layout.buildDirectory.dir("sunscreen"))
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
        from(sunscreen.output.classesDirs) { include(addonClasses) }
    }
    tasks.shadowJar {
        dependsOn(gradle.includedBuild("Remotely").task(":packageSunscreen"), writePackUrl, packageLibraries)
        from(sunscreen.output) { exclude(addonClasses) }
        from(bundledLibraries.map { zipTree(it) })
        into("remotely") {
            from(rootProject.file("../build/sunscreen/sunscreen-app.zip"))
            from(sunscreenPack.flatMap { it.archiveFile })
            from(sunscreenAddon.flatMap { it.archiveFile })
            if (packUrl.isPresent) from(packUrlFile)
        }
        doLast {
            ZipFile(archiveFile.get().asFile).use { plugin ->
                for (resource in listOf("sunscreen-app.zip", "sunscreen-pack.zip", "sunscreen-addon.zip")) {
                    check(plugin.getEntry("remotely/$resource") != null) { "Bukkit distribution is missing $resource" }
                }
                check(plugin.getEntry("redxax/oxy/remotely/servercontroller/addon/RemotelyAddon.class") == null) {
                    "Sunscreen addon entry point leaked onto the Bukkit classpath"
                }
                check(plugin.getEntry("redxax/oxy/remotely/sunscreen/SunscreenApplication.class") == null) {
                    "Player presentation classes leaked onto the Bukkit classpath"
                }
            }
        }
    }
    sunscreenDistribution.configure {
        dependsOn(tasks.shadowJar)
    }
}
