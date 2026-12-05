package redxax.oxy.remotely.ssh;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import redxax.oxy.remotely.ssh.SshHostServers.Source;
import redxax.oxy.remotely.ui.server.RemoteServerConfigurationTarget;
import restudio.rebase.collaboration.CollaborationControllerCodecs;
import restudio.rebase.collaboration.CollaborationControllerRoutes;
import restudio.rebase.collaboration.CollaborationControllerRoutes.Route;
import restudio.rebase.collaboration.CollaborationControllerWire;
import restudio.rebase.config.RebaseConfigStore;
import restudio.rebase.content.ContentClient;
import restudio.rebase.content.ContentModels;
import restudio.rebase.content.ContentResourceContainerProvider.Lease;
import restudio.rebase.content.ContentResourceUi;
import restudio.rebase.content.ContentService;
import restudio.rebase.controller.ControllerCall;
import restudio.rebase.controller.ControllerCatalogue;
import restudio.rebase.controller.ControllerCodecs;
import restudio.rebase.controller.ControllerOperation;
import restudio.rebase.controller.ControllerOperations;
import restudio.rebase.controller.ControllerTransport;
import restudio.rebase.resource.marketplace.ResourceMarketplaceProviderAdapter;
import restudio.rebase.restudio.api.models.ServerModels.ClientServerView;
import restudio.rebase.ui.screens.resources.ResourceForwarding;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.KeyValueStore;
import restudio.rescreen.platform.TaskScheduler;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

public final class SshHostResources implements ControllerTransport, AutoCloseable {
    private static final String FEATURE = ContentService.FEATURE;
    private static final String ROOT = "/controller/features/" + FEATURE + "/";
    private static final String OPERATION = "controller." + FEATURE + ".";
    private static final ControllerCodecs CODECS = CollaborationControllerCodecs.create();
    private static final CollaborationControllerWire WIRE = new CollaborationControllerWire(CODECS);
    private static final Map<String, Route<?, ?>> ACTIONS = routes(Route::action);
    private static final Map<String, Route<?, ?>> PATHS = routes(Route::endpoint);

    public static final class Slot implements AutoCloseable {
        private SshHostResources resources;
        private boolean closed;

        public synchronized ContentResourceUi get(Supplier<SshHostResources> create) {
            if (closed) return null;
            if (resources == null) resources = create.get();
            return resources.ui;
        }

        @Override public synchronized void close() {
            closed = true;
            if (resources != null) resources.close();
            resources = null;
        }
    }

    private final Supplier<Source> current;
    private final Supplier<Async<Void>> refresh;
    private final ControllerOperations operations;
    private final ContentResourceUi ui;

    public SshHostResources(ClientServerView view, Supplier<Source> current, ControllerOperations.Reader receipts,
                            TaskScheduler scheduler, ResourceMarketplaceProviderAdapter marketplace, KeyValueStore preferences,
                            RebaseConfigStore settings, Supplier<Async<Void>> refresh) {
        this.current = current;
        this.refresh = refresh;
        operations = new ControllerOperations(receipts, scheduler, () -> current.get() != null);
        ui = new ContentResourceUi(view, new ContentClient(this), this::lease, operations, marketplace, this::allows,
                () -> view.version, () -> view.software == null || view.software.isBlank() ? view.loader : view.software,
                ResourceForwarding.none(), preferences, settings, changed -> {
                    Duration period = Duration.ofSeconds(5);
                    return scheduler.scheduleAtFixedRate(() -> { if (current.get() != null) changed.run(); }, period, period)::cancel;
                },
                () -> source().catalogue().get().thenAccept(SshHostResources::inventory), refresh);
        ui.provider().addResourceSnapshotListener(items -> {
            if (current.get() != null) RemoteServerConfigurationTarget.projectModpack(view, items);
        });
    }

    private static Map<String, Route<?, ?>> routes(Function<Route<?, ?>, String> key) {
        Map<String, Route<?, ?>> routes = new LinkedHashMap<>();
        CollaborationControllerRoutes.all().stream().filter(route -> FEATURE.equals(route.feature())).forEach(route -> routes.put(key.apply(route), route));
        return Map.copyOf(routes);
    }

    private Source source() {
        Source source = current.get();
        if (source == null) throw new Async.Cancellation();
        return source;
    }

    private boolean allows(String action) {
        Source source = current.get();
        Route<?, ?> route = ACTIONS.get(action);
        if (source == null || route == null) return false;
        ControllerCatalogue catalogue = source.known().get();
        if (catalogue == null) return false;
        var entry = SshHostServers.operation(catalogue, OPERATION + route.path());
        return entry != null && (route.output() != ControllerOperation.class || SshHostServers.operation(catalogue, OPERATION + "outcome") != null);
    }

    private static ControllerCatalogue.Entry inventory(ControllerCatalogue catalogue) {
        var entry = catalogue == null ? null : SshHostServers.operation(catalogue, OPERATION + "inventory");
        if (entry == null) throw new UnsupportedOperationException("Controller Resources Are Unavailable");
        return entry;
    }

