import com.replaymod.gradle.preprocess.PreprocessExtension
import net.fabricmc.loom.LoomGradleExtension
import net.fabricmc.loom.configuration.providers.minecraft.library.LibraryProcessor
import net.fabricmc.loom.configuration.providers.minecraft.library.LibraryProcessorManager.DEFAULT_LIBRARY_PROCESSORS
import net.fabricmc.loom.configuration.providers.minecraft.library.LibraryProcessorManager.LibraryProcessorFactory
import net.fabricmc.loom.configuration.providers.minecraft.library.processors.LWJGL3UpgradeLibraryProcessor
import redxax.remotelymod.buildlogic.minecraft26_4Stage

plugins {
    id("remotelymod.common")
}

val projectLoader = name.substringAfterLast("-")
val minecraft = name.substringBeforeLast("-")
val isDropProject = Regex("""\d{2,}\..*""").matches(minecraft)

when (projectLoader) {
    "fabric" -> plugins.apply(if (isDropProject) "remotelymod.fabric-drop" else "remotelymod.fabric-loom")
    "neoforge" -> plugins.apply("remotelymod.neoforge-moddev")
    "forge" -> plugins.apply("remotelymod.forge-legacy")
    else -> error("Unsupported RemotelyMod loader project: $name")
}

val minecraftStage = minecraft26_4Stage(minecraft)
extensions.findByType<PreprocessExtension>()?.vars?.put("MC26_4", minecraftStage)

if (projectLoader == "fabric" && minecraftStage > 0) {
    val processors = (extensions.getByName("loom") as LoomGradleExtension).libraryProcessors
    processors.set(DEFAULT_LIBRARY_PROCESSORS.map { factory ->
        LibraryProcessorFactory { platform, context ->
            val processor = factory.apply(platform, context)
            if (processor !is LWJGL3UpgradeLibraryProcessor) processor
            else object : LibraryProcessor(platform, context) {
                override fun getApplicationResult() = ApplicationResult.DONT_APPLY
            }
        }
    })
}
