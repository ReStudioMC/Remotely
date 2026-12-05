package redxax.oxy.remotely.collaboration;

import restudio.rebase.collaboration.CollaborationWire;

import com.google.gson.JsonObject;
import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.discord.DiscordRpcSettingsController;
import redxax.oxy.remotely.host.ApplicationHost;
import redxax.oxy.remotely.settings.server.PortableYaml;
import redxax.oxy.remotely.settings.server.ServerSettingsSnapshot;
import redxax.oxy.remotely.ui.server.RemoteServerConfigurationTarget;
import redxax.oxy.remotely.ui.server.ServerConfigurationScreen;
import redxax.oxy.remotely.ui.server.ServerConfigurationTarget;
import redxax.oxy.remotely.ui.server.ServerConfigurationUiComposition;
import redxax.oxy.remotely.ui.server.ServerConfigurationUiPlatform;
import redxax.oxy.remotely.ui.server.ServerScreenHost;
import redxax.oxy.remotely.ui.settings.controllers.ControllerProxySettings;
import redxax.oxy.remotely.ui.settings.controllers.PlayerActionsFileProvider;
import redxax.oxy.remotely.ui.settings.controllers.PortManagementSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.ServerExtraSettingsController;
import redxax.oxy.remotely.ui.settings.controllers.ServerCollaborationSettingsProvider;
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
import restudio.rebase.backend.RemoteFileSystemProvider;
import restudio.rebase.backend.CapabilityDescriptor;
import restudio.rebase.backend.CapabilityIds;
import restudio.rebase.backend.feature.AsyncServerScheduleFeature;
import restudio.rebase.backend.feature.ServerSettingsFeature;
import restudio.rebase.backend.feature.RewindFeature;
import restudio.rebase.content.ContentResourceUi;
import restudio.rebase.settings.ControllerSettingsModels;
import restudio.rebase.settings.MinecraftPropertySettings;
import restudio.rebase.controller.ControllerOperation;
import restudio.rebase.controller.ControllerRequest;
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.rebase.settings.controllers.BackupSettingsProvider;
import restudio.rebase.settings.controllers.ModpackSettingsProvider;
import restudio.rebase.settings.controllers.ModpackSettingsTarget;
import restudio.rebase.settings.controllers.VersionSettingsCatalog;
import restudio.rebase.settings.controllers.VersionSettingsTarget;
import restudio.rebase.settings.controllers.SettingsActionCapability;
import restudio.rebase.schedule.ServerScheduleModels;
import restudio.rebase.resource.marketplace.ResourceMarketplaceProviderAdapter;
import restudio.rebase.ui.screens.resources.ResourceContainerCapabilities;
import restudio.rescreen.logging.LogTypes;
import restudio.rescreen.logging.ReLog;
import restudio.rescreen.platform.Async;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.util.Notification;
import restudio.rescreen.util.NotificationDetails;

import java.io.StringReader;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.function.BooleanSupplier;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import restudio.rescreen.ui.settings.Setting;

public final class CollaborationSettings implements ServerScreenHost {
    private final RemotelyClient client;
    private final ServerScreenHost delegate;
    private final CollaborationGuestTarget guest;
    private final ServerModels.ClientServerView server;
    private final RemoteFileSystemProvider files;
    private final ServerSettingsDocumentStore documents;
    private final BiFunction<String, JsonObject, Async<JsonObject>> request;
    private final BooleanSupplier current;
    private final RemoteServerConfigurationTarget original;
    private final JsonObject snapshot;
    private JsonObject expected;
    private String expectedRevision;
    private BackupSettingsProvider directBackups;

    private CollaborationSettings(RemotelyClient client, ServerScreenHost delegate, CollaborationGuestTarget guest, JsonObject snapshot,
                                  MinecraftGuestSettings minecraft) {
        this(client, delegate, guest, guest.view(), guest.files(), minecraft, (action, arguments) -> guest.request(action, "/", arguments),
                () -> guest.active() && delegate.collaborationGuest(guest.view()) == guest && guest.capabilities().action("settings.read").available(), snapshot);
    }

