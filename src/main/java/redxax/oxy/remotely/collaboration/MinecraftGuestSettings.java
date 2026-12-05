package redxax.oxy.remotely.collaboration;

import com.google.gson.JsonObject;
import redxax.oxy.remotely.host.ApplicationHost;
import redxax.oxy.remotely.settings.server.PortableYaml;
import redxax.oxy.remotely.settings.server.ServerSettingsDocument;
import redxax.oxy.remotely.settings.server.ServerSettingsPack;
import redxax.oxy.remotely.settings.server.ServerSettingsSnapshot;
import redxax.oxy.remotely.ui.server.RemoteServerConfigurationTarget;
import redxax.oxy.remotely.ui.server.ServerConfigurationTarget;
import redxax.oxy.remotely.ui.server.ServerScreenHost;
import redxax.oxy.remotely.ui.settings.data.ServerSettingsDataController;
import redxax.oxy.remotely.ui.settings.data.ServerSettingsDocumentDataController;
import redxax.oxy.remotely.ui.settings.data.ServerSettingsDocumentStore;
import restudio.rebase.backend.CapabilityIds;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.backend.feature.ServerSettingsFeature;
import restudio.rebase.settings.MinecraftPropertySettings;
import restudio.rebase.settings.MinecraftPropertySettings.Projection;
import restudio.rescreen.platform.Async;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.util.Notification;

import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

final class MinecraftGuestSettings implements ServerScreenHost, ServerSettingsDocumentStore {
    private static final String PROPERTIES = ServerSettingsDocumentDataController.SERVER_PROPERTIES_PATH;
    private final ServerScreenHost host;
    private final CollaborationGuestTarget guest;
    private final ServerSettingsDocumentStore files;
    private final RemoteServerConfigurationTarget original;
    private volatile Projection startup;
    private boolean prefetched = true;
    private RemoteServerConfigurationTarget draft;

    MinecraftGuestSettings(ServerScreenHost host, CollaborationGuestTarget guest, JsonObject snapshot) {
        this.host = host;
        this.guest = guest;
        files = CollaborationSettings.sharedDocuments(guest);
        original = new RemoteServerConfigurationTarget(guest.view());
        startup = MinecraftPropertySettings.projection(snapshot);
    }

    RemoteServerConfigurationTarget original() { return original; }

    private boolean available(String action) {
        return guest.active() && host.collaborationGuest(guest.view()) == guest && guest.capabilities().action(action).available();
    }

    @Override public ApplicationHost application() { return host.application(); }
    @Override public CollaborationGuestTarget collaborationGuest(Object target) {
        return guest.active() && target != null && (target == guest || target == guest.view() || target == original || target == draft) ? guest : null;
    }
    @Override public ServerConfigurationTarget configurationTarget(Object target) {
        return collaborationGuest(target) == null ? ServerScreenHost.super.configurationTarget(target) : target == draft ? draft : original;
    }
    @Override public ServerConfigurationTarget copyConfigurationTarget(Object target, String name) {
        if (target != original) throw new IllegalArgumentException("Invalid Minecraft Settings Target");
        draft = original.copy(name);
        return draft;
    }
    @Override public ServerSettingsFeature.Access configurationAccess(Object target) {
        return collaborationGuest(target) != null && available(MinecraftPropertySettings.READ) ? ServerSettingsFeature.Access.FILES : ServerSettingsFeature.Access.NONE;
    }
    @Override public boolean usesInstanceMetadataReloads() { return false; }

    @Override public ServerSettingsDataController createServerSettingsController(Object target, ServerSettingsSnapshot snapshot) {
        return new ServerSettingsDocumentDataController((RemoteServerConfigurationTarget) target, visible(snapshot), this, PortableYaml::parse,
                null, ScreenManager.getInstance()::execute);
    }

