package redxax.oxy.remotely.collaboration;

import restudio.rebase.collaboration.CollaborationWire;

import com.google.gson.JsonObject;
import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.discord.DiscordRpcSettingsController;
import redxax.oxy.remotely.host.ApplicationHost;
import redxax.oxy.remotely.settings.server.BrowserSafeYaml;
import redxax.oxy.remotely.settings.server.ServerSettingsSnapshot;
import redxax.oxy.remotely.ui.server.RemoteServerConfigurationTarget;
import redxax.oxy.remotely.ui.server.ServerConfigurationScreen;
import redxax.oxy.remotely.ui.server.ServerConfigurationTarget;
import redxax.oxy.remotely.ui.server.ServerConfigurationUiComposition;
import redxax.oxy.remotely.ui.server.ServerConfigurationUiPlatform;
import redxax.oxy.remotely.ui.server.ServerScreenHost;
import redxax.oxy.remotely.ui.settings.controllers.PlayerActionsFileProvider;
import redxax.oxy.remotely.ui.settings.controllers.PortManagementSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.ServerExtraSettingsController;
import redxax.oxy.remotely.ui.settings.controllers.ServerFeatureSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.ServerGeneralSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.ServerJvmSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.ServerLiveSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.ServerPlanSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.SubuserSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.ReSyncServerLiveSettingsProvider;
import redxax.oxy.remotely.ui.settings.data.ServerSettingsDataController;
import redxax.oxy.remotely.ui.settings.data.ServerSettingsDocumentDataController;
import redxax.oxy.remotely.ui.settings.data.ServerSettingsDocumentStore;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.backend.feature.AsyncServerScheduleFeature;
import restudio.rebase.backend.feature.ServerSettingsFeature;
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.rebase.settings.controllers.BackupSettingsProvider;
import restudio.rebase.settings.controllers.ModpackSettingsProvider;
import restudio.rebase.settings.controllers.ModpackSettingsTarget;
import restudio.rebase.settings.controllers.VersionSettingsCatalog;
import restudio.rebase.settings.controllers.VersionSettingsTarget;
import restudio.rebase.resource.marketplace.ResourceMarketplaceProviderAdapter;
import restudio.rescreen.platform.Async;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.util.Notification;

import java.io.StringReader;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.stream.Collectors;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import restudio.rescreen.ui.settings.Setting;

public final class CollaborationSettings implements ServerScreenHost {
    private final RemotelyClient client;
    private final ServerScreenHost delegate;
    private final CollaborationGuestTarget guest;
    private final RemoteServerConfigurationTarget original;
    private final JsonObject snapshot;
    private JsonObject expected;
    private String expectedRevision;
    private final Map<String, CollaborationFileSystem.Document> fileVersions = new LinkedHashMap<>();

    private CollaborationSettings(RemotelyClient client, ServerScreenHost delegate, CollaborationGuestTarget guest, JsonObject snapshot) {
        this.client = client;
        this.delegate = delegate;
        this.guest = guest;
        this.snapshot = snapshot.deepCopy();
        original = new RemoteServerConfigurationTarget(guest.view());
        expected = snapshot.getAsJsonObject("values").deepCopy();
        expectedRevision = snapshot.has("revision") ? snapshot.get("revision").getAsString() : "";
        CollaborationSettingsData.apply(original, expected);
    }

    public static void open(Screen parent, RemotelyClient client, ServerScreenHost host, CollaborationGuestTarget guest) {
        open(parent, client, host, guest, null, null);
    }

