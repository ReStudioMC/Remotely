package redxax.oxy.remotely.android;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.google.gson.reflect.TypeToken;
import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.RemotelyServerApi;
import redxax.oxy.remotely.config.RemotelyConfigStore;
import redxax.oxy.remotely.discord.DiscordRpcSettingsController;
import redxax.oxy.remotely.hosted.HostedSettingsProviders;
import redxax.oxy.remotely.hosted.HostedSettingsDocuments;
import redxax.oxy.remotely.hosted.HostedModpackSettings;
import restudio.rebase.resource.marketplace.ResourceMarketplaceProviderAdapter;
import redxax.oxy.remotely.ui.settings.data.ServerSettingsDocumentStore.Entry;
import redxax.oxy.remotely.settings.server.ServerSettingsSnapshot;
import redxax.oxy.remotely.ui.server.RemoteServerConfigurationTarget;
import redxax.oxy.remotely.ui.server.ServerConfigurationTarget;
import redxax.oxy.remotely.ui.server.ServerConfigurationUiComposition;
import redxax.oxy.remotely.ui.server.ServerConfigurationUiPlatform;
import redxax.oxy.remotely.ui.server.ServerScreenHost;
import redxax.oxy.remotely.ui.settings.controllers.PlayerActionsFileProvider;
import redxax.oxy.remotely.ui.settings.controllers.PortManagementSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.ReSyncServerLiveSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.ServerCollaborationSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.ServerExtraSettingsController;
import redxax.oxy.remotely.ui.settings.controllers.ServerFeatureSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.ServerGeneralSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.ServerJvmSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.ServerLiveSettingsAuthority;
import redxax.oxy.remotely.ui.settings.controllers.ServerLiveSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.ServerPlanSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.SubuserSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.UnavailableServerLiveSettingsProvider;
import redxax.oxy.remotely.ui.settings.data.ServerSettingsDataController;
import restudio.rebase.backend.RemoteFileSystemProvider;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.backend.feature.AsyncServerScheduleFeature;
import restudio.rebase.instance.loaders.ModLoader;
import restudio.rebase.restudio.api.AsyncReStudioApiClient;
import restudio.rebase.restudio.api.ReStudioApiException;
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.rebase.settings.controllers.BackupSettingsProvider;
import restudio.rebase.settings.controllers.ModpackSettingsProvider;
import restudio.rebase.settings.controllers.ModpackSettingsTarget;
import restudio.rebase.settings.controllers.SettingsActionCapability;
import restudio.rebase.settings.controllers.VersionSettingsCatalog;
import restudio.rebase.settings.controllers.VersionSettingsTarget;
import restudio.rebase.util.VersionOrder;
import restudio.rescreen.platform.Async;
import restudio.rescreen.ui.core.Screen;

import java.io.IOException;
import java.io.StringReader;
import java.lang.reflect.Type;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

final class AndroidServerSettings {
    private final RemotelyClient client;
    private final ServerScreenHost host;
    private final RemotelyConfigStore config;
    private final RemotelyServerApi api;
    private final AsyncReStudioApiClient studio;
    private final Supplier<BooleanSupplier> captureCurrent;
    private final Function<String, Async<String>> catalog;
    private final Gson gson = new Gson();

    AndroidServerSettings(RemotelyClient client, ServerScreenHost host, RemotelyConfigStore config, RemotelyServerApi api,
                          AsyncReStudioApiClient studio, Supplier<BooleanSupplier> captureCurrent,
                          Function<String, Async<String>> catalog) {
        this.client = Objects.requireNonNull(client);
        this.host = Objects.requireNonNull(host);
        this.config = Objects.requireNonNull(config);
        this.api = Objects.requireNonNull(api);
        this.studio = Objects.requireNonNull(studio);
        this.captureCurrent = Objects.requireNonNull(captureCurrent);
        this.catalog = Objects.requireNonNull(catalog);
    }

    ServerConfigurationTarget target(Object value) {
        if (value instanceof Target target) return target;
        if (value instanceof ServerModels.ClientServerView server) return newTarget(server);
        return ServerConfigurationTarget.unavailable(value);
    }