    ServerSettingsSnapshot visible(ServerSettingsSnapshot snapshot) {
        List<ServerSettingsPack> packs = new ArrayList<>();
        for (ServerSettingsPack pack : snapshot.packs()) {
            List<ServerSettingsDocument> documents = new ArrayList<>();
            for (ServerSettingsDocument document : pack.documents()) {
                String path = document.relativePath();
                if (PROPERTIES.equals(path)) {
                    var fields = document.fields().stream().filter(field -> startup.values().containsKey(field.key())).toList();
                    if (!fields.isEmpty()) documents.add(new ServerSettingsDocument(path, document.format(), document.required(), false, fields));
                } else if (readable(path)) {
                    documents.add(new ServerSettingsDocument(path, document.format(), document.required(), false, document.fields()));
                }
            }
            if (!documents.isEmpty()) packs.add(new ServerSettingsPack(pack.id(), pack.name(), pack.description(), pack.priority(), pack.applicableSoftwareIds(), documents));
        }
        return new ServerSettingsSnapshot(packs);
    }

    @Override public Async<Void> applyInstanceEdit(Object current, Object template, String name, boolean repair, boolean reinstall,
                                                  Notification notification, ServerSettingsDataController documents) {
        if (configurationAccess(current) == ServerSettingsFeature.Access.NONE) return Async.failed(new SecurityException("Server Settings Access Ended"));
        return documents.save(template);
    }

    private boolean readable(String path) {
        return available("file.read") && guest.files().operationCapability(CapabilityIds.DOWNLOAD, List.of(RemotePath.of("/" + path)), null).available();
    }

    @Override public boolean editable(String path) {
        return PROPERTIES.equals(path) ? available(MinecraftPropertySettings.READ) && available(MinecraftPropertySettings.SAVE)
                : readable(path) && files.editable(path);
    }

    @Override public Async<Document> read(String path) {
        if (!PROPERTIES.equals(path)) return readable(path) ? files.read(path) : Async.completed(Document.missing());
        if (!available(MinecraftPropertySettings.READ)) return Async.failed(new SecurityException("Minecraft Settings Access Ended"));
        if (prefetched) {
            prefetched = false;
            return Async.completed(document(startup));
        }
        return guest.request(MinecraftPropertySettings.READ, "/", new JsonObject()).thenApply(result -> {
            startup = MinecraftPropertySettings.projection(result);
            return document(startup);
        });
    }

    @Override public Async<Void> write(String path, String content) {
        if (!editable(path)) return Async.failed(new SecurityException("Editing Server Settings Is Unavailable"));
        if (!PROPERTIES.equals(path)) return files.write(path, content);
        try {
            Projection baseline = startup;
            Properties updated = new Properties();
            updated.load(new StringReader(content));
            if (!updated.stringPropertyNames().equals(baseline.values().keySet())) throw new IllegalArgumentException("Server Properties Update Is Invalid");
            JsonObject changes = new JsonObject();
            baseline.values().forEach((key, previous) -> {
                String value = updated.getProperty(key);
                if (!value.equals(previous)) changes.addProperty(key, MinecraftPropertySettings.normalize(key, value));
            });
            if (changes.isEmpty()) return Async.completed(null);
            JsonObject arguments = new JsonObject();
            arguments.addProperty("revision", baseline.revision());
            arguments.add("changes", changes);
            return guest.request(MinecraftPropertySettings.SAVE, "/", arguments).thenAccept(result -> startup = MinecraftPropertySettings.projection(result));
        } catch (IOException | RuntimeException failure) {
            return Async.failed(failure);
        }
    }

    @Override public Async<List<Entry>> list(String path) {
        return available("file.list") ? files.list(path) : Async.completed(List.of());
    }

    private static Document document(Projection projection) {
        StringBuilder text = new StringBuilder();
        projection.values().forEach((key, value) -> text.append(key).append('=')
                .append(ServerSettingsDocumentDataController.escapePropertyValue(value)).append('\n'));
        return new Document(true, text.toString());
    }
}
