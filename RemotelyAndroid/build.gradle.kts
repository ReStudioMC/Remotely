import com.android.build.api.variant.ApplicationAndroidComponentsExtension
import com.android.build.gradle.internal.tasks.CompileArtProfileTask
import com.android.tools.profgen.ArtProfile
import com.android.tools.profgen.ArtProfileSerializer
import com.android.tools.profgen.MetadataVersion

plugins {
    id("com.android.application")
}

apply(from = project(":rescreen").file("gradle/shared-sources.gradle.kts"))

val androidAssets = tasks.register<Sync>("prepareAndroidAssets") {
    from(projectDir.resolve("../src/main/resources"))
    from(project(":rebase").projectDir.parentFile.resolve("src/main/resources")) {
        include("controller/install/unix.sh")
    }
    exclude("agent/linux-amd64/remotely-agent")
    into(layout.buildDirectory.dir("generated/shared/assets"))
}
tasks.named("preBuild") { dependsOn(androidAssets) }

android {
    namespace = "redxax.oxy.remotely.android"
    compileSdk = 36

    buildFeatures.buildConfig = true

    defaultConfig {
        buildConfigField("boolean", "SSH_CONTROLLER_DEV_RELEASES", providers.gradleProperty("restudio.android.sshControllerDev").map { (it == "true").toString() }.orElse("false").get())
        applicationId = "redxax.oxy.remotely.android"
        minSdk = 34
        targetSdk = 36
        versionCode = 44
        versionName = "0.1-canonical27"
        manifestPlaceholders["diagnosticCaptures"] = providers.gradleProperty("restudio.android.capture").orElse("false").get()
    }

    buildTypes {
        named("debug") {
            isDebuggable = false
        }
    }

    lint {
        checkReleaseBuilds = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
        isCoreLibraryDesugaringEnabled = true
    }

    sourceSets.named("main") {
        java.srcDir(layout.buildDirectory.dir("generated/shared/java"))
        assets.srcDir(androidAssets)
        resources.srcDir("../src/main/resources")
        resources.include("server-settings/**", "assets/**")
    }
}

dependencies {
    implementation(project(":rebase"))
    implementation("com.hierynomus:sshj:0.40.0")
    implementation("org.bouncycastle:bcprov-jdk18on:1.80.2")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    implementation("io.github.canary-prism:querz-nbt:6.2.1")
    implementation("org.apache.commons:commons-compress:1.28.0")
    implementation("org.jetbrains:annotations:26.0.2")
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
}

abstract class EmbeddedArtProfile : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val profile: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val metadata: RegularFileProperty

    @get:OutputDirectory
    abstract val assets: DirectoryProperty

    @TaskAction
    fun write() {
        val compiled = requireNotNull(ArtProfile(profile.get().asFile)) { "Compiled ART Profile Is Invalid" }
        val details = requireNotNull(ArtProfile(metadata.get().asFile)) { "ART Profile Metadata Is Invalid" }
        val output = assets.file("art-profile/baseline.prof").get().asFile
        output.parentFile.mkdirs()
        output.outputStream().use { compiled.addMetadata(details, MetadataVersion.V_002).save(it, ArtProfileSerializer.V0_1_5_S) }
    }
}

extensions.getByType<ApplicationAndroidComponentsExtension>().onVariants { variant ->
    val suffix = variant.name.replaceFirstChar { it.uppercaseChar() }
    val embedded = tasks.register<EmbeddedArtProfile>("embed${suffix}ArtProfile") {
        val compiled = tasks.named<CompileArtProfileTask>("compile${suffix}ArtProfile")
        dependsOn(compiled)
        profile.set(compiled.flatMap { it.binaryArtProfile })
        metadata.set(compiled.flatMap { it.binaryArtProfileMetadata })
        assets.set(layout.buildDirectory.dir("generated/art-profile/${variant.name}"))
    }
    variant.sources.assets?.addGeneratedSourceDirectory(embedded, EmbeddedArtProfile::assets)
}