    ServerConfigurationTarget create() { return newTarget(null); }

    boolean currentDraft(RemoteServerConfigurationTarget value) {
        return value instanceof Target target && target.id().isBlank() && target.current.getAsBoolean();
    }

    private Target newTarget(ServerModels.ClientServerView server) {
        Target target = new Target(server, captureCurrent.get(), host.accountIdentity().subjectId(), studio.getBaseUrl());
        target.setSetting("playerdata.refresh.intervalMs", config.get(target.preference + "playerdata.refresh.intervalMs", "1000"));
        return target;
    }

    ServerConfigurationTarget copy(Object value, String name) {
        ServerConfigurationTarget target = target(value);
        return target instanceof Target remote ? remote.copy(name) : target;
    }

    ServerScreenHost.ConfigurationValues values(Object value) {
        ServerConfigurationTarget target = target(value);
        return new ServerScreenHost.ConfigurationValues(target.name(), target.version(), target.software(), target.software(),
                target.build(), target.linkedModpack(), target.properties());
    }

    ServerScreenHost.ConfigurationState state(Object original, Object remoteHost, Object preset, boolean creation, String plan) {
        ServerConfigurationTarget source = original == null ? null : target(original);
        ServerConfigurationTarget draft = source == null ? create() : copy(source.raw(), source.name());
        if (source == null && preset != null) host.applyTargetPreset(draft, preset);
        return new ServerScreenHost.ConfigurationState(source == null ? null : source.raw(), draft.raw(),
                remoteHost instanceof ServerScreenHost.HostView value ? value : null, original != null,
                source != null && source.restudio(), creation, source == null ? "" : source.id(), plan);
    }

    Async<Void> loadProperties(Object value) {
        Target target = require(value);
        Async<Void> result = Async.pending();
        read(target, "server.properties").thenApply(content -> {
            Map<String, String> values = new LinkedHashMap<>();
            if (content != null) {
                Properties parsed = new Properties();
                try { parsed.load(new StringReader(content)); }
                catch (IOException error) { throw new IllegalStateException("Server Properties Could Not Be Read", error); }
                parsed.forEach((key, property) -> values.put(String.valueOf(key), String.valueOf(property)));
            }
            return values;
        }).whenComplete((values, failure) -> host.application().execute(() -> {
            if (failure != null) result.fail(failure);
            else if (!target.current.getAsBoolean()) result.fail(new Async.Cancellation());
            else { target.replaceProperties(values); result.complete(null); }
        }));
        return result;
    }

    Async<List<String>> files(Object value) {
        Target target = require(value);
        return operation(target, "files.list", () -> filesystem(target).ls(RemotePath.root()))
                .thenApply(entries -> entries.stream().map(entry -> entry.path().fileName()).toList());
    }

    ServerSettingsDataController controller(Object value, ServerSettingsSnapshot snapshot, boolean fresh) {
        Target target = require(value);
        HostedSettingsDocuments documents = fresh || target.id().isBlank() ? HostedSettingsDocuments.fresh() : documents(target);
        var catalogs = client.getComposition().serverSettingsCatalogService();
        var token = client.getFlowManager() == null ? null : client.getFlowManager().currentServerConnectionToken(target.id());
        var view = catalogs == null ? null : catalogs.open(target.id(), token == null ? 0L : token.generation(), target.minecraftVersion());
        return documents.controller(target, view, host.application()::execute);
    }

    Async<Void> save(Object value, String name, boolean reinstall, ServerSettingsDataController settings) {
        Target target = require(value);
        Map<String, String> preferences = target.settings();
        Async<Void> result = operation(target, "settings.write", () -> api.renameServer(target.id(), name == null ? target.name() : name));
        if (reinstall) result = result.thenCompose(ignored -> operation(target, "settings.write", () -> api.reinstallServer(target.id())));
        Async<Void> saved = settings == null ? result : result.thenCompose(ignored -> settings.save(target));
        return saved.thenRun(() -> {
            if (!target.current.getAsBoolean()) throw new Async.Cancellation();
            preferences.forEach((key, entry) -> config.set(target.preference + key, entry));
            config.save();
        });
    }

