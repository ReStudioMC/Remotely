package redxax.oxy.remotely.web.platform;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import redxax.oxy.remotely.RemotelyServerApi.CapabilityAvailability;
import redxax.oxy.remotely.RemotelyServerApi.ServerCapabilities;
import redxax.oxy.remotely.ui.server.ServerScreenHost.HostView;
import redxax.oxy.remotely.ui.server.ServerScreenHost.RemoteHostDraft;
import redxax.oxy.remotely.ui.server.ServerScreenHost.SshHostKeyChanged;
import redxax.oxy.remotely.ui.server.ServerUiCapabilityProvider;
import restudio.rebase.backend.ExecutionStatus;
import restudio.rebase.backend.RemoteFileSystemProvider;
import restudio.rebase.backend.ServerExecutionRequests;
import restudio.rebase.backend.feature.ExecutionControl;
import restudio.rebase.backup.BackupTransferModels.Control;
import restudio.rebase.backup.BackupTransferModels.ReadBatch;
import restudio.rebase.capability.WorldMapCapabilities;
import restudio.rebase.collaboration.CollaborationControllerCodecs;
import restudio.rebase.collaboration.DirectControllerLink;
import restudio.rebase.collaboration.DirectControllerWire;
import restudio.rebase.content.ContentService;
import restudio.rebase.content.ContentModels;
import restudio.rebase.controller.ControllerBinding;
import restudio.rebase.controller.ControllerCall;
import restudio.rebase.controller.ControllerCatalogue;
import restudio.rebase.controller.ControllerClient;
import restudio.rebase.controller.ControllerClients;
import restudio.rebase.controller.ControllerCodec;
import restudio.rebase.controller.ControllerCodecs;
import restudio.rebase.controller.ControllerInvocationResult;
import restudio.rebase.controller.ControllerInvoke;
import restudio.rebase.controller.ControllerOperation;
import restudio.rebase.controller.ControllerOperations;
import restudio.rebase.controller.ControllerRejected;
import restudio.rebase.controller.ControllerReady;
import restudio.rebase.controller.ControllerRequest;
import restudio.rebase.controller.ControllerScope;
import restudio.rebase.controller.ControllerTransport;
import restudio.rebase.controller.ControllerWireCodecs;
import restudio.rebase.controller.ControllerWorkspace;
import restudio.rebase.controller.ControllerWorkspaceKind;
import restudio.rebase.health.ServerHealth;
import restudio.rebase.restudio.api.models.ServerModels.ClientServerView;
import restudio.rebase.restudio.api.models.ServerModels.ServerStatus;
import restudio.rebase.settings.ControllerSettingsModels;
import restudio.rebase.settings.ControllerSettingsWire;
import restudio.rebase.worldmap.ControllerWorldMapSource;
import restudio.rebase.worldmap.WorldMapCodecs;
import restudio.rebase.worldmap.WorldMapModels.CatalogRequest;
import restudio.rebase.worldmap.WorldMapModels.CatalogResponse;
import restudio.rebase.worldmap.WorldMapModels.SectionRangeRequest;
import restudio.rebase.worldmap.WorldMapModels.SectionRangeResponse;
import restudio.rebase.worldmap.WorldMapModels.SurfaceBatchRequest;
import restudio.rebase.worldmap.WorldMapModels.SurfaceBatchResponse;
import restudio.rescreen.link.LinkNegotiation;
import restudio.rescreen.link.LinkLane;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.HostActionHandler;
import restudio.rescreen.platform.KeyValueStore;
import restudio.rescreen.platform.TaskScheduler;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Supplier;

final class BrowserRemoteHosts implements AutoCloseable {
    static final String HOST_TYPE = "CONTROLLER";
    static final String SERVER_TYPE = "DIRECT_CONTROLLER";
    static final String CREATE = "direct-server-create";
    static final String INSTALL_PACK = "direct-install-pack";
    static final String IMPORT = "direct-import-server";
    static final String WORLD_MAP = WorldMapCapabilities.GRANT_READ;
    private static final String IMPORT_CANDIDATES = "direct-import-candidates";
    private static final ControllerCodecs CODECS = CollaborationControllerCodecs.create();
    private final BrowserRemotelyServerApi api;
    private final TaskScheduler scheduler;
    private final KeyValueStore labels;
    private final KeyValueStore fingerprints;
    private final HostActionHandler actions;
    private final String authority = BrowserLaunchSession.authorityKey();
    private final Map<String, Host> hosts = new LinkedHashMap<>();
    private final Map<String, Async<Connected>> pending = new LinkedHashMap<>();
    private final Map<String, Connected> connections = new LinkedHashMap<>();
    private final Map<String, Workspace> workspaces = new LinkedHashMap<>();
    private Async<List<HostView>> inventory;
    private Async<HostView> setup;
    private boolean closed;

    BrowserRemoteHosts(BrowserRemotelyServerApi api, TaskScheduler scheduler, KeyValueStore labels, HostActionHandler actions) {
        this.api = api;
        this.scheduler = scheduler;
        this.labels = labels;
        this.actions = actions;
        fingerprints = labels.namespace("fingerprints");
    }

    static boolean authorized(String authority) {
        BrowserLaunchSession.Metadata session = BrowserLaunchSession.metadata();
        return authority != null && !authority.isBlank() && authority.equals(BrowserLaunchSession.authorityKey())
                && BrowserLaunchSession.authenticated() && session != null && !session.demo()
                && BrowserLaunchSession.impersonationToken().isBlank();
    }

    boolean active() {
        return !closed && authorized(authority);
    }