    private Lease lease() {
        Source source = source();
        return new Lease(new ContentModels.Target(source.binding(), ContentModels.Namespace.SERVER), inventory(source.known().get()).revision());
    }

    @Override public <T> Async<T> get(String path, Class<T> result) {
        return Async.failed(new UnsupportedOperationException("Controller Resource Request Is Unavailable"));
    }

    @Override public <Q, T> Async<T> post(String path, Q request, Class<T> result) { return read(path, request, result); }

    @Override public <Q, T> Async<T> read(String path, Q request, Class<T> result) {
        if (!(request instanceof ControllerCall<?> call)) return Async.failed(new IllegalArgumentException("Controller Resource Request Is Invalid"));
        if ((ROOT + "outcome").equals(path) && call.input() instanceof ContentModels.OperationRequest input && result == ContentModels.Outcome.class) {
            JsonElement encoded = CODECS.require(ContentModels.OperationRequest.class).encode(input);
            return invoke("outcome", call, encoded, result, true).exceptionallyCompose(failure -> {
                Source target = current.get();
                if (failure instanceof Async.Cancellation || target == null || !call.binding().sameOwner(target.binding())) return Async.failed(failure);
                return refresh.get().thenCompose(ignored -> invoke("outcome", call, encoded, result, true));
            });
        }
        Route<?, ?> route = PATHS.get(path);
        if (route == null || route.output() != result) return Async.failed(new UnsupportedOperationException("Controller Resource Request Is Unavailable"));
        return route(route, call, result);
    }

    private <T> Async<T> route(Route<?, ?> route, ControllerCall<?> call, Class<T> result) {
        return invoke(route.path(), call, WIRE.publicInput(route, call.input()), result, false);
    }

    private <T> Async<T> invoke(String path, ControllerCall<?> selection, JsonElement input, Class<T> result, boolean receipt) {
        Source source = source();
        boolean matches = receipt ? source.binding().sameOwner(selection.binding()) : source.binding().equals(selection.binding());
        if (!matches || !selection.scope().requestNamespace().equals(selection.request().namespace())) {
            return Async.failed(new SecurityException("The Selected Controller Server Changed"));
        }
        return source.catalogue().get().thenCompose(catalogue -> {
            String id = OPERATION + path;
            var entry = SshHostServers.operation(catalogue, id);
            if (entry == null) return Async.failed(new UnsupportedOperationException("Controller Resource Operation Is Unavailable"));
            if (!source.binding().equals(catalogue.binding()) || !receipt && !selection.revision().equals(entry.revision())) {
                return Async.failed(new SecurityException("The Controller Resource Capability Changed"));
            }
            if (input.isJsonObject() && input.getAsJsonObject().has("preview")
                    && !entry.descriptor().capability().inputSchema().schema().getAsJsonObject("properties").has("preview")) {
                input.getAsJsonObject().remove("preview");
            }
            return source.invoke().apply(SshHostServers.call(catalogue, entry, id, selection.request(), input)).thenApply(response -> {
                if (!source.binding().equals(source().binding())) throw new SecurityException("The Selected Controller Server Changed");
                JsonElement value = response.value();
                if (result == ContentModels.Inventory.class) value = inventoryTree(value);
                if (result == ContentModels.UpdatesResult.class && value.isJsonObject() && !value.getAsJsonObject().has("unchecked")) {
                    value.getAsJsonObject().add("unchecked", new JsonArray());
                }
                return CODECS.require(result).decode(value);
            });
        });
    }

    private static JsonElement inventoryTree(JsonElement value) {
        JsonObject inventory = value.getAsJsonObject();
        if (!inventory.has("failures")) inventory.add("failures", new JsonObject());
        JsonArray resources = inventory.getAsJsonArray("resources");
        if (resources == null || resources.isEmpty() || !resources.get(0).getAsJsonObject().has("parentId")) return value;
        Map<String, JsonObject> parents = new LinkedHashMap<>();
        JsonArray roots = new JsonArray();
        for (JsonElement element : resources) {
            JsonObject row = element.getAsJsonObject();
            String id = row.get("id").getAsString();
            JsonElement parentId = row.remove("parentId");
            if (parentId == null) throw new IllegalStateException("Controller Resource Parent Is Invalid");
            row.add("children", new JsonArray());
            if (parentId.isJsonNull()) roots.add(row);
            else {
                JsonObject parent = parents.get(parentId.getAsString());
                if (parent == null) throw new IllegalStateException("Controller Resource Parent Is Unavailable");
                parent.getAsJsonArray("children").add(row);
            }
            if (parents.putIfAbsent(id, row) != null) throw new IllegalStateException("Controller Resource Identity Is Duplicated");
        }
        inventory.add("resources", roots);
        return value;
    }

    @Override public void close() {
        operations.close();
        ui.close();
    }
}