    Async<Void> write(Object value, String relativePath, String content) {
        Target target = require(value);
        return operation(target, "files.write", () -> filesystem(target).write(path(relativePath), content));
    }

    ServerScreenHost.ConfigurationUi ui(Screen owner, ServerScreenHost.ConfigurationState state, ServerSettingsDataController settings,
                                         Map<String, String> variables, List<String> files, Runnable reload, BooleanSupplier allow) {
        Target target = require(state.draft());
        Target original = state.original() instanceof Target value ? value : target;
        VersionSettingsCatalog versions = versions(target);
        ModpackSettingsProvider modpacks = modpacks(target);
        DiscordRpcSettingsController.InstanceSettings discord = new DiscordRpcSettingsController.InstanceSettings() {
            public String get(String key, String fallback) { return target.setting(key, fallback); }
            public void set(String key, String value) { target.setSetting(key, value); }
            public void remove(String key) { target.setSetting(key, ""); }
        };
        HostedSettingsDocuments documents = target.id().isBlank() ? HostedSettingsDocuments.fresh() : documents(target);
        ServerLiveSettingsProvider live = new ServerLiveSettingsAuthority(
                new ReSyncServerLiveSettingsProvider(client.getFlowManager(), target::id, ignored -> target.current.getAsBoolean()),
                new UnavailableServerLiveSettingsProvider("MSMP Requires A Direct Authenticated Management Connection"));
        ServerConfigurationUiPlatform platform = new ServerConfigurationUiPlatform() {
            public Object target() { return target; }
            public Object originalTarget() { return original; }
            public String name() { return target.name(); }
            public boolean linkedModpack() { return target.linkedModpack(); }
            public VersionSettingsTarget versionTarget() { return target; }
            public VersionSettingsCatalog versionCatalog() { return versions; }
            public ModpackSettingsTarget modpackTarget() { return target; }
            public ModpackSettingsTarget managedModpackTarget() { return original; }
            public ModpackSettingsProvider modpackProvider() { return modpacks; }
            public SettingsActionCapability modpackCapability() { return modpacks == null
                    ? SettingsActionCapability.unavailable("settings.modpack", "Hosted Modpack Resources Are Unavailable")
                    : SettingsActionCapability.supported("settings.modpack"); }
            public DiscordRpcSettingsController.InstanceSettings discordSettings() { return discord; }
            public SettingsActionCapability discordCapability() { return SettingsActionCapability.unavailable("settings.discord-rpc", "Discord Activity Is Unavailable On Android"); }
            public ServerJvmSettingsProvider jvmSettingsProvider() { return null; }
            public ServerFeatureSettingsProvider featureSettingsProvider() { return new HostedSettingsProviders.Features(target::setting, target::setSetting); }
            public ServerGeneralSettingsProvider generalSettingsProvider() { return new HostedSettingsProviders.General(target); }
            public ServerPlanSettingsProvider planSettingsProvider() { return api::getPlans; }
            public BackupSettingsProvider backupProvider() { return BackupSettingsProvider.managed(owner, HostedSettingsProviders.backups(api, target.id(), config, () -> target.subject, target.current)); }
            public AsyncServerScheduleFeature scheduleProvider() { return HostedSettingsProviders.schedules(api, target.id(), target.current); }
            public PortManagementSettingsProvider portProvider() { return ports(target); }
            public SubuserSettingsProvider subuserProvider() { return subusers(target); }
            public ServerCollaborationSettingsProvider collaborationSettingsProvider() { return host.collaborationSettings(target.view()); }
            public PlayerActionsFileProvider playerActionsFileProvider() {
                return new PlayerActionsFileProvider() {
                    public Async<String> read() { return AndroidServerSettings.this.read(target, "Remotely/player-actions.json").thenApply(value -> value == null ? "" : value); }
                    public Async<Void> write(String content) { return AndroidServerSettings.this.write(target, "Remotely/player-actions.json", content); }
                };
            }
            public ServerLiveSettingsProvider liveSettingsProvider() { return live; }
            public ServerExtraSettingsController.DocumentAccess documentAccess() { return documents; }
        };
        return ServerConfigurationUiComposition.create(owner, state, settings, variables, files, reload, allow, "", platform);
    }

