package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.discord.DiscordRpcSettingsController;
import redxax.oxy.remotely.ui.settings.controllers.PlayerActionsFileProvider;
import redxax.oxy.remotely.ui.settings.controllers.PortManagementSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.ServerContentSyncProvider;
import redxax.oxy.remotely.ui.settings.controllers.ServerExtraSettingsController;
import redxax.oxy.remotely.ui.settings.controllers.ServerCollaborationSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.ServerFeatureSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.ServerGeneralSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.ServerPlanSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.ServerJvmSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.ServerLiveSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.SubuserSettingsProvider;
import restudio.rebase.settings.controllers.BackupSettingsProvider;
import restudio.rebase.settings.controllers.ModpackSettingsProvider;
import restudio.rebase.settings.controllers.ModpackSettingsTarget;
import restudio.rebase.settings.controllers.VersionSettingsCatalog;
import restudio.rebase.settings.controllers.VersionSettingsTarget;
import restudio.rebase.settings.controllers.SettingsActionCapability;
import restudio.rebase.backend.feature.AsyncServerScheduleFeature;

public interface ServerConfigurationUiPlatform {
    Object target();

    Object originalTarget();

    String name();

    boolean linkedModpack();

    default boolean managesLauncher() { return true; }

    VersionSettingsTarget versionTarget();

    VersionSettingsCatalog versionCatalog();

    ModpackSettingsTarget modpackTarget();

    ModpackSettingsTarget managedModpackTarget();

    ModpackSettingsProvider modpackProvider();

    default SettingsActionCapability modpackCapability() {
        return SettingsActionCapability.supported("settings.modpack");
    }

    DiscordRpcSettingsController.InstanceSettings discordSettings();

    default SettingsActionCapability discordCapability() {
        return SettingsActionCapability.supported("settings.discord-rpc");
    }

    ServerJvmSettingsProvider jvmSettingsProvider();

    ServerFeatureSettingsProvider featureSettingsProvider();

    ServerGeneralSettingsProvider generalSettingsProvider();

    ServerPlanSettingsProvider planSettingsProvider();

    BackupSettingsProvider backupProvider();

    default AsyncServerScheduleFeature scheduleProvider() {
        return null;
    }

    PortManagementSettingsProvider portProvider();

    SubuserSettingsProvider subuserProvider();

    default ServerCollaborationSettingsProvider collaborationSettingsProvider() {
        return ServerCollaborationSettingsProvider.unavailable();
    }

    default ServerContentSyncProvider contentSyncProvider() {
        return ServerContentSyncProvider.unavailable("Content Sync Requires The Desktop App");
    }

    PlayerActionsFileProvider playerActionsFileProvider();

    ServerLiveSettingsProvider liveSettingsProvider();

    ServerExtraSettingsController.DocumentAccess documentAccess();
}
