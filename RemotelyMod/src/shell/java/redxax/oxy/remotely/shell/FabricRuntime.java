package redxax.oxy.remotely.shell;

import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint;
import net.fabricmc.loader.impl.launch.FabricLauncherBase;

public final class FabricRuntime implements PreLaunchEntrypoint {
    @Override public void onPreLaunch() {
        FabricLauncherBase.getLauncher().addToClassPath(RuntimeFiles.application(FabricLoader.getInstance().getGameDir()));
    }
}