    private ModpackSettingsProvider modpacks(Target fallback) {
        if (fallback.id().isBlank() || !(api instanceof AndroidHostedResources resources)) return null;
        if (!(host.resourceSearchMarketplace(fallback.view()) instanceof ResourceMarketplaceProviderAdapter marketplace)) return null;
        return new HostedModpackSettings(marketplace, target -> {
            Target selected = target instanceof Target value ? value : fallback;
            if (!selected.current.getAsBoolean()) throw new Async.Cancellation();
            return resources.settingsContext(selected);
        }, host.application()::setScreen, host.application()::execute);
    }

    private HostedSettingsDocuments documents(Target target) {
        return new HostedSettingsDocuments(path -> read(target, path), (path, content) -> write(target, path, content),
                path -> operation(target, "files.list", () -> filesystem(target).ls(path(path)))
                        .thenApply(entries -> entries.stream().map(entry -> new Entry(entry.path().fileName(), entry.isDirectory())).toList()));
    }

    private PortManagementSettingsProvider ports(Target target) {
        return new PortManagementSettingsProvider() {
            public Async<List<ServerModels.Allocation>> getAllocations() { return operation(target, "settings.read", () -> studio.getAllocations(target.id())); }
            public Async<ServerModels.Allocation> createAllocation() { return operation(target, "settings.write", () -> studio.createAllocation(target.id())); }
            public Async<ServerModels.Allocation> updateAllocation(Integer id, String notes, boolean primary) { return operation(target, "settings.write", () -> studio.updateAllocation(target.id(), id, notes, primary)); }
            public Async<Void> deleteAllocation(Integer id) { return operation(target, "settings.write", () -> studio.deleteAllocation(target.id(), id)); }
        };
    }

    private SubuserSettingsProvider subusers(Target target) {
        return new SubuserSettingsProvider() {
            public String collaborationResourceId() { return target.id(); }
            public Async<List<ServerModels.Subuser>> getSubusers() { return operation(target, "settings.read", () -> studio.getSubusers(target.id())); }
            public Async<ServerModels.SystemPermissions> getSystemPermissions() { return operation(target, "settings.read", studio::getSystemPermissions); }
            public Async<ServerModels.Subuser> createSubuser(String email, List<String> permissions) { return operation(target, "settings.write", () -> studio.createSubuser(target.id(), email, permissions)); }
            public Async<ServerModels.Subuser> updateSubuser(String id, List<String> permissions) { return operation(target, "settings.write", () -> studio.updateSubuser(target.id(), id, permissions)); }
            public Async<Void> deleteSubuser(String id) { return operation(target, "settings.write", () -> studio.deleteSubuser(target.id(), id)); }
            public Async<List<ServerModels.ReStudioUserInfo>> searchUsers(String query) { return operation(target, "settings.read", () -> studio.searchUsers(query)); }
        };
    }

