import groovy.json.JsonSlurper
import org.gradle.api.attributes.LibraryElements
import org.gradle.api.attributes.Usage
import org.gradle.api.attributes.Category
import org.gradle.api.tasks.Sync
import org.gradle.api.tasks.compile.JavaCompile
import org.teavm.gradle.api.JSModuleType
import org.teavm.gradle.api.SourceFilePolicy
import org.teavm.gradle.tasks.GenerateJavaScriptTask

import java.io.File
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.function.BiFunction
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.time.LocalDate
import java.time.ZoneOffset

private data class BrowserClassConstant(val nameIndex: Int)

private val browserAtomicReference = Regex("java/util/concurrent/atomic/Atomic(?:Boolean|Integer)(?![A-Za-z0-9_$])")
private val browserFileReference = Regex("java/io/File(?!NotFoundException(?![A-Za-z0-9_$]))")

private fun hasBrowserSymbol(symbols: String, symbol: String): Boolean =
    if (symbol == "java/io/File") browserFileReference.containsMatchIn(symbols) else symbols.contains(symbol)

private data class BrowserNameAndTypeConstant(val nameIndex: Int, val descriptorIndex: Int)

private data class BrowserMethodConstant(val classIndex: Int, val nameAndTypeIndex: Int)

private fun hasBrowserMethodReference(bytes: ByteArray, owner: String, names: Set<String>): Boolean {
    fun u1(index: Int): Int = bytes[index].toInt() and 0xFF
    fun u2(index: Int): Int = (u1(index) shl 8) or u1(index + 1)

    if (bytes.size < 10 || u1(0) != 0xCA || u1(1) != 0xFE || u1(2) != 0xBA || u1(3) != 0xBE) return false
    val constants = arrayOfNulls<Any>(u2(8))
    var offset = 10
    var index = 1
    while (index < constants.size) {
        when (u1(offset++)) {
            1 -> {
                val length = u2(offset)
                offset += 2
                constants[index] = String(bytes, offset, length, Charsets.UTF_8)
                offset += length
            }
            3, 4 -> offset += 4
            5, 6 -> {
                offset += 8
                index++
            }
            7 -> {
                constants[index] = BrowserClassConstant(u2(offset))
                offset += 2
            }
            8, 16, 19, 20 -> offset += 2
            9 -> offset += 4
            10, 11 -> {
                constants[index] = BrowserMethodConstant(u2(offset), u2(offset + 2))
                offset += 4
            }
            12 -> {
                constants[index] = BrowserNameAndTypeConstant(u2(offset), u2(offset + 2))
                offset += 4
            }
            15 -> offset += 3
            17, 18 -> offset += 4
            else -> error("Unsupported browser class constant pool tag: ${u1(offset - 1)}")
        }
        index++
    }
    return constants.filterIsInstance<BrowserMethodConstant>().any { method ->
        val classConstant = constants.getOrNull(method.classIndex) as? BrowserClassConstant ?: return@any false
        val nameAndType = constants.getOrNull(method.nameAndTypeIndex) as? BrowserNameAndTypeConstant ?: return@any false
        val methodOwner = constants.getOrNull(classConstant.nameIndex) as? String ?: return@any false
        val methodName = constants.getOrNull(nameAndType.nameIndex) as? String ?: return@any false
        methodOwner == owner && methodName in names
    }
}

private fun isBrowserGsonShim(className: String): Boolean =
    className.startsWith("com/google/gson/") || className == "com/google/gson"

private fun browserMetadataEdges(bytes: ByteArray): Set<String> {
    val edges = linkedSetOf<String>()
    if (hasBrowserMethodReference(bytes, "java/lang/Object", setOf("getClass"))) {
        edges += "java/lang/Object.getClass"
    }
    if (hasBrowserMethodReference(bytes, "java/lang/Class", setOf(
            "forName", "getSimpleName", "getName", "getCanonicalName", "getTypeName", "getDeclaringClass", "getEnumConstants",
            "getComponentType", "getSuperclass", "getInterfaces", "getMethods", "getMethod", "getFields",
            "getField", "getConstructors", "getConstructor", "getDeclaredConstructors", "getDeclaredConstructor",
            "getDeclaredMethods", "getDeclaredMethod", "getDeclaredFields", "getDeclaredField", "newInstance", "cast",
            "isEnum", "isInstance", "isAssignableFrom", "asSubclass", "getModifiers", "getPackage", "getPackageName"))) {
        edges += "java/lang/Class metadata/reflection"
    }
    return edges
}

plugins {
    java
    application
    id("org.teavm") version "0.15.0"
}

group = "dev.restudio"
version = rootProject.version
val useReStudioSourceDependencies = rootProject.extra["reStudioSourceDependencies"] as Boolean