    public static void open(Screen parent, RemotelyClient client, ServerScreenHost host, CollaborationGuestTarget guest, String tab, String setting) {
        (guest.controllerAvailable() ? guest.controller().ready().thenApply(ignored -> (Void) null) : Async.<Void>completed(null))
                .thenCompose(ignored -> guest.request("settings.read", "/", new JsonObject())).thenApply(snapshot -> {
                    if (host.resourceSearchMarketplace(guest.view()) instanceof ResourceMarketplaceProviderAdapter marketplace) guest.refreshPackMetadata(marketplace);
                    return snapshot;
                }).whenComplete((snapshot, failure) -> host.application().execute(() -> {
            if (!guest.active()) return;
            if (failure != null) {
                new Notification.Builder().message("Server Configuration Failed").description(failure.getMessage()).type(Notification.Type.ERROR).build();
                return;
            }
            CollaborationSettings settings = new CollaborationSettings(client, host, guest, snapshot);
            host.application().setScreen(ServerConfigurationScreen.shared(parent, settings.original, client, settings, tab).focusSetting(setting));
        }));
    }

    @Override public ApplicationHost application() { return delegate.application(); }
    @Override public String authenticationSession() { return delegate.authenticationSession(); }
    @Override public AccountIdentity accountIdentity() { return delegate.accountIdentity(); }
    @Override public boolean authenticated() { return delegate.authenticated() && guest.active(); }
    @Override public String collaborationResourceId(Object target) { return guest.id(); }
    @Override public ServerSettingsFeature.Access configurationAccess(Object target) { return guest.active() ? ServerSettingsFeature.Access.FILES : ServerSettingsFeature.Access.NONE; }
    @Override public ServerConfigurationTarget configurationTarget(Object target) { return target instanceof RemoteServerConfigurationTarget value ? value : original; }
    @Override public ServerConfigurationTarget copyConfigurationTarget(Object target, String name) { return ((RemoteServerConfigurationTarget) configurationTarget(target)).copy(name); }
    @Override public Async<List<String>> listInstanceFiles(Object target) { return guest.files().ls(RemotePath.root()).thenApply(values -> values.stream().filter(value -> !value.isDirectory()).map(value -> value.path().fileName()).toList()); }

    @Override public Async<Void> loadInstanceProperties(Object value, boolean remote) {
        RemoteServerConfigurationTarget target = (RemoteServerConfigurationTarget) value;
        return guest.files().exists(RemotePath.of("/server.properties")).thenCompose(exists -> {
            if (!exists) { target.replaceProperties(Map.of()); return Async.completed(null); }
            return guest.files().read(RemotePath.of("/server.properties")).thenAccept(content -> {
                Properties properties = new Properties();
                try { properties.load(new StringReader(content)); }
                catch (Exception failure) { throw new IllegalArgumentException("Server Properties Are Invalid", failure); }
                target.replaceProperties(properties.entrySet().stream().collect(Collectors.toMap(entryValue -> entryValue.getKey().toString(), entryValue -> entryValue.getValue().toString())));

            });
        });
    }

    private ServerSettingsDocumentStore documents() {
        return new ServerSettingsDocumentStore() {
            public Async<Document> read(String path) {
                RemotePath target = path(path);
                return guest.files().readDocument(target).thenApply(document -> {
                    synchronized (fileVersions) { fileVersions.put(path, document); }
                    return new Document(document.exists(), document.text());
                });
            }
            public Async<Void> write(String path, String content) {
                CollaborationFileSystem.Document expected;
                synchronized (fileVersions) { expected = fileVersions.get(path); }
                if (expected == null) return Async.failed(new IllegalStateException("Reload The Configuration Before Saving"));
                return guest.files().writeDocument(path(path), expected, content).thenCompose(ignored -> guest.files().readDocument(path(path)))
                        .thenAccept(document -> {
                            if (!document.text().equals(content)) throw new IllegalStateException("Configuration Changed After Saving");
                            synchronized (fileVersions) { fileVersions.put(path, document); }
                        });
            }
            public Async<List<Entry>> list(String path) { return guest.files().ls(path(path)).thenApply(entries -> entries.stream().map(entry -> new Entry(entry.path().fileName(), entry.isDirectory())).toList()); }
        };
    }

