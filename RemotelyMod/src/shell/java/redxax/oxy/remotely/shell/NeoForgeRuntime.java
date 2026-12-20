package redxax.oxy.remotely.shell;

import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforgespi.ILaunchContext;
import net.neoforged.neoforgespi.locating.IDiscoveryPipeline;
import net.neoforged.neoforgespi.locating.IModFileCandidateLocator;
import net.neoforged.neoforgespi.locating.IncompatibleFileReporting;
import net.neoforged.neoforgespi.locating.ModFileDiscoveryAttributes;

import java.nio.file.Path;
import java.util.List;

public final class NeoForgeRuntime implements IModFileCandidateLocator {
    @Override public void findCandidates(ILaunchContext context, IDiscoveryPipeline pipeline) {
        Path game = FMLPaths.GAMEDIR.get();
        Path application = RuntimeFiles.application(game);
        pipeline.addPath(List.of(RuntimeFiles.adapter(game), application), ModFileDiscoveryAttributes.DEFAULT, IncompatibleFileReporting.ERROR)
                .orElseThrow(() -> new IllegalStateException("Could not register the Remotely runtime"));
    }
}
