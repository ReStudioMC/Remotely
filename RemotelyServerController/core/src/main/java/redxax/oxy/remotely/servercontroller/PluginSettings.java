package redxax.oxy.remotely.servercontroller;

import restudio.rebase.backend.feature.SubuserFeature;
import restudio.rebase.collaboration.CollaborationAccess;
import restudio.rebase.controller.ControllerCall;
import restudio.rebase.instance.InstanceProfile;
import restudio.rebase.instance.loaders.ModLoader;
import restudio.rebase.localcontrol.ControllerServerExecution;
import restudio.rebase.process.ControllerBinaryFiles;
import restudio.rebase.process.ControllerFileEffects;
import restudio.rebase.process.ManagedControllerAuthority;
import restudio.rebase.process.ManagedControllerEffects;
import restudio.rebase.process.ManagedControllerJobs;
import restudio.rebase.process.ManagedControllerWorkspaces;
import restudio.rebase.process.ManagedServerSettings;
import restudio.rebase.service.ServerJarInstaller;
import restudio.rebase.settings.ControllerSettingsModels;
import restudio.rebase.settings.ControllerSettingsRules;
import restudio.rebase.settings.controllers.VersionSettingsCatalog;
import restudio.rescreen.platform.Async;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

final class PluginSettings extends PluginFeature {
    private static final String PANEL = "The Hosting Panel Manages The Minecraft Launcher";
    private static final Set<String> ROUTES = Set.of("changes", "snapshot", "catalog", "save");
    private final List<Route<?, ?>> routes;

    PluginSettings(Context context, ManagedControllerWorkspaces workspaces, Supplier<List<String>> backupOptions) throws Exception {
        super(new ManagedServerSettings.Factory(new Ports(context, backupOptions), workspaces).create(context));
        routes = select(ROUTES).stream().<Route<?, ?>>map(PluginSettings::guard).toList();
    }

    @Override public List<Route<?, ?>> routes() { return routes; }

    private static <Q, R> Route<Q, R> guard(Route<Q, R> route) {
        if (!route.path().equals("save")) return route;
        return new RouteGuard<>(route) {
            @Override public R handle(ControllerCall<Q> call, ManagedControllerAuthority authority) throws Exception {
                var change = (ControllerSettingsModels.Change) call.input();
                if (change.repair() || change.reinstall()) throw new IOException(PANEL);
                return route.handle(call, authority);
            }
        };
    }

    private record Ports(VersionSettingsCatalog catalog,
                         Supplier<List<String>> backupOptions) implements ManagedServerSettings.Ports {
        private Ports(Context context, Supplier<List<String>> backupOptions) {
            this(new Catalog(context.profile().properties()), backupOptions);
        }

        @Override public ControllerSettingsModels.Presentation presentation(Context context, ManagedControllerAuthority authority, InstanceProfile profile) {
            var values = ControllerSettingsRules.values(profile);
            var visible = new ControllerSettingsModels.Values(values.name(), values.version(), values.software(), values.build(), values.loader(), values.loaderVersion(),
                    backupOptions.get().isEmpty() ? Map.of() : ControllerSettingsRules.policyValues(ControllerSettingsRules.policy(profile)));
            String revision = context.profile().revision();
            return new ControllerSettingsModels.Presentation(revision, visible, new ControllerSettingsModels.Environment(revision, false, 0, 0, 0, List.of()));
        }

        @Override public ControllerSettingsModels.Values resolveRuntime(Context context, ManagedControllerAuthority authority, InstanceProfile profile,
                                                                        ControllerSettingsModels.Values requested) throws IOException {
            var current = presentation(context, authority, profile).values();
            var normalized = new ControllerSettingsModels.Values(requested.name(), current.version(), current.software(), current.build(), current.loader(), current.loaderVersion(),
                    requested.settings());
            if (!normalized.equals(requested) || !current.settings().keySet().containsAll(requested.settings().keySet())) throw new IOException(PANEL);
            return normalized;
        }

        @Override public ControllerSettingsModels.Values restoreExpected(Context context, ManagedControllerAuthority authority, InstanceProfile profile,
                                                                          ControllerSettingsModels.Values expected) {
            return expected;
        }

        @Override public ControllerSettingsModels.Snapshot publicSnapshot(Context context, ControllerSettingsModels.Snapshot snapshot) { return snapshot; }
        @Override public VersionSettingsCatalog catalog(Context context) { return catalog; }
        @Override public List<String> backupOptions(Context context) { return List.copyOf(backupOptions.get()); }

        @Override public ControllerSettingsModels.SubuserAccess subuserAccess(Context context) {
            return new ControllerSettingsModels.SubuserAccess(ControllerSettingsModels.AccessKind.NONE, context.workspace().binding().authorityResourceId(),
                    "Manage Access In ReStudio");
        }

        @Override public void authorizeBackupPolicy(Context context, ManagedControllerAuthority authority) throws IOException {
            var partition = authority.readPartition(context.workspace().binding()).orElseThrow(() -> new IOException("Backup Policy Authority Is Unavailable"));
            if (!partition.owner() && (!CollaborationAccess.permits(partition.permissions(), CollaborationAccess.permissions("backup.policy"))
                    || !CollaborationAccess.controllerScope(partition.scopes(), "backup.policy"))) throw new IOException("Backup Policy Permission Is Required");
        }

        @Override public ControllerServerExecution execution(Context context) { throw new UnsupportedOperationException(PANEL); }
        @Override public ServerJarInstaller installer(Context context) { throw new UnsupportedOperationException(PANEL); }
        @Override public void installJava(int version, ManagedControllerAuthority authority, ManagedControllerJobs.Context job) throws IOException { throw new IOException(PANEL); }
        @Override public ControllerBinaryFiles files(Context context, ManagedControllerAuthority authority, ManagedControllerJobs.Context job,
                                                     ManagedControllerEffects.Permit mutation, ControllerFileEffects.Engine engine) throws IOException { throw new IOException(PANEL); }
        @Override public CompletableFuture<ControllerSettingsModels.Environment> refreshJava(Context context, ManagedControllerAuthority authority,
                                                                                              ManagedControllerJobs.Context job) {
            return CompletableFuture.failedFuture(new IOException(PANEL));
        }
        @Override public SubuserFeature subusers(Context context, ManagedControllerAuthority authority) throws IOException {
            throw new IOException("Manage Access In ReStudio");
        }
    }

    private record Catalog(Map<String, String> profile) implements VersionSettingsCatalog {
        @Override public Async<List<GameVersion>> gameVersions() {
            String version = profile.getOrDefault("version", "");
            return Async.completed(version.isBlank() ? List.of() : List.of(new GameVersion(version, "", version, "")));
        }

        @Override public Async<Map<String, Software>> software() {
            String software = profile.getOrDefault("serverSoftware", "");
            return Async.completed(software.isBlank() ? Map.of() : Map.of(software, new Software(software, List.of(), List.of())));
        }

        @Override public Async<Map<String, Version>> versions(String software) {
            String version = profile.getOrDefault("version", "");
            return Async.completed(!software.equals(profile.get("serverSoftware")) || version.isBlank() ? Map.of()
                    : Map.of(version, new Version(version, true, 0, "", "", "")));
        }

        @Override public Async<List<ModLoaderVersion>> modLoaderVersions(ModLoader loader, String gameVersion) { return Async.completed(List.of()); }
        @Override public Async<List<Build>> builds(String software, String version) { return Async.completed(List.of()); }
    }
}