    private static RemotePath path(String relative) { return RemotePath.of(CollaborationWire.normalizePath(relative.startsWith("/") ? relative : "/" + relative)); }

    @Override public ServerSettingsDataController createServerSettingsController(Object value, ServerSettingsSnapshot packs) {
        RemoteServerConfigurationTarget target = (RemoteServerConfigurationTarget) value;
        var token = guest.reSyncConnection(client.getFlowManager());
        String id = token == null ? guest.id() : token.serverId();
        var catalogs = client.getComposition().serverSettingsCatalogService();
        var view = catalogs == null ? null : catalogs.open(id, token == null ? 0 : token.generation(), target.version());
        return new ServerSettingsDocumentDataController(target, packs, documents(), BrowserSafeYaml::parse,
                view, ScreenManager.getInstance()::execute);
    }

    @Override public Async<Void> applyInstanceEdit(Object current, Object template, String name, boolean repair, boolean reinstall,
                                                  Notification notification, ServerSettingsDataController documents) {
        RemoteServerConfigurationTarget target = (RemoteServerConfigurationTarget) template;
        target.name(name);
        JsonObject arguments = new JsonObject();
        arguments.add("expected", expected.deepCopy());
        if (!expectedRevision.isBlank()) arguments.addProperty("expectedRevision", expectedRevision);
        arguments.add("values", CollaborationSettingsData.values(target));
        arguments.addProperty("repair", repair);
        arguments.addProperty("reinstall", reinstall);
        return guest.request("settings.save", "/", arguments).thenCompose(result -> {
            expected = result.getAsJsonObject("values").deepCopy();
            if (result.has("revision")) expectedRevision = result.get("revision").getAsString();
            snapshot.add("values", expected.deepCopy());
            if (result.has("revision")) snapshot.add("revision", result.get("revision"));
            CollaborationSettingsData.apply(original, expected);
            return documents.save(target);
        });
    }