    Async<List<HostView>> hosts() {
        if (!active()) return Async.completed(List.of());
        if (inventory != null) return observe(inventory);
        Async<List<HostView>> result = api.sshHostRequest("GET", "", null, authority).thenApply(body -> {
            Map<String, Host> current = new LinkedHashMap<>();
            for (JsonElement item : BrowserJson.array(body)) {
                JsonObject value = item.getAsJsonObject();
                Host host = new Host(uuid(BrowserJson.string(value, "deviceId")), endpoint(BrowserJson.string(value, "endpoint")),
                        positive(BrowserJson.string(value, "endpointRevision")));
                if (current.putIfAbsent(host.id, host) != null) throw invalid();
            }
            for (String id : List.copyOf(hosts.keySet())) {
                if (!hosts.get(id).equals(current.get(id))) {
                    Connected former = connections.remove(id);
                    if (former != null) former.link.close();
                    Async<Connected> attempt = pending.remove(id);
                    if (attempt != null) attempt.cancel();
                    workspaces.values().removeIf(workspace -> id.equals(workspace.host.id));
                }
            }
            hosts.clear();
            hosts.putAll(current);
            return hosts.values().stream().map(this::view).toList();
        });
        inventory = result;
        result.whenComplete((value, failure) -> {
            if (inventory == result) inventory = null;
        });
        return observe(result);
    }

    private HostView view(Host host) {
        String name = labels.read(host.id);
        Connected connection = connections.get(host.id);
        return new HostView(host.id, name == null || name.isBlank() ? host.endpoint.getHost() : name, HOST_TYPE,
                host.endpoint.getHost(), host.endpoint.getPort() < 0 ? 443 : host.endpoint.getPort(),
                connection != null && connection.link.available(), false);
    }

    DirectControllerLink.Diagnostics diagnostics(String id) {
        Connected connection = connections.get(id);
        return active() && connection != null && connection.link.available() ? connection.link.diagnostics() : null;
    }

    private static String environment(URI origin) {
        return "dev.restudiomc.net".equalsIgnoreCase(origin.getHost()) ? "DEVELOPMENT" : "PRODUCTION";
    }

    void forgetSshHostFingerprint(String address, int port) {
        if (!active()) throw new SecurityException("The Browser Session Has Ended");
        fingerprints.remove(sshHostKey(address, port));
    }