    private CollaborationSettings(RemotelyClient client, ServerScreenHost delegate, CollaborationGuestTarget guest, ServerModels.ClientServerView server,
                                  RemoteFileSystemProvider files, ServerSettingsDocumentStore documents,
                                  BiFunction<String, JsonObject, Async<JsonObject>> request, BooleanSupplier current, JsonObject snapshot) {
        this.client = client;
        this.delegate = delegate;
        this.guest = guest;
        this.server = server;
        this.files = files;
        this.documents = documents == null ? sharedDocuments(guest) : documents;
        this.request = request;
        this.current = current;
        this.snapshot = snapshot.deepCopy();
        original = guest == null ? new RemoteServerConfigurationTarget(server) : guest.configuration().copy(null);
        expected = snapshot.getAsJsonObject("values").deepCopy();
        expectedRevision = snapshot.has("revision") ? snapshot.get("revision").getAsString() : "";
        CollaborationSettingsData.apply(original, expected);
    }

    public static void openController(Screen parent, RemotelyClient client, ServerScreenHost host, ServerModels.ClientServerView server,
                                      RemoteFileSystemProvider files, ServerSettingsDocumentStore documents,
                                      BiFunction<String, JsonObject, Async<JsonObject>> request, BooleanSupplier current, String tab, String setting) {
        request.apply("settings.read", new JsonObject()).thenCompose(snapshot -> {
            if (!current.getAsBoolean()) return Async.failed(new Async.Cancellation());
            ContentResourceUi resources = host.sshResources(server);
            return supportsPackInventory(resources) ? resources.provider().load(false).thenApply(items -> {
                if (!current.getAsBoolean()) throw new Async.Cancellation();
                RemoteServerConfigurationTarget.projectModpack(server, items);
                return snapshot;
            }) : Async.completed(snapshot);
        }).whenComplete((snapshot, failure) -> host.application().execute(() -> {
            if (!ScreenManager.getInstance().isScreenActive(parent) || !current.getAsBoolean()) return;
            if (failure != null) {
                Notification.error("Controller Settings Could Not Open", NotificationDetails.describe(failure), failure);
                return;
            }
            try {
                CollaborationSettings settings = new CollaborationSettings(client, host, null, server, files, documents, request, current, snapshot);
                host.application().setScreen(ServerConfigurationScreen.shared(parent, settings.original, client, settings, tab).focusSetting(setting));
            } catch (RuntimeException error) {
                Notification.error("Controller Settings Could Not Open", NotificationDetails.describe(error), error);
            }
        }));
    }

    private static boolean supportsPackInventory(ContentResourceUi resources) {
        return resources != null && resources.provider().capability(ResourceContainerCapabilities.NESTED).available();
    }

    public static void open(Screen parent, RemotelyClient client, ServerScreenHost host, CollaborationGuestTarget guest) {
        open(parent, client, host, guest, null, null);
    }

    public static void open(Screen parent, RemotelyClient client, ServerScreenHost host, CollaborationGuestTarget guest, String tab, String setting) {
        BooleanSupplier current = () -> ScreenManager.getInstance().isScreenActive(parent);
        prepare(parent, client, host, guest, tab, setting, current).whenComplete((screen, failure) -> host.application().execute(() -> {
            if (!current.getAsBoolean()) return;
            Throwable problem = failure;
            if (problem == null && (!guest.active() || host.collaborationGuest(guest.view()) != guest || guest.configurationAccess() == ServerSettingsFeature.Access.NONE)) {
                problem = new IllegalStateException("The Shared Session Changed. Reopen Server Settings");
            }
            if (problem != null) {
                ReLog.logger(LogTypes.CONFIGURATION).component(CollaborationSettings.class).operation("Open Shared Configuration")
                        .with("server", guest.id()).error("Shared Configuration Could Not Open", problem);
                Notification.error("Server Configuration Failed", NotificationDetails.describe(problem), problem);
                return;
            }
            host.application().setScreen(screen);
        }));
    }