repositories {
    mavenLocal {
        content {
            includeGroup("dev.restudio")
            includeGroup("restudio.resync")
        }
    }
    mavenCentral()
}

dependencies {
    implementation("io.github.canary-prism:querz-nbt:6.2.1")
    compileOnly("org.teavm:teavm-core:0.15.0")
    implementation("org.teavm:teavm-jso:0.15.0")
    implementation("org.teavm:teavm-jso-apis:0.15.0")
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
    teavm(teavm.libs.jso)
    teavm(teavm.libs.jsoApis)
}

val browserLibraries by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
    attributes {
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage::class.java, "restudio-browser"))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
    }
}

dependencies {
    add(browserLibraries.name, project(":"))
    add(browserLibraries.name, "dev.restudio:rescreen:1.0")
    add(browserLibraries.name, "dev.restudio:rebase:1.0-SNAPSHOT")
    add(browserLibraries.name, "restudio.resync:ReSyncCore:1.3.0")
    implementation(files(browserLibraries))
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

application {
    mainClass.set("redxax.oxy.remotely.web.RemotelyBrowserMain")
}

extra["iconAtlasIconsDirectory"] = file("../../ReScreen/src/main/resources/assets/restudio/textures/icons")
extra["iconAtlasOutputDirectory"] = layout.buildDirectory.dir("generated/icon-atlas").get().asFile
extra["iconAtlasCatalogSource"] = file("../../ReScreen/src/main/java/restudio/rescreen/util/IconCatalog.java")
extra["iconAtlasSourceRoots"] = listOf(
    file("src/main/java"),
    file("../../ReScreen/src/main/java")
)
apply(from = file("../../ReScreen/gradle/icon-atlas.gradle.kts"))

val canonicalBrowserClasses = linkedSetOf(
    "redxax.oxy.remotely.ui.server.ServerManagerScreen",
    "redxax.oxy.remotely.ui.server.ServerDetailsScreen",
    "redxax.oxy.remotely.ui.server.NetworkOverviewScreen",
    "redxax.oxy.remotely.network.NetworkRuntimeMonitor",
    "redxax.oxy.remotely.network.ReSyncNetworkFrameTransport",
    "redxax.oxy.remotely.ui.server.ServerTerminal",
    "redxax.oxy.remotely.ui.server.ServerConfigurationScreen",
    "redxax.oxy.remotely.flow.ui.FlowEditorScreen",
    "redxax.oxy.remotely.flow.ui.GraphEditorScreen",
    "redxax.oxy.remotely.flow.ui.studio.StudioScreen",
    "redxax.oxy.remotely.flow.ui.marketplace.ReSyncMarketplaceScreen",
    "redxax.oxy.remotely.worldgen.ui.WorldGenEditorScreen",
    "restudio.rebase.developer.search.LogStartSearch",
    "restudio.rebase.developer.search.BackupStartSearch",
    "restudio.rebase.resource.marketplace.ResourceStartSearch",
    "restudio.rebase.ui.screens.explorer.FileExplorerScreen",
    "restudio.rebase.ui.screens.editor.FileEditorScreen",
    "restudio.rebase.ui.widgets.TerminalWidget",
    "restudio.rebase.ui.screens.resources.ResourceBrowserScreen",
    "restudio.rebase.ui.screens.resources.ResourceOverviewScreen",
    "restudio.rebase.ui.screens.resources.ResourceOverviewFrame",
    "restudio.rebase.ui.screens.marketplace.MarketplaceBrowserScreen",
    "restudio.rebase.ui.screens.marketplace.MarketplaceDetailsScreen",
    "restudio.rebase.ui.screens.marketplace.MarketplacePublishScreen",
    "restudio.rebase.ui.screens.marketplace.MarketplaceVersionPublishPopup",
    "restudio.rebase.ui.screens.marketplace.MarketplaceReviewScreen",
    "restudio.rebase.ui.worldmap.WorldMapScreen",
    "restudio.rescreen.ui.desktop.MathStartEntries",
    "restudio.rescreen.ui.desktop.DesktopCalculator",
    "restudio.rescreen.ui.settings.SettingsScreen",
    "restudio.rebase.ui.screens.auth.ReStudioLoginScreen",
    "restudio.rebase.ui.screens.auth.ReStudioProfileSetupPopup",
    "restudio.rebase.ui.screens.notification.InboxScreen",
    "restudio.rebase.ui.screens.feedback.FeedbackBrowserScreen",
    "restudio.rebase.ui.screens.feedback.FeedbackDetailsScreen",
    "restudio.rebase.ui.screens.feedback.CreateFeedbackPopup"
)

val verifyBrowserGraph by tasks.registering {
    dependsOn(tasks.named("classes"))
    doLast {
        val forbiddenDependencies = listOf("jediterm", "pty4j", "gradle-tooling", "lwjgl", "jna", "sshj", "java-websocket")
        val forbiddenSymbols = listOf(
            "java/awt/",
            "javax/sound/",
            "java/net/http/",
            "java/nio/file/",
            "java/io/File",
            "java/io/RandomAccessFile",
            "java/lang/Process",
            "java/util/concurrent/",
            "java/util/Timer",
            "java/lang/foreign/",
            "java/lang/reflect/",
            "java/util/ServiceLoader",
            "sun/misc/Unsafe",
            "platform/jvm/",
            "/platform/desktop/",
            "org/lwjgl/",
            "com/sun/jna/",
            "com/pty4j/",
            "com/jediterm/",
            "org/gradle/",
            "net/schmizz/sshj/"
        )
        val classpath = configurations.runtimeClasspath.get().files
        val leakedDependencies = classpath.filter { file -> forbiddenDependencies.any { file.name.lowercase().contains(it) } }
        require(leakedDependencies.isEmpty()) { "Browser Classpath Contains Desktop Dependencies: ${leakedDependencies.joinToString { it.name }}" }
        val browserArtifacts = classpath.filter { it.name.endsWith("-browser.jar") }
        require(browserArtifacts.size == 4) { "Browser Classpath Must Contain Only The Remotely, ReScreen, Rebase, And ReSync Core Browser Variants" }
        val requiredClasses = setOf(
            *canonicalBrowserClasses.map { it.replace('.', '/') }.toTypedArray(),
            "redxax/oxy/remotely/ui/server/ServerManagerScreen",
            "redxax/oxy/remotely/ui/server/ServerDetailsScreen",
            "redxax/oxy/remotely/ui/server/ServerTerminal",
            "redxax/oxy/remotely/data/flow/FlowManager",
            "redxax/oxy/remotely/flow/ui/GraphEditorScreen",
            "redxax/oxy/remotely/flow/ui/studio/StudioScreen",
            "redxax/oxy/remotely/flow/ui/marketplace/ReSyncMarketplaceScreen",
            "redxax/oxy/remotely/packcontent/NexoGlyphLoader",
            "redxax/oxy/remotely/packcontent/NexoGlyphPreviewAccess",
            "redxax/oxy/remotely/worldgen/WorldGenManager",
            "restudio/rebase/ui/screens/explorer/FileExplorerScreen",
            "restudio/rebase/ui/screens/editor/FileEditorScreen",
            "restudio/rebase/ui/widgets/TerminalWidget",
            "restudio/rebase/ui/worldmap/WorldMapScreen",
            "restudio/rebase/backend/DeveloperCapabilityProvider",
            "restudio/rebase/restudio/marketplace/MarketplaceDetailsProvider",
            "restudio/rebase/ui/screens/marketplace/MarketplaceDetailsScreen",
            "restudio/rebase/ui/screens/marketplace/MarketplaceVersionPublishPopup",
            "restudio/rebase/ui/screens/marketplace/MarketplaceReviewScreen",
            "restudio/rescreen/ui/rescreen/ReScreen",
            "restudio/rescreen/ui/widgets/CompactBindingWidget",
            "redxax/restudio/Remodel/minecraft/MinecraftGameEntities"
        )
        val leaks = mutableListOf<String>()
        val classBytes = linkedMapOf<String, ByteArray>()
        browserArtifacts.filter(File::isFile).forEach { archive ->
            ZipFile(archive).use { zip ->
                zip.entries().asSequence().filter { entry: ZipEntry -> !entry.isDirectory && entry.name.endsWith(".class") }.forEach { entry: ZipEntry ->
                    val bytes = zip.getInputStream(entry).readBytes()
                    val className = entry.name.removeSuffix(".class")
                    classBytes[className] = bytes
                    if (isBrowserGsonShim(className)) return@forEach
                    val symbols = bytes.toString(Charsets.ISO_8859_1).replace(browserAtomicReference, "")
                    forbiddenSymbols.filter { symbol -> hasBrowserSymbol(symbols, symbol) }.forEach { symbol -> leaks += "${archive.name}:${entry.name}:$symbol" }
                    if (symbols.contains("\u0000\u0010java/lang/Thread")) leaks += "${archive.name}:${entry.name}:java/lang/Thread"
                    if (hasBrowserMethodReference(bytes, "java/lang/Runtime", setOf("exec"))) leaks += "${archive.name}:${entry.name}:java/lang/Runtime.exec"
                    if (hasBrowserMethodReference(bytes, "java/lang/Class", setOf("forName"))) leaks += "${archive.name}:${entry.name}:java/lang/Class.forName"
                    browserMetadataEdges(bytes).forEach { edge -> leaks += "${archive.name}:${entry.name}:$edge" }
                    if (hasBrowserMethodReference(bytes, "java/lang/System", setOf("load", "loadLibrary"))) {
                        leaks += "${archive.name}:${entry.name}:java/lang/System.load"
                    }
                }
            }
        }
        val missingRequired = requiredClasses.filterNot(classBytes::containsKey)
        require(missingRequired.isEmpty()) { "Browser Variants Are Missing Required Shared Classes:\n${missingRequired.joinToString("\n")}" }
        val forbiddenClasses = classBytes.keys.filter {
            it.substringAfterLast('/').substringBefore('$') in setOf("DesktopSoundHandler", "HttpUtils")
        }
        require(forbiddenClasses.isEmpty()) { "Browser Variants Contain Desktop Or JVM Utility Classes:\n${forbiddenClasses.joinToString("\n")}" }
        require(!file("src/main/java/redxax/oxy/remotely/web/BrowserServerManagerScreen.java").exists()) {
            "The Browser Must Use The Shared ServerManagerScreen"
        }
        val serverManagerSource = file("../src/main/java/redxax/oxy/remotely/ui/server/ServerManagerScreen.java").readText()
        require(serverManagerSource.contains("serverScreenHost") && serverManagerSource.contains("openModpackBrowser")) {
            "The Canonical ServerManagerScreen Must Route Resource Browsing Through The Host Capability"
        }
        val browserHostSource = file("src/main/java/redxax/oxy/remotely/web/platform/BrowserServerScreenHost.java").readText()
        require(browserHostSource.contains("ResourceBrowserScreen.createCached(") && browserHostSource.contains("ResourceMarketplaceProviderAdapter")
                && browserHostSource.contains("ResourceProviderCatalog") && browserHostSource.contains("createAsync")) {
            "The Browser Host Must Open The Canonical Resource Browser Through The Shared Provider"
        }
        require(!file("src/main/java/redxax/oxy/remotely/web/platform/BrowserResourceMarketplaceProvider.java").exists()) {
            "The Browser Must Not Contain A Duplicate Resource Marketplace Provider"
        }
        require(!file("src/main/java/redxax/oxy/remotely/web/platform/BrowserGlyphPreviewAccess.java").exists()) {
            "The Browser Must Use The Shared Nexo Glyph Preview Access"
        }
        val roots = mutableSetOf<String>()
        sourceSets.main.get().output.classesDirs.files.filter(File::isDirectory).forEach { classDir ->
            classDir.walkTopDown().filter { it.isFile && it.extension == "class" }.forEach { classFile ->
                val bytes = classFile.readBytes()
                val className = classFile.relativeTo(classDir).invariantSeparatorsPath.removeSuffix(".class")
                roots += className
                classBytes[className] = bytes
                if (isBrowserGsonShim(className)) return@forEach
                val symbols = bytes.toString(Charsets.ISO_8859_1).replace(browserAtomicReference, "")
                forbiddenSymbols.filter { symbol -> hasBrowserSymbol(symbols, symbol) }.forEach { symbol ->
                    leaks += "RemotelyWeb:${classFile.relativeTo(classDir).invariantSeparatorsPath}:$symbol"
                }
                if (symbols.contains("\u0000\u0010java/lang/Thread")) {
                    leaks += "RemotelyWeb:${classFile.relativeTo(classDir).invariantSeparatorsPath}:java/lang/Thread"
                }
                if (hasBrowserMethodReference(bytes, "java/lang/Runtime", setOf("exec"))) {
                    leaks += "RemotelyWeb:${classFile.relativeTo(classDir).invariantSeparatorsPath}:java/lang/Runtime.exec"
                }
                if (hasBrowserMethodReference(bytes, "java/lang/Class", setOf("forName"))) {
                    leaks += "RemotelyWeb:${classFile.relativeTo(classDir).invariantSeparatorsPath}:java/lang/Class.forName"
                }
                browserMetadataEdges(bytes).forEach { edge -> leaks += "RemotelyWeb:${classFile.relativeTo(classDir).invariantSeparatorsPath}:$edge" }
                if (hasBrowserMethodReference(bytes, "java/lang/System", setOf("load", "loadLibrary"))) {
                    leaks += "RemotelyWeb:${classFile.relativeTo(classDir).invariantSeparatorsPath}:java/lang/System.load"
                }
            }
        }
        val requiredAdapters = setOf(
            "redxax/oxy/remotely/web/platform/BrowserNetworkManager",
            "redxax/oxy/remotely/web/platform/BrowserNetworkRuntimeAccess"
        )
        require(requiredAdapters.all(classBytes::containsKey)) { "Browser Network Adapters Are Missing" }
        require(leaks.isEmpty()) { "Browser Reachability Contains Desktop Symbols:\n${leaks.joinToString("\n")}" }
        val internalReference = Regex("(?:L|\\[L)?((?:restudio/rebase|restudio/rescreen|restudio/resync|redxax/oxy/remotely)/[A-Za-z0-9_$/]+)")
        val artifactMissing = classBytes.entries.flatMap { (className, bytes) ->
            internalReference.findAll(bytes.toString(Charsets.ISO_8859_1)).map { it.groupValues[1] }.distinct()
                .filterNot(classBytes::containsKey).map { reference -> "$className -> $reference" }.toList()
        }.toSortedSet()
        require(artifactMissing.isEmpty()) {
            "Browser Artifacts Have Missing Internal Classes:\n${artifactMissing.joinToString("\n")}"
        }
        val missing = mutableSetOf<String>()
        val visited = mutableSetOf<String>()
        val pending = ArrayDeque<String>()
        (roots + requiredClasses).forEach(pending::addLast)
        while (pending.isNotEmpty()) {
            val className = pending.removeFirst()
            if (!visited.add(className)) continue
            val bytes = classBytes[className] ?: continue
            val symbols = bytes.toString(Charsets.ISO_8859_1)
            internalReference.findAll(symbols).map { it.groupValues[1] }.forEach { reference ->
                if (classBytes.containsKey(reference)) {
                    if (!visited.contains(reference)) pending.addLast(reference)
                } else {
                    missing += "$className -> $reference"
                }
            }
        }
        require(missing.isEmpty()) { "Browser Transitive Graph Has Missing Internal Classes:\n${missing.sorted().joinToString("\n")}" }
    }
}

tasks.named("test") {
    dependsOn(verifyBrowserGraph)
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}

val browserHeap = providers.gradleProperty("remotely.teavmHeap").orElse("6g").map { value ->
    val size = requireNotNull(Regex("([1-9][0-9]*)([mg])", RegexOption.IGNORE_CASE).matchEntire(value.trim())) {
        "remotely.teavmHeap must be a positive size such as 6g or 6144m"
    }
    val multiplier = if (size.groupValues[2].equals("g", ignoreCase = true)) 1024 else 1
    Math.multiplyExact(size.groupValues[1].toInt(), multiplier)
}

val generateBrowserJavaScript = tasks.named<GenerateJavaScriptTask>("generateJavaScript") {
    dependsOn(verifyBrowserGraph)
    outOfProcess.set(true)
    processMemory.set(browserHeap)
}

teavm {
    all {
        mainClass = "redxax.oxy.remotely.web.RemotelyBrowserMain"
        preservedClasses = canonicalBrowserClasses.toList()
    }
    js {
        targetFileName = "remotely-browser.js"
        moduleType = JSModuleType.NONE
        sourceMap = true
        sourceFilePolicy = SourceFilePolicy.DO_NOTHING
        obfuscated = true
        relativePathInOutputDir = "js"
        devServer {
            port = 9093
        }
    }
}

val browserSshAssets = layout.buildDirectory.dir("generated/browser-ssh")
val generateCatalogWorker by tasks.registering(GenerateJavaScriptTask::class) {
    dependsOn(verifyBrowserGraph)
    classpath.from(configurations.named("teavmClasspath"), sourceSets.main.get().runtimeClasspath,
        sourceSets.named("teavm").get().runtimeClasspath)
    mainClass.set("redxax.oxy.remotely.web.platform.BrowserCatalogPublicationWorker")
    targetFileName.set("remotely-catalog-worker.js")
    outputDir.set(layout.buildDirectory.dir("generated/teavm/catalog-worker").get().asFile)
    obfuscated.set(true)
    sourceMap.set(false)
    sourceFilePolicy.set(SourceFilePolicy.DO_NOTHING)
}

val browserTreeCheckClasses = layout.buildDirectory.dir("classes/browser-tree-check")
val compileBrowserTreeCheck by tasks.registering(JavaCompile::class) {
    dependsOn(verifyBrowserGraph)
    source(layout.projectDirectory.file("../../Rebase/src/test/java/restudio/rebase/backend/BrowserTreeCheck.java"))
    classpath = configurations.compileClasspath.get()
    destinationDirectory.set(browserTreeCheckClasses)
    javaCompiler.set(javaToolchains.compilerFor(java.toolchain))
    options.release.set(21)
}

val verifyBrowserTree by tasks.registering(GenerateJavaScriptTask::class) {
    dependsOn(compileBrowserTreeCheck)
    classpath.from(browserTreeCheckClasses, configurations.named("teavmClasspath"), sourceSets.main.get().runtimeClasspath,
        sourceSets.named("teavm").get().runtimeClasspath)
    mainClass.set("restudio.rebase.backend.BrowserTreeCheck")
    targetFileName.set("tree.js")
    outputDir.set(layout.buildDirectory.dir("generated/browser-tree-check").get().asFile)
    sourceMap.set(false)
    sourceFilePolicy.set(SourceFilePolicy.DO_NOTHING)
}

generateBrowserJavaScript.configure {
    dependsOn(verifyBrowserTree)
}

val verifyBrowserCompilation by tasks.registering {
    group = "verification"
    description = "Verifies the browser graph and compiles Remotely Web before distribution assembly."
    dependsOn(generateBrowserJavaScript, generateCatalogWorker)
}

val minecraftAssetsDirectory = providers.environmentVariable("REMOTELY_MINECRAFT_ASSETS_DIR").orNull?.let(::file)
val generatedMinecraftAssets = layout.buildDirectory.dir("generated/minecraft-assets")
val minecraftAssetsVersion = providers.environmentVariable("REMOTELY_MINECRAFT_VERSION").orElse("latest-release")
val browserModels = layout.buildDirectory.dir("generated/remodel")
val prepareBrowserModels by tasks.registering {
    val resources = file("../../Remodel/src/main/resources")
    val definitions = fileTree(resources) { include("**/*.bbmodel", "minecraft/entities/**/*.json") }
    inputs.files(definitions)
    outputs.dir(browserModels)
    doLast {
        fun quoted(value: String) = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"")
            .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t") + "\""
        val inline = setOf("player.bbmodel", "player_slim.bbmodel", "cape.bbmodel", "elytra.bbmodel")
        val directory = browserModels.get().asFile
        directory.deleteRecursively()
        val content = directory.resolve("content")
        content.mkdirs()
        val models = ArrayList<String>()
        val index = ArrayList<String>()
        val digest = MessageDigest.getInstance("SHA-256")
        definitions.files.sortedBy { it.relativeTo(resources).invariantSeparatorsPath }.forEach { source ->
            val name = source.relativeTo(resources).invariantSeparatorsPath
            val bytes = source.readBytes()
            require(bytes.isNotEmpty() && bytes.size <= 8 * 1024 * 1024) { "Browser Model Resource Is Too Large Or Empty: $name" }
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
            digest.update(name.toByteArray(Charsets.UTF_8))
            digest.update(0.toByte())
            digest.update(hash.toByteArray(Charsets.UTF_8))
            digest.update(0.toByte())
            if (name in inline) models.add("${quoted(name)}:" + bytes.toString(Charsets.UTF_8))
            else {
                content.resolve("$hash.json").writeBytes(bytes)
                index.add("${quoted(name)}:[\"$hash\",${bytes.size}]")
            }
        }
        val identity = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        directory.resolve("models.js").writeText("window.ReModelBrowserModels={identity:\"$identity\",root:new URL('content/',document.currentScript.src).href,models:{${models.joinToString(",")}},resources:{${index.joinToString(",")}}};window.ReModelBrowserResources.install();")
    }
}
val prepareMinecraftAssets by tasks.registering(Exec::class) {
    onlyIf { minecraftAssetsDirectory == null }
    inputs.file("scripts/prepare-minecraft-assets.py")
    inputs.property("version", minecraftAssetsVersion)
    inputs.property("refresh", if (minecraftAssetsVersion.get() == "latest-release") LocalDate.now(ZoneOffset.UTC).toString() else "pinned")
    outputs.dir(generatedMinecraftAssets)
    commandLine("python3", file("scripts/prepare-minecraft-assets.py"), "--output", generatedMinecraftAssets.get().asFile,
        "--version", minecraftAssetsVersion.get(),
        "--cache", file("../../../ReArtifacts/cache/minecraft-assets"))
}
val buildBrowserSsh by tasks.registering(Exec::class) {
    val output = browserSshAssets.get().asFile
    inputs.files(fileTree("src/main/go/browser-ssh"))
    inputs.file("scripts/build-ssh-wasm.sh")
    outputs.files(output.resolve("restudio-ssh.wasm"), output.resolve("wasm_exec.js"))
    commandLine("bash", file("scripts/build-ssh-wasm.sh"), output)
}

