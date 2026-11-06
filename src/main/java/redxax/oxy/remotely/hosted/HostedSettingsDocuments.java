package redxax.oxy.remotely.hosted;

import redxax.oxy.remotely.metadata.catalog.ServerSettingsCatalogService;
import redxax.oxy.remotely.settings.server.BundledServerSettingsRegistry;
import redxax.oxy.remotely.settings.server.PortableYaml;
import redxax.oxy.remotely.settings.server.PortableYamlServerSettingsMetadataParser;
import redxax.oxy.remotely.settings.server.ServerSettingsRegistry;
import redxax.oxy.remotely.ui.settings.controllers.ServerExtraSettingsController;
import redxax.oxy.remotely.ui.settings.data.ServerSettingsDataController;
import redxax.oxy.remotely.ui.settings.data.ServerSettingsDocumentDataController;
import redxax.oxy.remotely.ui.settings.data.ServerSettingsDocumentStore;
import redxax.oxy.remotely.ui.settings.data.ServerSettingsDocumentStore.Document;
import redxax.oxy.remotely.ui.settings.data.ServerSettingsDocumentStore.Entry;
import redxax.oxy.remotely.ui.settings.data.ServerSettingsDocumentTarget;
import restudio.rescreen.platform.Async;

import java.util.List;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;

public final class HostedSettingsDocuments implements ServerExtraSettingsController.DocumentAccess {
    private final Function<String, Async<String>> read;
    private final BiFunction<String, String, Async<Void>> write;
    private final Function<String, Async<List<Entry>>> list;
    private final ServerSettingsDocumentStore store = new ServerSettingsDocumentStore() {
        @Override public Async<Document> read(String path) {
            return HostedSettingsDocuments.this.read(path).thenApply(content -> content == null ? Document.missing() : new Document(true, content));
        }
        @Override public Async<Void> write(String path, String content) { return HostedSettingsDocuments.this.write(path, content); }
        @Override public Async<List<Entry>> list(String path) { return HostedSettingsDocuments.this.list.apply(directory(path)); }
    };

    public HostedSettingsDocuments(Function<String, Async<String>> read, BiFunction<String, String, Async<Void>> write,
                                   Function<String, Async<List<Entry>>> list) {
        this.read = Objects.requireNonNull(read);
        this.write = Objects.requireNonNull(write);
        this.list = Objects.requireNonNull(list);
    }

    public static HostedSettingsDocuments fresh() {
        return new HostedSettingsDocuments(path -> Async.completed(null),
                (path, content) -> Async.failed(new IllegalStateException("New Server Settings Must Be Included In Creation")),
                path -> Async.completed(List.of()));
    }

    @Override public Async<String> read(String path) { return read.apply(path); }
    @Override public Async<Void> write(String path, String content) { return write.apply(path, content); }
    @Override public Async<Void> write(String path, String expected, String content) {
        return read(path).thenCompose(current -> Objects.equals(current, expected) ? write(path, content)
                : Async.failed(new IllegalStateException("Configuration File Changed. Reopen It And Try Again")));
    }

    public ServerSettingsDataController controller(ServerSettingsDocumentTarget target, ServerSettingsCatalogService.View catalogs,
                                                   Consumer<Runnable> scheduler) {
        ServerSettingsRegistry registry = ServerSettingsRegistry.getInstance();
        if (registry.snapshot().packs().isEmpty()) BundledServerSettingsRegistry.loadInto(registry, new PortableYamlServerSettingsMetadataParser());
        return new ServerSettingsDocumentDataController(target, registry.snapshot(target), store, PortableYaml::parse, catalogs, scheduler);
    }

    private static String directory(String path) { return path == null || path.isBlank() || path.equals(".") ? "/" : path; }
}