    public static Async<ServerConfigurationScreen> prepare(Screen parent, RemotelyClient client, ServerScreenHost host, CollaborationGuestTarget guest,
                                                            String tab, String setting, BooleanSupplier current) {
        Async<ServerConfigurationScreen> result = Async.pending();
        BooleanSupplier admitted = () -> !result.isDone() && current.getAsBoolean() && guest.active() && host.collaborationGuest(guest.view()) == guest
                && guest.configurationAccess() != ServerSettingsFeature.Access.NONE;
        if (!admitted.getAsBoolean()) return Async.failed(new IllegalStateException("Server Configuration Is Unavailable In This Session"));
        if (guest.configurationAccess() == ServerSettingsFeature.Access.PROVIDER) {
            guest.request(MinecraftPropertySettings.READ, "/", new JsonObject()).whenComplete((snapshot, failure) -> host.application().execute(() -> {
                if (!admitted.getAsBoolean()) { result.cancel(); return; }
                if (failure != null) { result.fail(failure); return; }
                try {
                    MinecraftGuestSettings settings = new MinecraftGuestSettings(host, guest, snapshot);
                    String category = tab == null || tab.isBlank() || tab.equals("Minecraft") ? "Software Settings" : tab;
                    result.complete(ServerConfigurationScreen.shared(parent, settings.original(), client, settings, category).focusSetting(setting));
                } catch (RuntimeException error) { result.fail(error); }
            }));
            return result;
        }
        (guest.controllerAvailable() ? guest.controller().ready().thenApply(ignored -> (Void) null) : Async.<Void>completed(null))
                .thenCompose(ignored -> admitted.getAsBoolean() ? guest.request("settings.read", "/", new JsonObject())
                        : Async.failed(new IllegalStateException("The Shared Session Changed"))).thenCompose(snapshot -> {
                    if (!admitted.getAsBoolean()) return Async.failed(new IllegalStateException("The Shared Session Changed"));
                    if (!guest.pluginController() && host.resourceSearchMarketplace(guest.view()) instanceof ResourceMarketplaceProviderAdapter marketplace) {
                        return guest.refreshPackMetadata(marketplace).thenApply(ignored -> snapshot);
                    }
                    return Async.completed(snapshot);
                }).thenCompose(snapshot -> {
                    if (!guest.capabilities().action(MinecraftPropertySettings.READ).available()) return Async.completed(new SettingsLoad(snapshot, null));
                    return guest.request(MinecraftPropertySettings.READ, "/", new JsonObject()).thenApply(properties -> new SettingsLoad(snapshot, properties));
                }).whenComplete((loaded, failure) -> host.application().execute(() -> {
                    if (result.isDone()) return;
                    try {
                        if (!admitted.getAsBoolean()) { result.cancel(); return; }
                        if (failure != null) { result.fail(failure); return; }
                        MinecraftGuestSettings minecraft = loaded.properties() == null ? null : new MinecraftGuestSettings(host, guest, loaded.properties());
                        CollaborationSettings settings = new CollaborationSettings(client, host, guest, loaded.settings(), minecraft);
                        result.complete(ServerConfigurationScreen.shared(parent, settings.original, client, settings, tab).focusSetting(setting));
                    } catch (RuntimeException error) { result.fail(error); }
                }));
        return result;
    }

    private record SettingsLoad(JsonObject settings, JsonObject properties) { }

    @Override public ApplicationHost application() { return delegate.application(); }
    @Override public CollaborationComposition collaboration() { return delegate.collaboration(); }
    @Override public StorageFiles storageFiles(Object target) { return new StorageFiles(files, guest == null ? RemotePath.root() : guest.files().initialPath()); }
    @Override public RewindFeature rewindFeature(Object target) { return guest == null ? delegate.rewindFeature(server) : guest.rewindFeature(); }
    @Override public String authenticationSession() { return delegate.authenticationSession(); }
    @Override public AccountIdentity accountIdentity() { return delegate.accountIdentity(); }
    @Override public String hostedNetworkAccount() { return delegate.hostedNetworkAccount(); }
    @Override public boolean authenticated() { return delegate.authenticated() && (guest == null ? current.getAsBoolean() : guest.active()); }
    @Override public String collaborationResourceId(Object target) { return guest == null ? "" : guest.id(); }
    @Override public Object collaborationRouteTarget(Object target) { return server; }
    @Override public ServerSettingsFeature.Access configurationAccess(Object target) {
        return current.getAsBoolean() ? ServerSettingsFeature.Access.FILES : ServerSettingsFeature.Access.NONE;
    }
    @Override public ServerConfigurationTarget configurationTarget(Object target) { return target instanceof RemoteServerConfigurationTarget value ? value : original; }
    @Override public ServerConfigurationTarget copyConfigurationTarget(Object target, String name) { return ((RemoteServerConfigurationTarget) configurationTarget(target)).copy(name); }
    @Override public Async<List<String>> listInstanceFiles(Object target) { return files.ls(RemotePath.root()).thenApply(values -> values.stream().filter(value -> !value.isDirectory()).map(value -> value.path().fileName()).toList()); }

