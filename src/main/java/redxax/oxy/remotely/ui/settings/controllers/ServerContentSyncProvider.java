package redxax.oxy.remotely.ui.settings.controllers;

import restudio.rescreen.platform.Async;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.util.Identifier;

import java.util.List;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

public interface ServerContentSyncProvider {
    String SOURCE_LOCAL_INSTANCE = "LOCAL_INSTANCE";
    String SOURCE_TRACKED_PACK = "TRACKED_PACK";
    String MODE_LIVE = "LIVE";
    String MODE_PUBLISHER_FIRST = "PUBLISHER_FIRST";
    String POLICY_MANUAL = "MANUAL";
    String POLICY_AUTO_WHEN_STOPPED = "AUTO_WHEN_STOPPED";
    String POLICY_AUTO_WITH_RESTART = "AUTO_WITH_RESTART";
    Identifier RELAUNCHED_ICON = Identifier.icon("miniRelaunched.png");

    record InstanceOption(String id, String name, String path, String minecraftVersion, String loader, Identifier icon, boolean customIcon) {
        public InstanceOption {
            id = id == null ? "" : id.trim();
            name = name == null ? "" : name.trim();
            path = path == null ? "" : path.trim();
            minecraftVersion = minecraftVersion == null ? "" : minecraftVersion.trim();
            loader = loader == null ? "" : loader.trim();
            customIcon = icon != null && customIcon;
            icon = icon == null ? RELAUNCHED_ICON : icon;
        }

        public InstanceOption(String id, String name, String path, String minecraftVersion, String loader) {
            this(id, name, path, minecraftVersion, loader, null, false);
        }

        public String displayLabel() {
            StringBuilder label = new StringBuilder(name.isBlank() ? id : name);
            if (!minecraftVersion.isBlank() || !loader.isBlank()) {
                label.append(" (");
                if (!minecraftVersion.isBlank()) label.append(minecraftVersion);
                if (!minecraftVersion.isBlank() && !loader.isBlank()) label.append(' ');
                if (!loader.isBlank()) label.append(loader);
                label.append(')');
            }
            return label.toString();
        }
    }

    record LinkConfig(
            String sourceKind,
            String sourceId,
            String sourceName,
            String syncMode,
            String applyPolicy,
            List<String> includedFiles,
            List<String> excludedFiles,
            String lastSyncedRevision) {
        public LinkConfig {
            sourceKind = sourceKind == null || sourceKind.isBlank() ? SOURCE_LOCAL_INSTANCE : sourceKind.trim();
            sourceId = sourceId == null ? "" : sourceId.trim();
            sourceName = sourceName == null ? "" : sourceName.trim();
            syncMode = syncMode == null || syncMode.isBlank() ? MODE_PUBLISHER_FIRST : syncMode.trim();
            applyPolicy = applyPolicy == null || applyPolicy.isBlank() ? POLICY_MANUAL : applyPolicy.trim();
            includedFiles = includedFiles == null ? List.of() : List.copyOf(includedFiles);
            excludedFiles = excludedFiles == null ? List.of() : List.copyOf(excludedFiles);
            lastSyncedRevision = lastSyncedRevision == null ? "" : lastSyncedRevision.trim();
        }
    }

    record PlanPreview(
            String sourceId,
            String sourceName,
            String revision,
            boolean hasChanges,
            String summary,
            List<String> addedPaths,
            List<String> updatedPaths,
            List<String> removedPaths,
            List<String> preservedConflicts,
            List<String> skippedClientOnly,
            long uploadBytes,
            List<String> unavailable,
            boolean blocked) {
        public PlanPreview {
            sourceId = sourceId == null ? "" : sourceId;
            sourceName = sourceName == null ? "" : sourceName;
            revision = revision == null ? "" : revision;
            summary = summary == null ? "No Changes" : summary;
            addedPaths = addedPaths == null ? List.of() : List.copyOf(addedPaths);
            updatedPaths = updatedPaths == null ? List.of() : List.copyOf(updatedPaths);
            removedPaths = removedPaths == null ? List.of() : List.copyOf(removedPaths);
            preservedConflicts = preservedConflicts == null ? List.of() : List.copyOf(preservedConflicts);
            skippedClientOnly = skippedClientOnly == null ? List.of() : List.copyOf(skippedClientOnly);
            unavailable = List.copyOf(unavailable);
            if (uploadBytes < 0L) uploadBytes = 0L;
        }
    }

    record ApplyOutcome(
            String status,
            int installed,
            int removed,
            int preserved,
            List<String> conflicts,
            int skippedClientOnly,
            int unavailable,
            String appliedRevision,
            String message) {
        public ApplyOutcome {
            status = status == null ? "" : status;
            conflicts = conflicts == null ? List.of() : List.copyOf(conflicts);
            appliedRevision = appliedRevision == null ? "" : appliedRevision;
            message = message == null ? "" : message;
        }
    }

    record StateSnapshot(
            boolean available,
            String unavailableReason,
            LinkConfig link,
            boolean syncing,
            String statusMessage,
            PlanPreview pendingPlan,
            String lastError,
            long lastCheckedAt) {
        public StateSnapshot {
            unavailableReason = unavailableReason == null ? "" : unavailableReason;
            statusMessage = statusMessage == null ? "" : statusMessage;
            lastError = lastError == null ? "" : lastError;
        }
    }

    boolean available();

    String unavailableReason();

    StateSnapshot snapshot();

    void addListener(Consumer<StateSnapshot> listener);

    void removeListener(Consumer<StateSnapshot> listener);

    interface InstanceSource {
        Async<List<InstanceOption>> listRelaunchedInstances(boolean refresh);

        default boolean supportsFileSelection() {
            return false;
        }

        default Async<Supplier<PopupWidget>> prepareFilePicker(Screen owner, PopupWidget popup, LinkConfig current,
                                                               BiConsumer<List<String>, List<String>> selected) {
            return Async.completed(null);
        }
    }

    default InstanceSource instanceSource() {
        return refresh -> Async.completed(List.of());
    }

    Async<LinkConfig> saveLink(LinkConfig config);

    Async<Void> unlink();

    Async<PlanPreview> checkNow();

    Async<ApplyOutcome> applyNow(boolean explicitUserAction);

    static ServerContentSyncProvider unavailable(String reason) {
        String message = reason == null || reason.isBlank() ? "Content Sync Is Unavailable" : reason.trim();
        StateSnapshot unavailableSnapshot = new StateSnapshot(false, message, null, false, message, null, "", 0L);
        return new ServerContentSyncProvider() {
            @Override
            public boolean available() {
                return false;
            }

            @Override
            public String unavailableReason() {
                return message;
            }

            @Override
            public StateSnapshot snapshot() {
                return unavailableSnapshot;
            }

            @Override
            public void addListener(Consumer<StateSnapshot> listener) {
                Objects.requireNonNull(listener, "listener");
            }

            @Override
            public void removeListener(Consumer<StateSnapshot> listener) {
            }

            @Override
            public Async<LinkConfig> saveLink(LinkConfig config) {
                return Async.failed(new IllegalStateException(message));
            }

            @Override
            public Async<Void> unlink() {
                return Async.failed(new IllegalStateException(message));
            }

            @Override
            public Async<PlanPreview> checkNow() {
                return Async.failed(new IllegalStateException(message));
            }

            @Override
            public Async<ApplyOutcome> applyNow(boolean explicitUserAction) {
                return Async.failed(new IllegalStateException(message));
            }
        };
    }
}