    private VersionSettingsCatalog versions(Target target) {
        Map<String, Async<?>> resident = new LinkedHashMap<>();
        return new VersionSettingsCatalog() {
            public Async<List<GameVersion>> gameVersions() { return request("/catalog/game-versions", new TypeToken<List<GameVersion>>() {}.getType()); }
            public Async<List<ModLoaderVersion>> modLoaderVersions(ModLoader loader, String game) {
                return request("/catalog/mod-loaders/" + encode(loader.name()) + "/versions?gameVersion=" + encode(game), content -> {
                            List<ModLoaderVersion> values = new ArrayList<>();
                            for (JsonElement entry : JsonParser.parseString(content).getAsJsonArray()) {
                                String version = entry.getAsJsonObject().get("version").getAsString();
                                values.add(new ModLoaderVersion(loader, version, version));
                            }
                            return VersionOrder.newestFirst(values, ModLoaderVersion::version);
                        });
            }
            public Async<Map<String, Software>> software() { return request("/catalog/software", new TypeToken<Map<String, Software>>() {}.getType()); }
            public Async<Map<String, Version>> versions(String software) { return request("/catalog/software/" + encode(software) + "/versions", new TypeToken<Map<String, Version>>() {}.getType()); }
            public Async<List<Build>> builds(String software, String version) { return request("/catalog/software/" + encode(software) + "/versions/" + encode(version) + "/builds", new TypeToken<List<Build>>() {}.getType()); }
            @SuppressWarnings("unchecked")
            private <T> Async<T> request(String path, Type type) {
                return request(path, content -> {
                    Object parsed = gson.fromJson(content, type);
                    if (parsed instanceof Map<?, ?> values) parsed = Map.copyOf(values);
                    else if (parsed instanceof List<?> values) parsed = List.copyOf(values);
                    return (T) parsed;
                });
            }
            @SuppressWarnings("unchecked")
            private <T> Async<T> request(String path, Function<String, T> parse) {
                if (!target.current.getAsBoolean()) return Async.failed(new Async.Cancellation());
                Async<T> source;
                synchronized (resident) {
                    source = (Async<T>) resident.get(path);
                    if (source == null) {
                        source = catalog.apply(path).thenApply(content -> {
                            if (!target.current.getAsBoolean()) throw new Async.Cancellation();
                            return parse.apply(content);
                        });
                        resident.put(path, source);
                    }
                }
                Async<T> retained = source;
                source.whenComplete((value, failure) -> { if (failure != null) synchronized (resident) { resident.remove(path, retained); } });
                Async<T> result = Async.pending();
                source.whenComplete((value, failure) -> { if (failure == null) result.complete(value); else result.fail(failure); });
                return result;
            }
        };
    }

    private Async<String> read(Target target, String path) {
        return operation(target, "files.read", () -> filesystem(target).read(path(path))).exceptionallyCompose(failure -> {
            Throwable cause = failure;
            while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
            return cause instanceof ReStudioApiException apiFailure && apiFailure.getStatus() == 404 ? Async.completed(null) : Async.failed(failure);
        });
    }

    private RemoteFileSystemProvider filesystem(Target target) { return host.storageFiles(target.view()).provider(); }

    private <T> Async<T> operation(Target target, String action, Supplier<Async<T>> request) {
        if (!target.current.getAsBoolean()) return Async.failed(new Async.Cancellation());
        var available = host.capabilities(target.view()).availability(target.view(), action);
        if (!available.available()) return Async.failed(new IllegalStateException(available.reason()));
        try {
            return request.get().thenApply(result -> {
                if (!target.current.getAsBoolean()) throw new Async.Cancellation();
                return result;
            });
        } catch (RuntimeException failure) { return Async.failed(failure); }
    }

    private Target require(Object value) {
        ServerConfigurationTarget target = target(value);
        if (!(target instanceof Target remote)) throw new IllegalArgumentException("Hosted Server Configuration Is Unavailable");
        return remote;
    }

    private static RemotePath path(String value) { return RemotePath.root().resolve(value == null || value.isBlank() ? "." : value); }
    private static String encode(String value) { return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8); }

    private static final class Target extends RemoteServerConfigurationTarget {
        private final BooleanSupplier current;
        private final String subject;
        private final String preference;
        private Target(ServerModels.ClientServerView server, BooleanSupplier current, String subject, String endpoint) {
            super(server);
            this.current = Objects.requireNonNull(current);
            this.subject = subject;
            preference = "remotely.server." + Base64.getUrlEncoder().withoutPadding().encodeToString((endpoint + '\0' + subject + '\0' + id()).getBytes(StandardCharsets.UTF_8)) + ".";
            if (backendType().isBlank()) backend("RESTUDIO", backendCredentials());
        }
        private Target(Target source, String name) { super(source, name); current = source.current; subject = source.subject; preference = source.preference; }
        @Override public Target copy(String name) { return new Target(this, name); }
    }
}