    @Override public Async<Void> loadInstanceProperties(Object value, boolean remote) {
        RemoteServerConfigurationTarget target = (RemoteServerConfigurationTarget) value;
        RemotePath path = RemotePath.of("/server.properties");
        Async<String> propertiesText = documents instanceof MinecraftGuestSettings
                ? documents.read(ServerSettingsDocumentDataController.SERVER_PROPERTIES_PATH).thenApply(ServerSettingsDocumentStore.Document::content)
                : files.exists(path).thenCompose(exists -> exists ? files.read(path) : Async.completed(""));
        return propertiesText.thenAccept(content -> {
            Properties properties = new Properties();
            try { properties.load(new StringReader(content)); }
            catch (Exception failure) { throw new IllegalArgumentException("Server Properties Are Invalid", failure); }
            target.replaceProperties(properties.entrySet().stream().collect(Collectors.toMap(entry -> entry.getKey().toString(), entry -> entry.getValue().toString())));
        });
    }

    static ServerSettingsDocumentStore sharedDocuments(CollaborationGuestTarget guest) {
        Map<String, CollaborationFileSystem.Document> fileVersions = new LinkedHashMap<>();
        return new ServerSettingsDocumentStore() {
            public boolean editable(String file) {
                return guest.files().operationCapability(CapabilityIds.WRITE, List.of(), path(file)).available();
            }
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
        var token = guest == null ? null : guest.reSyncConnection(client.getFlowManager());
        String serverId = guest == null ? server.identifier : guest.id();
        String id = token == null ? serverId : token.serverId();
        var catalogs = client.getComposition().serverSettingsCatalogService();
        var view = catalogs == null ? null : catalogs.open(id, token == null ? 0 : token.generation(), target.version());
        ServerSettingsSnapshot visible = documents instanceof MinecraftGuestSettings minecraft ? minecraft.visible(packs) : packs;
        return new ServerSettingsDocumentDataController(target, visible, documents, PortableYaml::parse,
                view, ScreenManager.getInstance()::execute);
    }

    @Override public Async<Void> applyInstanceEdit(Object current, Object template, String name, boolean repair, boolean reinstall,
                                                  Notification notification, ServerSettingsDataController documents) {
        RemoteServerConfigurationTarget target = (RemoteServerConfigurationTarget) template;
        target.name(name);
        JsonObject arguments = new JsonObject();
        arguments.add("expected", expected.deepCopy());
        if (!expectedRevision.isBlank()) arguments.addProperty("expectedRevision", expectedRevision);
        JsonObject draft = CollaborationSettingsData.values(target);
        JsonObject values = draft.deepCopy();
        if (!reinstall) {
            for (String key : List.of("version", "software", "build", "loader", "loaderVersion")) values.add(key, expected.get(key).deepCopy());
        }
        arguments.add("values", values);
        arguments.addProperty("repair", repair && (reinstall || CollaborationSettingsData.launchChanged(expected, values)));
        arguments.addProperty("reinstall", reinstall);
        if (this.documents instanceof MinecraftGuestSettings
                && expected.equals(values) && !arguments.get("repair").getAsBoolean() && !reinstall) return documents.save(target);
        return request.apply("settings.save", arguments).thenCompose(result -> {
            expected = result.getAsJsonObject("values").deepCopy();
            if (result.has("revision")) expectedRevision = result.get("revision").getAsString();
            snapshot.add("values", expected.deepCopy());
            if (result.has("revision")) snapshot.add("revision", result.get("revision"));
            for (String key : List.of("runtimes", "memory", "minimumJava", "maximumJava")) {
                if (result.has(key)) snapshot.add(key, result.get(key).deepCopy());
            }
            CollaborationSettingsData.apply(original, expected);
            rebase(target, draft, expected);
            return documents.save(target).thenRun(() -> {
                if (directBackups != null && directBackups.available()) directBackups.load();
            });
        });
    }

    private static void rebase(RemoteServerConfigurationTarget target, JsonObject submitted, JsonObject accepted) {
        JsonObject current = CollaborationSettingsData.values(target);
        for (var entry : submitted.entrySet()) {
            String key = entry.getKey();
            if ("settings".equals(key)) {
                JsonObject settings = current.getAsJsonObject(key);
                JsonObject returned = accepted.getAsJsonObject(key);
                for (var setting : entry.getValue().getAsJsonObject().entrySet()) {
                    String name = setting.getKey();
                    if (Objects.equals(settings.get(name), setting.getValue()) && returned.has(name)) settings.add(name, returned.get(name).deepCopy());
                    else if ("jvmArgs".equals(name) && settings.has(name) && returned.has(name)) {
                        settings.addProperty(name, rebaseArguments(settings.get(name).getAsString(), setting.getValue().getAsString(), returned.get(name).getAsString()));
                    }
                }
            } else if (Objects.equals(current.get(key), entry.getValue()) && accepted.has(key)) {
                current.add(key, accepted.get(key).deepCopy());
            }
        }
        CollaborationSettingsData.apply(target, current);
    }

    private static String rebaseArguments(String current, String submitted, String accepted) {
        List<String> before = arguments(submitted);
        List<String> after = arguments(accepted);
        if (before.size() != after.size()) return current;
        Map<String, String> replacements = new LinkedHashMap<>();
        for (int index = 0; index < before.size(); index++) {
            if (!before.get(index).equals(after.get(index))) replacements.put(before.get(index), after.get(index));
        }
        StringBuilder result = new StringBuilder(current.length());
        for (int offset = 0; offset < current.length();) {
            if (Character.isWhitespace(current.charAt(offset))) {
                result.append(current.charAt(offset++));
            } else {
                int end = argumentEnd(current, offset);
                String argument = current.substring(offset, end);
                result.append(replacements.getOrDefault(argument, argument));
                offset = end;
            }
        }
        return result.toString();
    }

    private static List<String> arguments(String value) {
        List<String> result = new ArrayList<>();
        for (int offset = 0; offset < value.length();) {
            if (Character.isWhitespace(value.charAt(offset))) offset++;
            else {
                int end = argumentEnd(value, offset);
                result.add(value.substring(offset, end));
                offset = end;
            }
        }
        return result;
    }

    private static int argumentEnd(String value, int start) {
        char quote = 0;
        boolean escaped = false;
        int end = start;
        while (end < value.length()) {
            char character = value.charAt(end);
            if (escaped) escaped = false;
            else if (character == '\\') escaped = true;
            else if (quote != 0) { if (character == quote) quote = 0; }
            else if (character == '\'' || character == '"') quote = character;
            else if (Character.isWhitespace(character)) break;
            end++;
        }
        return end;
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
            public boolean remote() { return guest == null || !snapshot.get("local").getAsBoolean(); }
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
                return request.apply("settings.read", arguments).thenAccept(result -> {
                    for (String key : List.of("runtimes", "memory", "minimumJava", "maximumJava")) if (result.has(key)) snapshot.add(key, result.get(key));
                });
            }
            public SettingsActionCapability manualRuntimePath() {
                return SettingsActionCapability.unavailable("settings.java-path", "Choose A Runtime Supplied By The Host. Shared Sessions Cannot Enter Host Filesystem Paths");
            }
            public int minimumJavaVersion(String version) { return currentVersion(version) && snapshot.has("minimumJava") ? snapshot.get("minimumJava").getAsInt() : 0; }
            public int maximumJavaVersion(String version) { return currentVersion(version) && snapshot.has("maximumJava") ? snapshot.get("maximumJava").getAsInt() : 0; }
            private boolean currentVersion(String version) { return Objects.equals(version, snapshot.getAsJsonObject("values").get("version").getAsString()); }
        };
        ServerExtraSettingsController.DocumentAccess access = new ServerExtraSettingsController.DocumentAccess() {
            public Async<String> read(String file) { return documents.read(file).thenApply(ServerSettingsDocumentStore.Document::content); }
            public Async<Void> write(String file, String content) { return documents.write(file, content); }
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
            public boolean managesLauncher() { return guest == null || !guest.pluginController(); }
            public VersionSettingsTarget versionTarget() { return target; }
            public VersionSettingsCatalog versionCatalog() { return new CollaborationVersionCatalog(arguments -> request.apply("settings.read", arguments)); }
            public ModpackSettingsTarget modpackTarget() { return target; }
            public ModpackSettingsTarget managedModpackTarget() { return original; }
            public ModpackSettingsProvider modpackProvider() {
                ContentResourceUi resources = modpackResources();
                return resources == null ? null : resources.modpacks(resources::unlockPack);
            }
            public SettingsActionCapability modpackCapability() {
                if (modpackResources() != null) return SettingsActionCapability.supported("settings.modpack");
                return SettingsActionCapability.unavailable("settings.modpack", guest == null ? "Controller Modpack Management Is Unavailable"
                        : guest.capabilities().action("content.inventory").available() ? "A Resource Marketplace Is Required To Manage Modpacks"
                        : guest.capabilities().action("content.inventory").detail());
            }
            private ContentResourceUi modpackResources() {
                if (guest == null) {
                    ContentResourceUi resources = delegate.sshResources(server);
                    return supportsPackInventory(resources) ? resources : null;
                }
                return guest.controllerAvailable() && guest.capabilities().action("content.inventory").available()
                        && delegate.resourceSearchMarketplace(guest.view()) instanceof ResourceMarketplaceProviderAdapter marketplace ? guest.resources(marketplace) : null;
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
            public AsyncServerScheduleFeature scheduleProvider() { return guest == null ? delegate.sshSchedules(server) : schedules(); }
            public BackupSettingsProvider backupProvider() {
                if (guest != null) return new CollaborationBackups(guest, target, snapshot);
                directBackups = delegate.sshBackups(server, target);
                return directBackups;
            }
            public PortManagementSettingsProvider portProvider() { return PortManagementSettingsProvider.unavailable("The Host Does Not Expose Port Allocation Management To Shared Sessions. Edit The Server Port In Server Properties"); }
            public SubuserSettingsProvider subuserProvider() { return guest == null ? null : new CollaborationSubusers(); }
            public ServerCollaborationSettingsProvider collaborationSettingsProvider() {
                if (guest == null) return delegate.collaborationSettings(server);
                CollaborationComposition collaboration = client.collaboration();
                if (guest.pluginController() && collaboration != null) return collaboration.pluginOwnerSettings(guest, current);
                return ServerCollaborationSettingsProvider.unavailable("The Owner Manages Host Sharing And Runtime Approvals. Manage Server Access With Friends And Teams Below");
            }
            public PlayerActionsFileProvider playerActionsFileProvider() {
                return new PlayerActionsFileProvider() {
                    public boolean available() { return playerActionsCapability().available(); }
                    public String reason() { return playerActionsCapability().detail(); }
                    public Async<String> read() {
                        return documents.read("Remotely/player-actions.json").thenApply(ServerSettingsDocumentStore.Document::content)
                                .whenComplete((content, failure) -> {
                                    if (failure != null && current.getAsBoolean() && available()) application().execute(() -> new Notification.Builder().message("Player Actions Could Not Load")
                                            .description(NotificationDetails.describe(failure)).cause(failure).type(Notification.Type.ERROR).build());
                                });
                    }
                    public Async<Void> write(String content) {
                        return files.exists(RemotePath.of("/Remotely")).thenCompose(exists -> exists ? Async.completed(null) : files.createDirectory(RemotePath.of("/Remotely")))
                                .thenCompose(ignored -> documents.write("Remotely/player-actions.json", content));
                    }
                };
            }
            public ServerLiveSettingsProvider liveSettingsProvider() { return guest == null ? delegate.controllerLiveSettings(server) : new ReSyncServerLiveSettingsProvider(client.getFlowManager(), guest::reSyncServerId,
                    owner -> Objects.equals(owner, guest.reSyncConnection(client.getFlowManager()))) {
                @Override public void connect() {
                    if (connected()) { super.connect(); return; }
                    CollaborationReSyncTransport.open(guest, client.getFlowManager(), client.getComposition().scheduler())
                            .exceptionally(failure -> { new Notification.Builder().message("ReSync Connection Failed").description(NotificationDetails.describe(failure)).cause(failure).type(Notification.Type.ERROR).build(); return null; });
                }
            }; }
            public ServerExtraSettingsController.DocumentAccess documentAccess() { return access; }
        };
        ConfigurationUi ui = ServerConfigurationUiComposition.create(owner, state, data, variables, extra, reload, allow, "", platform);
        if (guest == null) return ui;
        if (!guest.controllerAvailable() || !guest.capabilities().action("proxy.status").available()) return ui;
        Map<String, Supplier<List<Setting>>> settings = new LinkedHashMap<>(ui.settings());
        ControllerProxySettings proxy = guest.proxySettings();
        settings.put("ReProxy", proxy::settings);
        return new ConfigurationUi(settings, () -> { proxy.pause(); ui.cleanup().run(); }, ui.title(), ui.planName(), ui.subdomain(),
                ui.customPlan(), ui.localLocation(), ui.poolResources(), ui.startupLoaded(), ui.reProxyAddress());
    }

