package redxax.oxy.remotely.ui.settings.controllers;

import restudio.rebase.collaboration.ServerCollaborationRuntime;
import restudio.rebase.collaboration.ServerCollaborationOwner;
import restudio.rescreen.ui.core.Screen;

import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

public record ServerCollaborationSettingsProvider(ServerCollaborationOwner runtime, String sourceId, String reason,
                                                  Function<Screen, Runnable> reviewRecovery, Supplier<ServerCollaborationSettingsProvider> prepared,
                                                  BooleanSupplier current, String sharingApproval) {
    public ServerCollaborationSettingsProvider {
        sourceId = sourceId == null ? "" : sourceId;
        reason = reason == null ? "" : reason;
        sharingApproval = sharingApproval == null ? "" : sharingApproval;
        if (runtime != null && sourceId.isBlank()) throw new IllegalArgumentException("Server Identity Is Required");
    }

    public ServerCollaborationSettingsProvider(ServerCollaborationOwner runtime, String sourceId, String reason, Function<Screen, Runnable> reviewRecovery) {
        this(runtime, sourceId, reason, reviewRecovery, null, null, "");
    }

    public ServerCollaborationSettingsProvider(ServerCollaborationOwner runtime, String sourceId, String reason) {
        this(runtime, sourceId, reason, null);
    }

    public ServerCollaborationSettingsProvider(ServerCollaborationOwner runtime, String sourceId) {
        this(runtime, sourceId, "");
    }

    public ServerCollaborationSettingsProvider(ServerCollaborationRuntime runtime, String sourceId) {
        this(runtime == null ? null : ServerCollaborationOwner.local(runtime), sourceId);
    }

    public boolean available() {
        return runtime != null && !sourceId.isBlank();
    }

    public boolean active() {
        try { return current == null || current.getAsBoolean(); }
        catch (RuntimeException unavailable) { return false; }
    }

    public static ServerCollaborationSettingsProvider unavailable() {
        return unavailable("");
    }

    public static ServerCollaborationSettingsProvider unavailable(String reason) {
        return new ServerCollaborationSettingsProvider(null, "", reason);
    }
}