    private static String sshHostKey(String address, int port) {
        String host = address.strip().toLowerCase(Locale.ROOT);
        if (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        return host + ":" + port;
    }

    Async<HostView> setup(RemoteHostDraft draft, byte[] key, boolean approveDefaultRoot, BiConsumer<String, Runnable> confirm, Consumer<String> status) {
        boolean keyMode = "KEY".equals(draft.authMode());
        byte[] password = keyMode ? new byte[0] : draft.password().getBytes(StandardCharsets.UTF_8);
        byte[] passphrase = keyMode ? draft.keyPassphrase().getBytes(StandardCharsets.UTF_8) : new byte[0];
        if (!active() || setup != null || draft.port() <= 0 || draft.port() > 65535 || draft.user().isBlank()
                || draft.address().isBlank() || draft.name().isBlank() || keyMode && key.length == 0 || !keyMode && password.length == 0) {
            erase(password, key, passphrase);
            return Async.failed(new IllegalArgumentException("Enter The SSH Host, User, And Credentials"));
        }
        JsonObject target = new JsonObject();
        target.addProperty("host", draft.address());
        target.addProperty("port", draft.port());
        URI origin = URI.create(BrowserLaunchSession.backendOrigin());
        String environment = environment(origin);
        String user = draft.user();
        String label = draft.name();
        String hostKey = sshHostKey(draft.address(), draft.port());
        BrowserSshSetup[] worker = new BrowserSshSetup[1];
        Async<HostView> result = api.sshHostRequest("POST", "/setup", target, authority).thenCompose(body -> {
            JsonObject value = BrowserJson.object(body);
            UUID attempt = UUID.fromString(uuid(BrowserJson.string(value, "attemptId")));
            if (BrowserJson.longValue(value, "expiresAt", 0L) <= System.currentTimeMillis()) throw invalid();
            BrowserSshSetup ssh = BrowserSshSetup.open(origin, attempt, BrowserJson.string(value, "endpoint"), BrowserJson.string(value, "ticket"),
                    user, password, key, passphrase, fingerprint -> {
                        BrowserSshSetup current = worker[0];
                        if (current == null || !active()) return;
                        String known = fingerprints.read(hostKey);
                        if (known != null) {
                            if (known.equals(fingerprint)) current.confirm(fingerprint);
                            else current.reject(new SshHostKeyChanged());
                            return;
                        }
                        confirm.accept(fingerprint, () -> {
                            if (!active() || worker[0] != current) return;
                            if (current.confirm(fingerprint)) fingerprints.write(hostKey, fingerprint);
                        });
                    });
            worker[0] = ssh;
            BrowserSshControllerInstaller installer = new BrowserSshControllerInstaller(ssh, attempt, environment);
            return ssh.authenticated().thenCompose(ignored -> {
                status.accept("Checking The Host Controller");
                return installer.install();
            }).thenCompose(installed -> {
                status.accept("Enrolling The Host Controller");
                return installer.setupProof().thenCompose(proof -> issueEnrollment(attempt, proof)
                        .thenCompose(ticket -> installer.configureDirect(ticket, approveDefaultRoot)));
            }).thenCompose(direct -> {
                ssh.close();
                status.accept("Connecting To The Host Controller");
                Host host = new Host(uuid(direct.deviceId()), endpoint(direct.endpoint()), positive(direct.endpointRevision()));
                if (!active()) return Async.failed(new Async.Cancellation());
                if (inventory != null) inventory.cancel();
                hosts.put(host.id, host);
                labels.write(host.id, label);
                return connect(host).thenApply(connection -> {
                    if (!active()) throw new Async.Cancellation();
                    return view(host);
                });
            });
        });
        setup = result;
        result.whenComplete((host, failure) -> {
            erase(password, key, passphrase);
            if (worker[0] != null) worker[0].close();
            if (setup == result) setup = null;
        });
        return result;
    }

    private Async<String> issueEnrollment(UUID attempt, BrowserSshControllerInstaller.SetupProof proof) {
        JsonObject identity = new JsonObject();
        identity.addProperty("deviceId", uuid(proof.deviceId()));
        identity.addProperty("publicKey", proof.publicKey());
        return api.sshHostRequest("POST", "/" + attempt + "/enroll", identity, authority).thenApply(body -> {
            JsonObject current = BrowserJson.object(body);
            String ticket = BrowserJson.string(current, "ticket");
            if (ticket.isBlank() || BrowserJson.longValue(current, "expiresAt", 0L) <= System.currentTimeMillis()) throw invalid();
            return ticket;
        });
    }

    private static void erase(byte[]... credentials) {
        for (byte[] secret : credentials) Arrays.fill(secret, (byte) 0);
    }

    Async<Void> connect(String hostId) {
        return servers(hostId).thenApply(ignored -> null);
    }

    Async<Void> revoke(String hostId) {
        Host host = hosts.get(hostId);
        if (!active() || host == null) return Async.failed(invalid());
        JsonObject request = new JsonObject();
        request.addProperty("endpointRevision", host.revision);
        return api.sshHostRequest("POST", "/" + host.id + "/revoke", request, authority).thenAccept(ignored -> {
            if (!hosts.remove(host.id, host)) return;
            if (inventory != null) inventory.cancel();
            Async<Connected> attempted = pending.remove(host.id);
            if (attempted != null) attempted.cancel();
            Connected connected = connections.remove(host.id);
            if (connected != null) connected.link.close();
            workspaces.values().removeIf(workspace -> host.equals(workspace.host));
            labels.remove(host.id);
        });
    }

    private Async<Connected> connect(Host host) {
        if (!active()) return Async.failed(new Async.Cancellation());
        Connected live = connections.get(host.id);
        if (live != null && live.host.equals(host) && live.link.available()) return Async.completed(live);
        if (live != null) {
            connections.remove(host.id);
            live.link.close();
        }
        Async<Connected> waiting = pending.get(host.id);
        if (waiting != null) return observe(waiting);
        JsonObject body = new JsonObject();
        body.addProperty("endpointRevision", host.revision);
        long started = System.nanoTime();
        Async<Connected> result = api.sshHostRequest("POST", "/" + host.id + "/admit", body, authority).thenCompose(payload -> {
            Duration accountAdmission = Duration.ofNanos(System.nanoTime() - started);
            JsonObject value = BrowserJson.object(payload);
            URI endpoint = endpoint(BrowserJson.string(value, "endpoint"));
            String revision = positive(BrowserJson.string(value, "endpointRevision"));
            if (!host.id.equals(BrowserJson.string(value, "deviceId")) || !host.endpoint.equals(endpoint) || !host.revision.equals(revision)) {
                return Async.failed(invalid());
            }
            String serviceId = identity(BrowserJson.string(value, "serviceId"));
            String serviceEpoch = identity(BrowserJson.string(value, "serviceEpoch"));
            long expiresAt = BrowserJson.longValue(value, "expiresAt", 0L);
            DirectControllerWire.Admission admission = new DirectControllerWire.Admission(BrowserJson.string(value, "ticket"), revision, LinkNegotiation.SUPPORTED);
            return DirectControllerLink.open(api.sockets(), endpoint, admission, expiresAt, scheduler, this::active, System::currentTimeMillis, accountAdmission)
                    .exceptionallyCompose(failure -> BrowserLocalNetworkAccess.explain(endpoint, failure))
                    .thenCompose(link -> {
                        ControllerClient client = ControllerClients.create(new Transport(link, serviceId), scheduler, link::available);
                        Async<Connected> admitted = client.workspaces().thenApply(rows -> {
                            if (!active()) throw new Async.Cancellation();
                            Connected connected = new Connected(host, serviceId, serviceEpoch, link, client, rows);
                            connections.put(host.id, connected);
                            return connected;
                        });
                        admitted.whenComplete((connected, failure) -> { if (failure != null) link.close(); });
                        return admitted;
                    });
        });
        pending.put(host.id, result);
        result.whenComplete((connection, failure) -> {
            if (pending.get(host.id) == result) pending.remove(host.id);
        });
        return observe(result);
    }

    private Async<Connected> connectCurrent(Host host) {
        return connect(host).exceptionallyCompose(failure -> {
            if (failure instanceof Async.Cancellation || !active()) return Async.failed(failure);
            return hosts().handle((ignored, inventoryFailure) -> hosts.get(host.id)).thenCompose(latest -> {
                return latest != null && !latest.equals(host) ? connect(latest) : Async.failed(failure);
            });
        });
    }

    Async<List<ClientServerView>> servers(String hostId) {
        Host host = hosts.get(hostId);
        if (host == null) return Async.failed(invalid());
        return connectCurrent(host).thenCompose(connected -> connected.workspaces().thenCompose(rows -> {
            if (!active() || connections.get(hostId) != connected) return Async.failed(invalid());
            List<ClientServerView> items = new ArrayList<>();
            Map<String, Workspace> seen = new LinkedHashMap<>();
            List<Async<ControllerCatalogue>> profiles = new ArrayList<>();
            for (ControllerWorkspace workspace : rows) {
                if (workspace.removing() || !"remotely".equals(workspace.product())) continue;
                if (!connected.serviceId.equals(workspace.scope().serviceId()) || !connected.serviceEpoch.equals(workspace.scope().epoch())) throw invalid();
                String id = hostId + "/" + workspace.scope().workspaceId();
                Workspace previous = workspaces.get(id);
                Workspace target = previous == null || !previous.data.equals(workspace)
                        ? new Workspace(connected.host, workspace, server(connected.host, id, workspace)) : previous;
                if (seen.putIfAbsent(id, target) != null) throw invalid();
                if (workspace.kind() == ControllerWorkspaceKind.INSTANCE) items.add(target.view);
                else if (workspace.kind() == ControllerWorkspaceKind.PROFILE) profiles.add(catalogue(connected, workspace.binding()));
            }
            connected.catalogues.keySet().removeIf(binding -> seen.values().stream().noneMatch(workspace -> workspace.data.binding().equals(binding)));
            workspaces.values().removeIf(workspace -> hostId.equals(workspace.host.id));
            workspaces.putAll(seen);
            return Async.allOf(profiles.toArray(Async<?>[]::new)).handle((ignored, failure) -> List.copyOf(items));
        }));
    }

    boolean allowsHostAction(String hostId, String operation) {
        Workspace owner = profile(hostId, operation);
        return owner != null && (!IMPORT.equals(operation) || owner == profile(hostId, IMPORT_CANDIDATES));
    }

    Async<ContentModels.ServerImportPage> importCandidates(String hostId, String after) {
        Workspace owner = profile(hostId, IMPORT_CANDIDATES);
        if (owner == null || owner != profile(hostId, IMPORT)) return Async.failed(new SecurityException("The Controller Has No Approved Import Storage"));
        ContentModels.ServerImportQuery query = new ContentModels.ServerImportQuery(after);
        return owner.content(IMPORT_CANDIDATES, query, ContentModels.ServerImportQuery.class, ContentModels.ServerImportPage.class)
                .thenApply(page -> {
                    if (!page.next().isEmpty() && page.next().equals(after)) throw invalid();
                    return page;
                });
    }

    private Workspace profile(String hostId, String operation) {
        Connected connected = connections.get(hostId);
        if (connected == null || !connected.link.available()) return null;
        for (Workspace workspace : workspaces.values()) {
            if (!hostId.equals(workspace.host.id) || workspace.data.kind() != ControllerWorkspaceKind.PROFILE) continue;
            Async<ControllerCatalogue> request = connected.catalogues.get(workspace.data.binding());
            ControllerCatalogue live = request == null ? null : request.getNow(null);
            if (live != null && workspace.operation(live, Workspace.CONTENT + operation) != null) return workspace;
        }
        return null;
    }

    <Q> Async<ClientServerView> create(String hostId, String operation, String kind, Q input, Class<Q> type, Consumer<ControllerOperation> progress) {
        Workspace owner = profile(hostId, operation);
        if (owner == null) return Async.failed(new SecurityException("The Controller Has No Approved Server Storage"));
        ControllerRequest request = owner.newRequest();
        String feature = ContentService.FEATURE;
        Async<ControllerOperation> submit = owner.contentTask(operation, request, input, type, ControllerOperation.class);
        return owner.settle(request, feature, kind, submit, () -> owner.receipt(feature, request), progress)
                .exceptionallyCompose(failure -> failure instanceof ControllerOperations.Uncertain
                        ? originalProfile(owner).thenCompose(newOwner -> newOwner.settle(request, feature, kind,
                                Async.completed(null), () -> newOwner.receipt(feature, request), progress))
                        : Async.failed(failure))
                .thenCompose(receipt -> {
                    if (receipt.state() != ControllerOperation.State.SUCCEEDED) return Async.failed(new IllegalStateException("Controller Server Setup " + receipt.state().name()));
                    return originalProfile(owner).thenCompose(newOwner -> {
                        ContentModels.OperationRequest result = new ContentModels.OperationRequest(request);
                        return newOwner.content("outcome", result, ContentModels.OperationRequest.class, ContentModels.Outcome.class)
                                .thenCompose(outcome -> {
                                    newOwner.checkReceipt(request, feature, kind, outcome.operation());
                                    if (outcome.operation().state() != ControllerOperation.State.SUCCEEDED || outcome.result() == null || outcome.result().binding() == null) throw invalid();
                                    ControllerBinding created = outcome.result().binding();
                                    Workspace published = workspaces.get(hostId + "/" + created.scope().workspaceId());
                                    if (published == null || !created.profileId().equals(newOwner.data.scope().workspaceId())
                                            || !created.equals(published.data.binding()) || published.data.kind() != ControllerWorkspaceKind.INSTANCE) throw invalid();
                                    return Async.completed(published.view);
                                });
                    });
                });
    }

    private Async<Workspace> originalProfile(Workspace owner) {
        String hostId = owner.host.id;
        String workspaceId = owner.view.identifier;
        return hosts().thenCompose(ignored -> servers(hostId)).thenApply(ignored -> {
            Workspace replacement = workspaces.get(workspaceId);
            if (replacement == null || !owner.data.binding().equals(replacement.data.binding())) throw invalid();
            return replacement;
        });
    }

    private static ClientServerView server(Host host, String id, ControllerWorkspace workspace) {
        ClientServerView view = new ClientServerView();
        view.identifier = id;
        view.uuid = id;
        view.name = workspace.name();
        view.software = workspace.product();
        view.nodeName = host.endpoint.getHost();
        view.backendType = SERVER_TYPE;
        view.environment = Map.of();
        return view;
    }

    Workspace workspace(ClientServerView server) {
        Workspace workspace = workspaces.get(server.identifier);
        return workspace == null || workspace.view != server ? null : workspace;
    }

    ServerUiCapabilityProvider capabilities(ClientServerView server) {
        Workspace workspace = workspace(server);
        return workspace == null ? ServerUiCapabilityProvider.unavailable() : workspace.ui;
    }

    RemoteFileSystemProvider files(ClientServerView server) {
        Workspace workspace = workspace(server);
        return workspace == null ? RemoteFileSystemProvider.unavailable() : workspace.files;
    }

    Async<ServerHealth> health(ClientServerView server) {
        Workspace workspace = workspace(server);
        return workspace == null ? Async.failed(invalid())
                : workspace.read("controller.server-execution.health", new ServerExecutionRequests.Empty(), ServerExecutionRequests.Empty.class, ServerHealth.class);
    }

    private Async<ControllerCatalogue> catalogue(Connected connected, ControllerBinding binding) {
        Async<ControllerCatalogue> pending = connected.catalogues.get(binding);
        if (pending != null) return observe(pending);
        Async<ControllerCatalogue> request = connected.client.catalogue(binding).thenApply(catalogue -> {
            if (!binding.equals(catalogue.binding())) throw invalid();
            return catalogue;
        });
        connected.catalogues.put(binding, request);
        request.whenComplete((catalogue, failure) -> {
            if (failure != null) connected.catalogues.remove(binding, request);
        });
        return observe(request);
    }

    private static <T> Async<T> observe(Async<T> source) {
        Async<T> result = Async.pending();
        source.whenComplete((value, failure) -> {
            if (failure == null) result.complete(value);
            else result.fail(failure);
        });
        return result;
    }

    private static String uuid(String value) {
        if (!UUID.fromString(value).toString().equals(value)) throw invalid();
        return value;
    }

    private static String positive(String value) {
        if (!value.matches("[1-9][0-9]{0,18}")) throw invalid();
        return value;
    }

    private static String identity(String value) {
        if (!value.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")) throw invalid();
        return value;
    }

    private static URI endpoint(String value) {
        URI result = URI.create(value);
        if (!DirectControllerLink.validEndpoint(result)) throw invalid();
        return result;
    }

    private static IllegalStateException invalid() {
        return new IllegalStateException("The SSH Host Registration Changed");
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        if (setup != null) setup.cancel();
        if (inventory != null) inventory.cancel();
        List.copyOf(pending.values()).forEach(Async::cancel);
        List.copyOf(connections.values()).forEach(connection -> connection.link.close());
        pending.clear();
        connections.clear();
        hosts.clear();
        workspaces.clear();
    }

    private record Host(String id, URI endpoint, String revision) { }
    private static final class Connected {
        private final Host host;
        private final String serviceId;
        private final String serviceEpoch;
        private final DirectControllerLink link;
        private final ControllerClient client;
        private final Map<ControllerBinding, Async<ControllerCatalogue>> catalogues = new LinkedHashMap<>();
        private ControllerWorkspace[] firstInventory;

        Connected(Host host, String serviceId, String serviceEpoch, DirectControllerLink link, ControllerClient client,
                  ControllerWorkspace[] firstInventory) {
            this.host = host;
            this.serviceId = serviceId;
            this.serviceEpoch = serviceEpoch;
            this.link = link;
            this.client = client;
            this.firstInventory = firstInventory;
        }

        Async<ControllerWorkspace[]> workspaces() {
            ControllerWorkspace[] selected = firstInventory;
            firstInventory = null;
            return selected == null ? client.workspaces() : Async.completed(selected);
        }
    }

    final class Workspace {
        private static final String STATUS = "controller.server-execution.status";
        private static final String HEALTH = "controller.server-execution.health";
        private static final String SCOPE = "controller.server-execution.direct-scope";
        private static final String SUBMIT = "controller.server-execution.submit";
        private static final String FIND = "controller.server-execution.direct-find";
        private static final String OUTPUT = "controller.server-execution.output";
        private static final String CONTENT = "controller." + ContentService.FEATURE + ".";
        private static final String SETTINGS = "controller.settings.";
        private static final String JOB = "controller.jobs.read";
        private static final List<String> ACTIONS = List.of("server.state", "health.read", "server.lifecycle", "server.kill", "console.command", "console.terminal",
                "files.list", "files.write", "files.upload", "files.download", "settings.read", "settings.write", WORLD_MAP);
        private final Host host;
        private final ControllerWorkspace data;
        private final ClientServerView view;
        private final BrowserDirectFiles files;
        private final ServerUiCapabilityProvider ui = new ServerUiCapabilityProvider() {
            @Override
            public Async<ServerCapabilities> refresh(ClientServerView server) {
                return current().thenCompose(connected -> catalogue(connected, data.binding())).thenApply(catalogue -> {
                    Map<String, CapabilityAvailability> available = new LinkedHashMap<>();
                    for (String action : ACTIONS) {
                        boolean supported = Workspace.this.supports(catalogue, action, streamsAvailable());
                        available.put(action, new CapabilityAvailability(supported, supported ? "" : "Controller Operation Is Unavailable", "direct"));
                    }
                    return new ServerCapabilities(view.identifier, available, null);
                });
            }

            @Override
            public Availability availability(ClientServerView server, Capability capability) {
                return availability(server, capability.action());
            }

            @Override
            public Availability availability(ClientServerView server, String action) {
                Connected connected = connections.get(host.id);
                Async<ControllerCatalogue> request = connected == null ? null : connected.catalogues.get(data.binding());
                ControllerCatalogue known = request == null ? null : request.getNow(null);
                if (server != view || workspaces.get(view.identifier) != Workspace.this) return Availability.missing("The Selected Controller Server Changed");
                if (!ACTIONS.contains(action)) return Availability.missing("Controller Operation Is Unavailable");
                if (known == null || !connected.link.available()) return Availability.loading("Loading Controller Capabilities");
                return Workspace.this.supports(known, action, connected.link.supportsStreams()) ? Availability.supported() : Availability.missing("Controller Operation Is Unavailable");
            }

            @Override
            public Async<ServerStatus> status(ClientServerView server) {
                if (server != view) return Async.failed(invalid());
                return read(STATUS, new ServerExecutionRequests.Empty(), ServerExecutionRequests.Empty.class, ExecutionStatus.class).thenApply(value -> {
                    ServerStatus status = new ServerStatus();
                    status.currentState = value.state().name();
                    return status;
                });
            }

            @Override
            public Async<Void> sendCommand(ClientServerView server, String command) {
                if (server != view) return Async.failed(invalid());
                return control(ExecutionControl.Action.COMMAND, command);
            }

            @Override
            public Async<Void> setPower(ClientServerView server, String signal) {
                if (server != view || signal == null) return Async.failed(invalid());
                ExecutionControl.Action action = switch (signal.toLowerCase(Locale.ROOT)) {
                    case "start" -> ExecutionControl.Action.START;
                    case "stop" -> ExecutionControl.Action.STOP;
                    case "restart" -> ExecutionControl.Action.RESTART;
                    case "kill" -> ExecutionControl.Action.KILL;
                    default -> null;
                };
                return action == null ? Async.failed(new IllegalArgumentException("Server Lifecycle Action Is Invalid")) : control(action, "");
            }
        };

        Workspace(Host host, ControllerWorkspace data, ClientServerView view) {
            this.host = host;
            this.data = data;
            this.view = view;
            files = new BrowserDirectFiles(this, view, new BrowserDirectTransfers(this, actions, scheduler));
        }

        boolean allows(String action) { return ui.availability(view, action).available(); }
        BrowserDirectFiles files() { return files; }
        ControllerScope scope() { return data.scope(); }

        ControllerWorldMapSource.Transport worldMap() {
            return new ControllerWorldMapSource.Transport() {
                @Override public Async<CatalogResponse> catalog(CatalogRequest request) {
                    return mapRead(WorldMapCapabilities.CATALOG_ID, request, WorldMapCodecs.catalogRequest(), WorldMapCodecs.catalogResponse());
                }

                @Override public Async<SurfaceBatchResponse> surfaceBatch(SurfaceBatchRequest request) {
                    return mapRead(WorldMapCapabilities.SURFACE_BATCH_ID, request, WorldMapCodecs.surfaceBatchRequest(), WorldMapCodecs.surfaceBatchResponse());
                }

                @Override public Async<SectionRangeResponse> sectionRange(SectionRangeRequest request) {
                    return mapRead(WorldMapCapabilities.SECTION_RANGE_ID, request, WorldMapCodecs.sectionRangeRequest(), WorldMapCodecs.sectionRangeResponse());
                }
            };
        }

        private <Q, R> Async<R> mapRead(String id, Q request, ControllerCodec<Q> input, ControllerCodec<R> output) {
            return invoke("controller." + id, newRequest(), input.encode(request)).thenApply(result -> {
                if (!currentTarget()) throw new Async.Cancellation();
                if (result.operation() != null) throw new IllegalStateException("World Map Read Returned An Operation");
                return output.decode(result.value());
            });
        }

        private boolean streamsAvailable() {
            Connected connected = connections.get(host.id);
            return connected != null && connected.link.supportsStreams();
        }

        private Async<Connected> current() {
            return workspaces.get(view.identifier) == this ? connect(host) : Async.failed(invalid());
        }

        private boolean supports(ControllerCatalogue catalogue, String action, boolean streams) {
            return switch (action) {
                case "server.state" -> operation(catalogue, STATUS) != null;
                case "health.read" -> operation(catalogue, HEALTH) != null;
                case "server.lifecycle", "server.kill", "console.command" -> operation(catalogue, SCOPE) != null
                        && operation(catalogue, SUBMIT) != null && operation(catalogue, FIND) != null;
                case "console.terminal" -> streams && operation(catalogue, SCOPE) != null && operation(catalogue, OUTPUT) != null;
                case "files.list" -> operation(catalogue, CONTENT + "files-query") != null;
                case "files.write" -> operation(catalogue, CONTENT + "files-query") != null
                        && operation(catalogue, CONTENT + "files-change") != null && operation(catalogue, CONTENT + "files-result") != null;
                case "files.upload" -> streams && operation(catalogue, CONTENT + "files-query") != null
                        && operation(catalogue, CONTENT + "files-upload") != null && operation(catalogue, CONTENT + "files-ready") != null
                        && operation(catalogue, CONTENT + "files-transfer") != null && operation(catalogue, JOB) != null;
                case "files.download" -> streams && operation(catalogue, CONTENT + "files-query") != null
                        && operation(catalogue, CONTENT + "files-download") != null && operation(catalogue, CONTENT + "files-ready") != null
                        && operation(catalogue, CONTENT + "files-transfer") != null && operation(catalogue, CONTENT + "files-read-batch") != null;
                case "settings.read" -> operation(catalogue, SETTINGS + "read") != null;
                case "settings.write" -> operation(catalogue, SETTINGS + "save") != null && operation(catalogue, JOB) != null;
                case WORLD_MAP -> operation(catalogue, "controller." + WorldMapCapabilities.CATALOG_ID) != null
                        && operation(catalogue, "controller." + WorldMapCapabilities.SURFACE_BATCH_ID) != null;
                default -> false;
            };
        }

        private ControllerCatalogue.Entry operation(ControllerCatalogue catalogue, String id) {
            return catalogue.operations().stream().filter(entry -> entry.ready() == ControllerReady.READY
                    && entry.descriptor().capability().id().equals(id)).findFirst().orElse(null);
        }

        private Async<Void> control(ExecutionControl.Action action, String command) {
            return read(SCOPE, new ServerExecutionRequests.Empty(), ServerExecutionRequests.Empty.class, ServerExecutionRequests.Scope.class).thenCompose(scope -> {
                String id = UUID.randomUUID().toString();
                ServerExecutionRequests.Request request = new ServerExecutionRequests.Request(id, scope, action, command);
                return read(SUBMIT, request, ServerExecutionRequests.Request.class, ServerExecutionRequests.Operation.class)
                        .exceptionallyCompose(failure -> failure instanceof Async.Cancellation ? Async.failed(failure)
                                : read(FIND, new ServerExecutionRequests.Find(id, scope.epoch()), ServerExecutionRequests.Find.class, ServerExecutionRequests.Operation.class)
                                .exceptionallyCompose(recovery -> Async.failed(new IllegalStateException("Server Action Could Not Be Recovered", recovery))))
                        .thenApply(result -> {
                            ExecutionControl.Operation operation = result.value();
                            if (!id.equals(operation.id()) || operation.state() != ExecutionControl.State.UNKNOWN
                                    && (!scope.value().equals(operation.scope()) || action != operation.action())) throw invalid();
                            if (operation.state() == ExecutionControl.State.FAILED || operation.state() == ExecutionControl.State.UNKNOWN) {
                                throw new IllegalStateException(operation.detail().isBlank() ? "Server Action Could Not Be Confirmed" : operation.detail());
                            }
                            return null;
                        });
            });
        }

        Async<Void> console(Consumer<String> output) {
            if (!allows("console.terminal")) return Async.failed(new IllegalStateException("Controller Console Is Unavailable"));
            return read(SCOPE, new ServerExecutionRequests.Empty(), ServerExecutionRequests.Empty.class, ServerExecutionRequests.Scope.class).thenCompose(scope -> {
                ServerExecutionRequests.Output input = new ServerExecutionRequests.Output(scope, "0", 0, 32768, 128);
                return streamRead(OUTPUT, input, ServerExecutionRequests.Output.class, LinkLane.STREAMS, bytes -> Async.supply(() -> {
                    if (!currentTarget()) throw new Async.Cancellation();
                    if (bytes.length != 0) output.accept(new String(bytes, StandardCharsets.UTF_8));
                    return null;
                })).thenCompose(stream -> {
                    Async<Void> completion = stream.completion();
                    completion.whenComplete((ignored, failure) -> stream.close());
                    return completion;
                });
            });
        }

        private <Q> Async<DirectControllerLink.ReadStream> streamRead(String id, Q input, Class<Q> type, LinkLane lane,
                                                                      DirectControllerLink.StreamReceiver receiver) {
            return call(id, newRequest(), CODECS.require(type).encode(input), (connected, call) ->
                    connected.link.openRead(data.scope().workspaceId(), Transport.encode(call), lane, receiver));
        }

        Async<DirectControllerLink.ReadStream> openDownload(ReadBatch input, DirectControllerLink.StreamReceiver receiver) {
            return streamRead(CONTENT + "files-read-batch", input, ReadBatch.class, LinkLane.BULK, receiver);
        }

        Async<DirectControllerLink.WriteStream> openUpload(Control input) {
            return call(CONTENT + "files-transfer", newRequest(), CODECS.require(Control.class).encode(input), (connected, call) ->
                    connected.link.openWrite(data.scope().workspaceId(), Transport.encode(call)));
        }

        ControllerRequest newRequest() {
            return new ControllerRequest(data.scope().requestNamespace(), UUID.randomUUID().toString());
        }

        boolean currentTarget() { return active() && workspaces.get(view.identifier) == this; }

        ControllerOperation checkReceipt(ControllerRequest request, String feature, String kind, ControllerOperation receipt) {
            if (receipt == null || !request.id().equals(receipt.id()) || !data.scope().equals(receipt.scope())
                    || !feature.equals(receipt.feature()) || !kind.equals(receipt.kind())) throw invalid();
            return receipt;
        }

        Async<ControllerOperation> settle(ControllerRequest request, String feature, String kind, Async<ControllerOperation> submit,
                                           Supplier<Async<ControllerOperation>> receipt) {
            return settle(request, feature, kind, submit, receipt, null);
        }

        Async<ControllerOperation> settle(ControllerRequest request, String feature, String kind, Async<ControllerOperation> submit,
                                           Supplier<Async<ControllerOperation>> receipt, Consumer<ControllerOperation> progress) {
            return submit.handle((accepted, failure) -> {
                if (failure instanceof Async.Cancellation || failure instanceof ControllerRejected || failure instanceof IllegalArgumentException) {
                    return Async.<ControllerOperation>failed(failure);
                }
                return ControllerOperations.observeReceipt(data.scope(), feature, request,
                        accepted == null ? null : checkReceipt(request, feature, kind, accepted), scheduler, System::currentTimeMillis,
                        () -> receipt.get().thenApply(value -> checkReceipt(request, feature, kind, value)), this::currentTarget, progress);
            }).thenCompose(result -> result);
        }

        Async<ControllerOperation> receipt(String feature, ControllerRequest request) {
            JsonObject input = new JsonObject();
            input.addProperty("feature", feature);
            input.add("request", CODECS.require(ControllerRequest.class).encode(request));
            return invoke(JOB, newRequest(), input).thenApply(value -> CODECS.require(ControllerOperation.class).decode(value.value()));
        }

        Async<JsonObject> settingsRequest(String action, JsonObject arguments) {
            if ("settings.save".equals(action)) {
                if (!allows("settings.write")) return Async.failed(new SecurityException("Changing Controller Settings Is Unavailable"));
                ControllerSettingsModels.Change change = ControllerSettingsWire.change(arguments, BrowserJson.string(arguments, "expectedRevision"));
                return changeSettings("save", "settings.save", change, ControllerSettingsModels.Change.class);
            }
            if (!"settings.read".equals(action)) return Async.failed(new IllegalArgumentException("Unknown Controller Settings Action"));
            if (arguments.has("catalog")) {
                return read(SETTINGS + "catalog", ControllerSettingsWire.catalog(arguments), ControllerSettingsModels.CatalogRequest.class,
                        ControllerSettingsModels.CatalogPage.class).thenApply(ControllerSettingsWire::catalog);
            }
            if (arguments.has("refreshJava")) {
                return changeSettings("refresh-java", "settings.java.refresh", new ControllerSettingsModels.Read(""), ControllerSettingsModels.Read.class);
            }
            return settingsSnapshot();
        }

        private Async<JsonObject> settingsSnapshot() {
            return read(SETTINGS + "read", new ControllerSettingsModels.Read(""), ControllerSettingsModels.Read.class, ControllerSettingsModels.Snapshot.class)
                    .thenApply(snapshot -> {
                        if (!data.binding().equals(snapshot.binding())) throw invalid();
                        return ControllerSettingsWire.snapshot(snapshot);
                    });
        }

        private <Q> Async<JsonObject> changeSettings(String operation, String kind, Q input, Class<Q> type) {
            ControllerRequest request = newRequest();
            Async<ControllerOperation> submit = invoke(SETTINGS + operation, request, input, type)
                    .thenApply(value -> CODECS.require(ControllerOperation.class).decode(value.value()));
            return settle(request, "settings", kind, submit, () -> receipt("settings", request)).thenCompose(result -> {
                if (result.state() != ControllerOperation.State.SUCCEEDED) return Async.failed(new IllegalStateException("Controller Settings " + result.state().name()));
                return settingsSnapshot();
            });
        }

        <Q, T> Async<T> content(String path, Q input, Class<Q> requestType, Class<T> resultType) {
            return read(CONTENT + path, input, requestType, resultType);
        }

        <Q, T> Async<T> contentTask(String path, ControllerRequest request, Q input, Class<Q> requestType, Class<T> resultType) {
            return invoke(CONTENT + path, request, input, requestType).thenApply(result -> CODECS.require(resultType).decode(result.value()));
        }

        private <Q, T> Async<T> read(String id, Q input, Class<Q> requestType, Class<T> resultType) {
            return invoke(id, newRequest(), input, requestType).thenApply(result -> {
                ControllerOperation operation = result.operation();
                if (operation != null && operation.state() != ControllerOperation.State.SUCCEEDED) {
                    throw new IllegalStateException(operation.detail().isBlank() ? "Controller Operation Did Not Complete" : operation.detail());
                }
                return CODECS.require(resultType).decode(result.value());
            });
        }

        private <Q> Async<ControllerInvocationResult> invoke(String id, ControllerRequest request, Q input, Class<Q> requestType) {
            return invoke(id, request, CODECS.require(requestType).encode(input));
        }

        private Async<ControllerInvocationResult> invoke(String id, ControllerRequest request, JsonElement input) {
            return call(id, request, input, (connected, call) -> connected.client.invoke(call));
        }

        private <T> Async<T> call(String id, ControllerRequest request, JsonElement input,
                                   BiFunction<Connected, ControllerCall<ControllerInvoke>, Async<T>> operation) {
            return current().thenCompose(connected -> catalogue(connected, data.binding()).thenCompose(catalogue -> {
                ControllerCatalogue.Entry selected = operation(catalogue, id);
                if (selected == null) return Async.failed(new IllegalStateException("Controller Operation Is Unavailable"));
                ControllerInvoke inputValue = new ControllerInvoke(catalogue.stamp(), id, input);
                ControllerCall<ControllerInvoke> call = new ControllerCall<>(request, data.binding(), selected.revision(), inputValue);
                return operation.apply(connected, call);
            }));
        }
    }

    private record Transport(DirectControllerLink link, String serviceId) implements ControllerTransport {
        @Override
        public <T> Async<T> get(String path, Class<T> response) {
            if ("/controller/workspaces".equals(path)) {
                return link.request("controller.inventory", serviceId, new JsonObject()).thenApply(value -> decode(value, "workspaces", response));
            }
            return unsupported();
        }

        @Override
        public <Q, T> Async<T> post(String path, Q request, Class<T> response) {
            if ("/controller/catalogue".equals(path) && request instanceof ControllerBinding binding) {
                return link.request("controller.catalogue", binding.scope().workspaceId(), new JsonObject()).thenApply(value -> decode(value, "catalogue", response));
            }
            if ("/controller/invoke".equals(path) && request instanceof ControllerCall<?> call && call.input() instanceof ControllerInvoke input
                    && response == ControllerInvocationResult.class) {
                ControllerCall<ControllerInvoke> invoke = new ControllerCall<>(call.request(), call.binding(), call.revision(), input);
                JsonObject parameters = new JsonObject();
                parameters.add("call", encode(invoke));
                return link.request("controller.invoke", call.binding().scope().workspaceId(), parameters).thenApply(value -> decode(value, "controllerInvoke", response));
            }
            return unsupported();
        }

        private static JsonObject encode(ControllerCall<ControllerInvoke> call) {
            return ControllerWireCodecs.call(CODECS.require(ControllerInvoke.class)).encode(call).getAsJsonObject();
        }

        private static <T> T decode(JsonObject value, String field, Class<T> response) {
            return CODECS.require(response).decode(value.get(field));
        }

        private static <T> Async<T> unsupported() {
            return Async.failed(new UnsupportedOperationException("This Operation Is Unavailable Over Direct Controller Access"));
        }
    }
}
