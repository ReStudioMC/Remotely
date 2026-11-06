package redxax.oxy.remotely.web.platform;

import redxax.oxy.remotely.config.RemotelyConfigStore;
import redxax.oxy.remotely.hosted.HostedSettingsProviders;
import redxax.oxy.remotely.ui.settings.controllers.PortManagementSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.SubuserSettingsProvider;
import restudio.rebase.backend.feature.AsyncBackupFeature;
import restudio.rebase.backend.feature.AsyncServerScheduleFeature;
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.rescreen.platform.Async;

import java.util.List;
import java.util.Objects;

public final class BrowserHostedSettingsProviders {
    private BrowserHostedSettingsProviders() { }

    public static AsyncBackupFeature backups(BrowserRemotelyServerApi api, String serverId, RemotelyConfigStore config) {
        return HostedSettingsProviders.backups(api, serverId, config, () -> BrowserLaunchSession.metadata().subjectId(), () -> true);
    }

    public static PortManagementSettingsProvider ports(BrowserRemotelyServerApi api, String serverId) {
        Objects.requireNonNull(api, "api");
        String id = requireServerId(serverId);
        return new PortManagementSettingsProvider() {
            public Async<List<ServerModels.Allocation>> getAllocations() { return api.getAllocations(id); }
            public Async<ServerModels.Allocation> createAllocation() { return api.createAllocation(id); }
            public Async<ServerModels.Allocation> updateAllocation(Integer allocationId, String notes, boolean primary) { return api.updateAllocation(id, allocationId, notes, primary); }
            public Async<Void> deleteAllocation(Integer allocationId) { return api.deleteAllocation(id, allocationId); }
        };
    }

    public static AsyncServerScheduleFeature schedules(BrowserRemotelyServerApi api, String serverId) {
        return HostedSettingsProviders.schedules(api, serverId, () -> true);
    }

    public static SubuserSettingsProvider subusers(BrowserRemotelyServerApi api, String serverId) {
        Objects.requireNonNull(api, "api");
        String id = requireServerId(serverId);
        return new SubuserSettingsProvider() {
            public String collaborationResourceId() { return id; }
            public Async<List<ServerModels.Subuser>> getSubusers() { return api.getSubusers(id); }
            public Async<ServerModels.SystemPermissions> getSystemPermissions() { return api.getSystemPermissions(); }
            public Async<ServerModels.Subuser> createSubuser(String email, List<String> permissions) { return api.createSubuser(id, email, permissions); }
            public Async<ServerModels.Subuser> updateSubuser(String subuserUuid, List<String> permissions) { return api.updateSubuser(id, subuserUuid, permissions); }
            public Async<Void> deleteSubuser(String subuserUuid) { return api.deleteSubuser(id, subuserUuid); }
            public Async<List<ServerModels.ReStudioUserInfo>> searchUsers(String query) { return api.searchUsers(query); }
        };
    }

    private static String requireServerId(String serverId) {
        if (serverId == null || serverId.isBlank()) throw new IllegalArgumentException("Server Identifier Is Required");
        return serverId;
    }
}