    private CapabilityDescriptor playerActionsCapability() {
        if (guest != null && guest.pluginController()) {
            CapabilityDescriptor custom = guest.capabilities().action("players.custom-actions");
            if (!custom.available()) return custom;
        }
        RemotePath path = RemotePath.of("/Remotely/player-actions.json");
        CapabilityDescriptor read = files.operationCapability(guest == null ? CapabilityIds.FILES : CapabilityIds.DOWNLOAD, List.of(path), null);
        return read.available() ? files.operationCapability(CapabilityIds.WRITE, List.of(path), null) : read;
    }

    private AsyncServerScheduleFeature schedules() {
        return new AsyncServerScheduleFeature() {
            public ServerScheduleModels.Capabilities scheduleCapabilities() {
                CapabilityDescriptor capability = guest.capabilities().action("schedules.snapshot");
                if (!guest.controllerAvailable() || !capability.available()) return ServerScheduleModels.Capabilities.unavailable(capability.detail());
                ServerScheduleModels.Capabilities source = guest.schedules().scheduleCapabilities();
                return new ServerScheduleModels.Capabilities(source.available(), source.reason(), source.durability(), source.oneTime(), source.cron(),
                        source.timeZone(), source.backup() && guest.capabilities().action("backup.create").available(),
                        source.runNow() && guest.capabilities().action("schedules.run").available(), source.seconds(), source.retention());
            }
            public Async<List<ServerScheduleModels.Schedule>> listSchedules() { return call("schedules.snapshot", () -> guest.schedules().listSchedules()); }
            public Async<ServerScheduleModels.Schedule> createSchedule(ServerScheduleModels.Mutation value, String key) { return call("schedules.create", () -> guest.schedules().createSchedule(value, key)); }
            public Async<ServerScheduleModels.Schedule> updateSchedule(String id, ServerScheduleModels.Mutation value, String expected, String key) { return call("schedules.update", () -> guest.schedules().updateSchedule(id, value, expected, key)); }
            public Async<Void> deleteSchedule(String id, String expected, String key) { return call("schedules.delete", () -> guest.schedules().deleteSchedule(id, expected, key)); }
            public Async<ServerScheduleModels.Run> runSchedule(String id, String key) { return call("schedules.run", () -> guest.schedules().runSchedule(id, key)); }
            private <T> Async<T> call(String action, Supplier<Async<T>> request) {
                CapabilityDescriptor capability = guest.capabilities().action(action);
                if (!guest.controllerAvailable() || !capability.available()) return Async.failed(new SecurityException(capability.detail()));
                return guest.controller().ready().thenCompose(ignored -> request.get());
            }
        };
    }