val browserPackagingTasks = listOf(buildBrowserSsh, prepareMinecraftAssets, prepareBrowserModels, tasks.named("verifyIconAtlas"))
(browserPackagingTasks + listOf(tasks.named("generateIconAtlas"), tasks.named("verifyIconIntegrity"))).forEach { task ->
    task.configure { mustRunAfter(verifyBrowserCompilation) }
}

val browserJavaScript = layout.buildDirectory.dir("generated/teavm/js")
val browserSourceMap = browserJavaScript.map { it.file("remotely-browser.js.map") }
val controllerSource = gradle.includedBuilds.find { it.name == "Rebase" }
val browserSourceRoots = listOf("src/main/java", "../src/main/java", "../NetworkCore/src/main/java", "../../ReScreen/src/main/java",
    "../../ReScreen/core/src/main/java", "../../Rebase/src/main/java", "../../Rebase/access/src/main/java",
    "../../ReSync/ReSyncCore/src/main/java", "../../Remodel/src/main/java").map(layout.projectDirectory::dir)

tasks.register<Sync>("browserDist") {
    filePermissions {
        unix("0644")
    }
    dirPermissions {
        unix("0755")
    }
    val distribution = layout.buildDirectory.dir("generated/teavm/remotely")
    val atlasDirectory = layout.buildDirectory.dir("generated/icon-atlas")
    dependsOn(verifyBrowserCompilation, browserPackagingTasks)
    controllerSource?.let { controller ->
        dependsOn(controller.task(":stageControllerCatalog"))
        from(controller.projectDir.resolve("build/controller/catalog")) {
            include("restudio/controller/releases.json", "restudio/controller/packages/shared/controller.jar", "restudio/controller/packages/**/linux-*/**")
        }
        from(controller.projectDir.resolve("build/controller/resources")) {
            include("restudio/controller/build.properties")
        }
        from(controller.projectDir.resolve("src/main/resources")) {
            include("controller/install/unix.sh")
        }
    }
    inputs.file(browserSourceMap)
    var sourceNames = emptySet<String>()
    doFirst {
        val map = JsonSlurper().parse(browserSourceMap.get().asFile) as? Map<*, *>
        val sources = map?.get("sources") as? List<*>
        require(map?.get("sourceRoot") == "src" && !sources.isNullOrEmpty()) { "Remotely Web source map must reference js/src" }
        sourceNames = sources.filterIsInstance<String>().filter { it.endsWith(".java") }.toSet()
    }
    from(layout.projectDirectory.dir("src/main/resources"))
    from(browserJavaScript) {
        into("js")
    }
    from(layout.buildDirectory.dir("generated/teavm/catalog-worker")) {
        into("js")
    }
    from(browserSourceRoots) {
        into("js/src")
        includeEmptyDirs = false
        eachFile {
            if (relativeSourcePath.pathString !in sourceNames) exclude()
        }
    }
    from(layout.projectDirectory.dir("../../ReScreen/src/main/resources/assets")) {
        into("assets")
    }
    from(layout.projectDirectory.dir("../../Remodel/src/main/resources")) {
        include("remodel-web.js")
        into("assets/restudio/remodel")
    }
    from(browserModels) {
        into("assets/restudio/remodel")
    }
    from(layout.projectDirectory.dir("../src/main/resources/assets")) {
        into("assets")
    }
    from(browserSshAssets) {
        into("ssh")
    }
    from(layout.projectDirectory.dir("../../Rebase/src/main/resources/assets")) {
        into("assets")
    }
    from(atlasDirectory) {
        into("assets/restudio/textures/icons")
    }
    if (minecraftAssetsDirectory != null) {
        from(minecraftAssetsDirectory) {
            into("assets/minecraft")
        }
    } else {
        from(generatedMinecraftAssets) {
            include("assets/minecraft/**")
        }
    }
    into(distribution)
    doLast {
        val root = distribution.get().asFile
        val bundle = root.resolve("js/remotely-browser.js")
        val catalogWorker = root.resolve("js/remotely-catalog-worker.js")
        val catalogBootstrap = root.resolve("js/remotely-catalog-worker-bootstrap.js")
        val index = root.resolve("index.html")
        val sshWorker = root.resolve("ssh/restudio-ssh-worker.js")
        val sshEngine = root.resolve("ssh/restudio-ssh.wasm")
        val sshRuntime = root.resolve("ssh/wasm_exec.js")
        val minecraftCatalog = root.resolve("assets/minecraft/catalog.js")
        val minecraftManifest = root.resolve("assets/minecraft/manifest.json")
        require(bundle.isFile && bundle.length() > 0) { "Remotely Web browser bundle is missing or empty: $bundle" }
        require(catalogWorker.isFile && catalogWorker.length() > 0) { "Remotely Web catalog worker is missing or empty: $catalogWorker" }
        require(catalogBootstrap.isFile && catalogBootstrap.length() > 0) {
            "Remotely Web catalog worker bootstrap is missing or empty: $catalogBootstrap"
        }
        require(index.isFile) { "Remotely Web index is missing: $index" }
        require(sshWorker.isFile && sshWorker.length() > 0) { "Remotely Web SSH worker is missing or empty: $sshWorker" }
        require(sshEngine.isFile && sshEngine.length() > 0) { "Remotely Web SSH engine is missing or empty: $sshEngine" }
        require(sshRuntime.isFile && sshRuntime.length() > 0) { "Remotely Web Go runtime is missing or empty: $sshRuntime" }
        require(minecraftCatalog.isFile && minecraftManifest.isFile) {
            "Remotely Web Minecraft Assets Require A Catalog And Manifest"
        }
        if (minecraftCatalog.isFile) {
            val verification = ProcessBuilder("python3", file("scripts/prepare-minecraft-assets.py").absolutePath,
                "--output", root.absolutePath, "--verify").inheritIO().start()
            require(verification.waitFor() == 0) { "Remotely Web Minecraft asset verification failed" }
        }

        val digest = MessageDigest.getInstance("SHA-256")
        val rendering = listOf("assets/restudio/web/downloads.js", "assets/restudio/web/minecraft-assets.js", "assets/restudio/remodel/remodel-web.js", "assets/restudio/remodel/models.js").map(root::resolve)
        require(rendering.all { it.isFile && it.length() > 0 }) { "Remotely Web Model And Asset Runtime Is Missing" }
        (listOf(bundle, sshWorker, sshEngine, sshRuntime) + rendering + listOfNotNull(minecraftCatalog.takeIf(File::isFile))).forEach { artifact ->
            digest.update(artifact.name.toByteArray())
            digest.update(0.toByte())
            digest.update(artifact.readBytes())
            digest.update(0.toByte())
        }
        val buildId = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val markerPattern = Regex("""(<meta\s+name="remotely-build-id"\s+content=")[^"]*(">)""")
        val runtimeAsset = Regex("""((?:src|href)=")(assets/[^"]+\.(?:js|css|json))(")""")
        val indexHtml = runtimeAsset.replace(index.readText()) { match ->
            val path = match.groupValues[2]
            val hash = digest.digest(root.resolve(path).readBytes()).joinToString("") { "%02x".format(it.toInt() and 0xff) }
            "${match.groupValues[1]}$path?v=$hash${match.groupValues[3]}"
        }
        require(markerPattern.containsMatchIn(indexHtml)) { "Remotely Web build marker meta tag is missing: $index" }
        val manifests = atlasDirectory.get().asFile.listFiles { candidate -> candidate.isFile && candidate.name.matches(Regex("atlas-[0-9a-f]{64}\\.json")) }.orEmpty()
        require(manifests.size == 1) { "Remotely Web Distribution Requires Exactly One Content-Versioned Icon Atlas" }
        require(indexHtml.contains("__RESCREEN_ICON_ATLAS_MANIFEST__")) { "Remotely Web Index Icon Atlas Placeholder Is Missing" }
        val integrations = root.resolve("assets/remotely/reproxy/integrations.json").readText()
        require(integrations.toByteArray().size <= 262144 && JsonSlurper().parseText(integrations) is Map<*, *>)
        val identity = manifests.single().name.removePrefix("atlas-").removeSuffix(".json")
        @Suppress("UNCHECKED_CAST")
        val versionRescreenWebFonts = project.extra["versionRescreenWebFonts"] as BiFunction<String, File, String>

        root.resolve("remotely-web-build-id.txt").writeText("$buildId\n")
        index.writeText(versionRescreenWebFonts.apply(
                markerPattern.replace(indexHtml) { match -> "${match.groupValues[1]}$buildId${match.groupValues[2]}" }
                        .replace("__REMOTELY_INTEGRATIONS__", integrations.replace("<", "\\u003c"))
                        .replace("__RESCREEN_ICON_ATLAS_MANIFEST__", manifests.single().name)
                        .replace("__RESCREEN_ICON_ATLAS_IMAGE__", "atlas-$identity.png"),
                root))
        for (script in listOf(bundle, catalogWorker, minecraftCatalog, root.resolve("assets/restudio/web/rescreen-web.js")) + rendering) {
            val compressed = script.resolveSibling("${script.name}.gz")
            GZIPOutputStream(compressed.outputStream().buffered()).use { output ->
                script.inputStream().use { it.copyTo(output) }
            }
            compressed.setLastModified(script.lastModified())
        }
        val brotli = ProcessBuilder("node", "-e", """
            const fs = require("node:fs");
            const zlib = require("node:zlib");
            const path = process.argv[1];
            const compressed = zlib.brotliCompressSync(fs.readFileSync(path), {
                params: { [zlib.constants.BROTLI_PARAM_QUALITY]: 10, [zlib.constants.BROTLI_PARAM_MODE]: zlib.constants.BROTLI_MODE_TEXT }
            });
            fs.writeFileSync(path + ".br", compressed);
        """.trimIndent(), bundle.absolutePath).inheritIO().start()
        require(brotli.waitFor() == 0) { "Remotely Web bundle compression failed" }
    }
}