    @Override public ConfigurationUi createConfigurationUi(Screen owner, ConfigurationState state, ServerSettingsDataController data,
                                                           Map<String, String> variables, List<String> extra, Runnable reload, BooleanSupplier allow) {
        RemoteServerConfigurationTarget target = (RemoteServerConfigurationTarget) state.draft();
        ServerGeneralSettingsProvider general = new ServerGeneralSettingsProvider() {
            public String name() { return target.name(); }
            public void name(String value) { target.name(value); }
            public String property(String key, String fallback) { return target.setting(key, fallback); }
            public void setProperty(String key, String value) { target.setSetting(key, value); }
            public String serverProperty(String key, String fallback) { return target.properties().getOrDefault(key, fallback); }
            public void setServerProperty(String key, String value) { target.property(key, value); }
        };
        ServerFeatureSettingsProvider features = new ServerFeatureSettingsProvider() {
            public boolean local() { return snapshot.get("local").getAsBoolean(); }
            public boolean lifecyclePersistent() { return "persistent".equals(target.setting("local.lifecycle.mode", "client")); }
            public void lifecyclePersistent(boolean value) { target.setSetting("local.lifecycle.mode", value ? "persistent" : "client"); }
            public boolean restartOnCrash() { return Boolean.parseBoolean(target.setting("local.restart.on_crash", "false")); }
            public void restartOnCrash(boolean value) { target.setSetting("local.restart.on_crash", Boolean.toString(value)); }
            public int restartDelaySeconds() { return Integer.parseInt(target.setting("local.restart.delay_seconds", "5")); }
            public void restartDelaySeconds(int value) { target.setSetting("local.restart.delay_seconds", Integer.toString(value)); }
            public int restartMaxAttempts() { return Integer.parseInt(target.setting("local.restart.max_attempts", "3")); }
            public void restartMaxAttempts(int value) { target.setSetting("local.restart.max_attempts", Integer.toString(value)); }
            public String property(String key, String fallback) { return target.setting(key, fallback); }
            public void setProperty(String key, String value) { target.setSetting(key, value); }
        };
        ServerJvmSettingsProvider java = new ServerJvmSettingsProvider() {
            public String jvmArgs() { return target.setting("jvmArgs", "-Xmx2G"); }
            public void jvmArgs(String value) { target.setSetting("jvmArgs", value); }
            public String version() { return target.version(); }
            public boolean remote() { return true; }
            public int maximumMemoryMb() { return snapshot.has("memory") ? snapshot.get("memory").getAsInt() : 512; }
            public List<RuntimeOption> runtimes() { return remoteRuntimes(); }
            public List<RuntimeOption> remoteRuntimes() {
                List<RuntimeOption> result = new ArrayList<>();
                if (snapshot.has("runtimes")) snapshot.getAsJsonArray("runtimes").forEach(entry -> {
                    JsonObject value = entry.getAsJsonObject();
                    result.add(new RuntimeOption(CollaborationWire.string(value, "name"), value.get("path").isJsonNull() ? null : value.get("path").getAsString(), value.get("major").getAsInt()));
                });
                return List.copyOf(result);
            }
            public Async<Void> refreshRemoteRuntimes() {
                JsonObject arguments = new JsonObject();
                arguments.addProperty("refreshJava", true);
                return guest.request("settings.read", "/", arguments).thenAccept(result -> {
                    for (String key : List.of("runtimes", "memory", "minimumJava", "maximumJava")) if (result.has(key)) snapshot.add(key, result.get(key));
                });
            }
            public int minimumJavaVersion(String version) { return currentVersion(version) && snapshot.has("minimumJava") ? snapshot.get("minimumJava").getAsInt() : 0; }
            public int maximumJavaVersion(String version) { return currentVersion(version) && snapshot.has("maximumJava") ? snapshot.get("maximumJava").getAsInt() : 0; }
            private boolean currentVersion(String version) { return Objects.equals(version, snapshot.getAsJsonObject("values").get("version").getAsString()); }
        };
        ServerExtraSettingsController.DocumentAccess access = new ServerExtraSettingsController.DocumentAccess() {
            public Async<String> read(String file) { return documents().read(file).thenApply(ServerSettingsDocumentStore.Document::content); }
            public Async<Void> write(String file, String content) { return documents().write(file, content); }
            public Async<Void> write(String file, String expected, String content) {
                return read(file).thenCompose(actual -> Objects.equals(expected, actual) ? write(file, content)
                        : Async.failed(new IllegalStateException("Configuration File Changed. Reopen It And Try Again")));
            }
        };
        ServerConfigurationUiPlatform platform = new ServerConfigurationUiPlatform() {
            public Object target() { return target; }
            public Object originalTarget() { return original; }
            public String name() { return target.name(); }
            public boolean linkedModpack() { return target.linkedModpack(); }
            public VersionSettingsTarget versionTarget() { return target; }
            public VersionSettingsCatalog versionCatalog() { return new CollaborationVersionCatalog(guest); }
            public ModpackSettingsTarget modpackTarget() { return target; }
            public ModpackSettingsTarget managedModpackTarget() { return original; }
            public ModpackSettingsProvider modpackProvider() {
                if (!guest.controllerAvailable() || !(delegate.resourceSearchMarketplace(guest.view()) instanceof ResourceMarketplaceProviderAdapter marketplace)) return null;
                var resources = guest.resources(marketplace);
                return resources.modpacks(resources::unlockPack);
            }
            public DiscordRpcSettingsController.InstanceSettings discordSettings() {
                return new DiscordRpcSettingsController.InstanceSettings() {
                    public String get(String key, String fallback) { return target.setting(key, fallback); }
                    public void set(String key, String value) { target.setSetting(key, value); }
                    public void remove(String key) { target.setSetting(key, ""); }
                };
            }
            public ServerJvmSettingsProvider jvmSettingsProvider() { return java; }
            public ServerFeatureSettingsProvider featureSettingsProvider() { return features; }
            public ServerGeneralSettingsProvider generalSettingsProvider() { return general; }
            public ServerPlanSettingsProvider planSettingsProvider() { return null; }
            public AsyncServerScheduleFeature scheduleProvider() { return guest.controllerAvailable() && guest.capabilities().action("schedules.snapshot").available() ? guest.schedules() : null; }
            public BackupSettingsProvider backupProvider() { return new CollaborationBackups(guest, target, snapshot); }
            public PortManagementSettingsProvider portProvider() { return PortManagementSettingsProvider.unavailable("Use The Host Network Settings"); }
            public SubuserSettingsProvider subuserProvider() { return new CollaborationSubusers(guest.id()); }
            public PlayerActionsFileProvider playerActionsFileProvider() {
                return new PlayerActionsFileProvider() {
                    public Async<String> read() { return guest.files().exists(RemotePath.of("/Remotely")).thenCompose(exists -> exists ? Async.completed(null) : guest.files().createDirectory(RemotePath.of("/Remotely")))
                            .thenCompose(ignored -> documents().read("Remotely/player-actions.json")).thenApply(ServerSettingsDocumentStore.Document::content); }
                    public Async<Void> write(String content) { return documents().write("Remotely/player-actions.json", content); }
                };
            }
            public ServerLiveSettingsProvider liveSettingsProvider() { return new ReSyncServerLiveSettingsProvider(client.getFlowManager(), guest::reSyncServerId,
                    owner -> Objects.equals(owner, guest.reSyncConnection(client.getFlowManager()))) {
                @Override public void connect() {
                    if (connected()) { super.connect(); return; }
                    CollaborationReSyncTransport.open(guest, client.getFlowManager(), client.getComposition().scheduler())
                            .exceptionally(failure -> { new Notification.Builder().message("ReSync Connection Failed").description(failure.getMessage()).type(Notification.Type.ERROR).build(); return null; });
                }
            }; }
            public ServerExtraSettingsController.DocumentAccess documentAccess() { return access; }
        };
        ConfigurationUi ui = ServerConfigurationUiComposition.create(owner, state, data, variables, extra, reload, allow, "", platform);
        if (!guest.controllerAvailable() || !guest.capabilities().action("proxy.status").available()) return ui;
        Map<String, Supplier<List<Setting>>> settings = new LinkedHashMap<>(ui.settings());
        settings.put("ReProxy", guest.proxySettings()::settings);
        return new ConfigurationUi(settings, () -> { guest.proxySettings().pause(); ui.cleanup().run(); }, ui.title(), ui.planName(), ui.subdomain(),
                ui.customPlan(), ui.localLocation(), ui.poolResources(), ui.startupLoaded(), ui.reProxyAddress());
    }

    private static final class CollaborationSubusers implements SubuserSettingsProvider {
        private final String resource;
        private CollaborationSubusers(String resource) { this.resource = resource; }
        public String collaborationResourceId() { return resource; }
        public boolean available() { return false; }
        public String unavailableReason() { return "Manage Shared Server Access With Friends And Teams"; }
        public Async<List<ServerModels.Subuser>> getSubusers() { return Async.completed(List.of()); }
        public Async<ServerModels.SystemPermissions> getSystemPermissions() { return Async.failed(new UnsupportedOperationException()); }
        public Async<ServerModels.Subuser> createSubuser(String email, List<String> permissions) { return Async.failed(new UnsupportedOperationException()); }
        public Async<ServerModels.Subuser> updateSubuser(String id, List<String> permissions) { return Async.failed(new UnsupportedOperationException()); }
        public Async<Void> deleteSubuser(String id) { return Async.failed(new UnsupportedOperationException()); }
        public Async<List<ServerModels.ReStudioUserInfo>> searchUsers(String query) { return Async.completed(List.of()); }
    }
}