    private final class CollaborationSubusers implements SubuserSettingsProvider {
        public String collaborationResourceId() { return guest.id(); }
        public boolean available() { return guest.controllerAvailable() && "PROVIDER".equals(snapshot.has("subuserKind") ? snapshot.get("subuserKind").getAsString() : "")
                && guest.capabilities().action("subuser.list").available(); }
        public String unavailableReason() { return snapshot.has("subuserReason") && !snapshot.get("subuserReason").getAsString().isBlank()
                ? snapshot.get("subuserReason").getAsString() : guest.capabilities().action("subuser.list").detail(); }
        public Async<List<ServerModels.Subuser>> getSubusers() { return call("subuser.list", () -> guest.settings().subusers()).thenApply(value -> value.values().stream().map(CollaborationSettings::subuser).toList()); }
        public Async<ServerModels.SystemPermissions> getSystemPermissions() {
            if (guest.pluginController() || snapshot.has("subuserKind") && "SHARED".equals(snapshot.get("subuserKind").getAsString())) {
                return Async.completed(SubuserSettingsProvider.sharedPermissions());
            }
            return call("subuser.permissions", () -> guest.settings().permissions()).thenApply(value -> {
                ServerModels.SystemPermissions result = new ServerModels.SystemPermissions();
                Map<String, ServerModels.PermissionCategory> categories = new LinkedHashMap<>();
                value.categories().forEach((key, category) -> {
                    ServerModels.PermissionCategory item = new ServerModels.PermissionCategory();
                    item.description = category.description();
                    item.keys = category.keys();
                    categories.put(key, item);
                });
                result.permissions = Map.copyOf(categories);
                return result;
            });
        }
        public Async<ServerModels.Subuser> createSubuser(String email, List<String> permissions) {
            return call("subuser.create", () -> guest.settings().createSubuser(UUID.randomUUID().toString(), new ControllerSettingsModels.CreateSubuser(email, permissions)))
                    .thenCompose(value -> committed(value.operation()).thenApply(ignored -> subuser(value.value())));
        }
        public Async<ServerModels.Subuser> updateSubuser(String id, List<String> permissions) {
            return call("subuser.update", () -> guest.settings().updateSubuser(UUID.randomUUID().toString(), new ControllerSettingsModels.UpdateSubuser(id, permissions)))
                    .thenCompose(value -> committed(value.operation()).thenApply(ignored -> subuser(value.value())));
        }
        public Async<Void> deleteSubuser(String id) { return call("subuser.delete", () -> guest.settings().deleteSubuser(UUID.randomUUID().toString(), id)).thenCompose(this::committed); }
        public Async<List<ServerModels.ReStudioUserInfo>> searchUsers(String query) {
            return call("subuser.search", () -> guest.settings().searchUsers(query)).thenApply(value -> value.values().stream().map(CollaborationSettings::user).toList());
        }
        private <T> Async<T> call(String action, Supplier<Async<T>> request) {
            if (!guest.controllerAvailable() || !"PROVIDER".equals(snapshot.has("subuserKind") ? snapshot.get("subuserKind").getAsString() : "")
                    || !guest.capabilities().action(action).available()) return Async.failed(new SecurityException(guest.capabilities().action(action).detail()));
            return guest.controller().ready().thenCompose(ignored -> request.get());
        }
        private Async<Void> committed(ControllerOperation operation) {
            return guest.operations().await(operation.scope(), operation, new ControllerRequest(operation.scope().requestNamespace(), operation.id()), ignored -> {}).thenApply(value -> {
                if (value.state() != ControllerOperation.State.SUCCEEDED) throw new IllegalStateException(value.detail());
                return null;
            });
        }
    }

    private static ServerModels.ReStudioUserInfo user(ControllerSettingsModels.User value) {
        if (value == null) return null;
        ServerModels.ReStudioUserInfo result = new ServerModels.ReStudioUserInfo();
        result.id = value.id();
        result.username = value.username();
        result.displayName = value.displayName();
        result.avatarUrl = value.avatarUrl();
        return result;
    }

    private static ServerModels.Subuser subuser(ControllerSettingsModels.Subuser value) {
        if (value == null) return null;
        ServerModels.Subuser result = new ServerModels.Subuser();
        result.uuid = value.id();
        result.username = value.username();
        result.email = value.email();
        result.image = value.image();
        result.twoFactorEnabled = value.twoFactorEnabled();
        result.permissions = value.permissions();
        result.createdAt = value.createdAt();
        result.restudioUser = user(value.user());
        return result;
    }
}
