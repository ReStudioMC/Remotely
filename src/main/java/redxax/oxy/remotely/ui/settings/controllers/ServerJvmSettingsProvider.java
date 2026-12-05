package redxax.oxy.remotely.ui.settings.controllers;

import restudio.rescreen.platform.Async;
import restudio.rebase.settings.controllers.SettingsActionCapability;

import java.util.List;

public interface ServerJvmSettingsProvider {
    String jvmArgs();

    void jvmArgs(String value);

    String version();

    boolean remote();

    int maximumMemoryMb();

    List<RuntimeOption> runtimes();

    default void observeLocalRuntimes(Runnable listener) { }

    List<RuntimeOption> remoteRuntimes();

    Async<Void> refreshRemoteRuntimes();

    default SettingsActionCapability manualRuntimePath() {
        return SettingsActionCapability.supported("settings.java-path");
    }

    int minimumJavaVersion(String minecraftVersion);

    int maximumJavaVersion(String minecraftVersion);

    record RuntimeOption(String name, String path, int majorVersion) {
    }
}
