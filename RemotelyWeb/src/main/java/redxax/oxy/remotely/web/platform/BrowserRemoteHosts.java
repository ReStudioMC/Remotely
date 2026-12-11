package redxax.oxy.remotely.web.platform;

import redxax.oxy.remotely.collaboration.CollaborationComposition;
import redxax.oxy.remotely.ui.settings.controllers.ServerCollaborationSettingsProvider;
import restudio.rebase.collaboration.ServerCollaborationModels.Server;
import redxax.oxy.remotely.ssh.SshHostFiles;
import redxax.oxy.remotely.ssh.SshHostBackups;
import redxax.oxy.remotely.ui.server.RemoteServerConfigurationTarget;
import restudio.rebase.settings.controllers.BackupSettingsProvider;
import redxax.oxy.remotely.ssh.SshHostSettings;
import redxax.oxy.remotely.ssh.SshHostSchedules;
import redxax.oxy.remotely.ui.server.ServerScreenHost.ServerMetrics;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import redxax.oxy.remotely.ssh.SshHostCreation;
import redxax.oxy.remotely.ssh.SshHostConsole;
import redxax.oxy.remotely.ssh.SshHostJava;
import redxax.oxy.remotely.ssh.SshHostRepairs;
import redxax.oxy.remotely.ssh.SshHostResources;
import redxax.oxy.remotely.ssh.SshHostSetup;
import redxax.oxy.remotely.ssh.SshHostServers;
import redxax.oxy.remotely.ssh.SshHostWorldMap;
import redxax.oxy.remotely.ssh.SshSetup;
import redxax.oxy.remotely.RemotelyServerApi.CapabilityAvailability;
import redxax.oxy.remotely.RemotelyServerApi.ServerCapabilities;
import redxax.oxy.remotely.ui.server.ServerScreenHost.HostView;
import redxax.oxy.remotely.ui.server.ServerScreenHost.RemoteHostDraft;
import redxax.oxy.remotely.ui.server.ServerUiCapabilityProvider;
import restudio.rebase.backend.RemoteFileSystemProvider;
import restudio.rebase.backend.ServerExecutionActions;
import restudio.rebase.backend.ServerExecutionRequests;
import restudio.rebase.backend.TerminalSessionProvider;
import restudio.rebase.backend.feature.AsyncServerScheduleFeature;
import restudio.rebase.backend.feature.ExecutionControl;
import restudio.rebase.backup.BackupTransferModels.Control;
import restudio.rebase.backup.BackupTransferModels.ReadBatch;
import restudio.rebase.collaboration.CollaborationControllerCodecs;
import restudio.rebase.collaboration.DirectControllerLink;
import restudio.rebase.collaboration.DirectControllerWire;
import restudio.rebase.config.RebaseConfigStore;
import restudio.rebase.content.ContentResourceUi;
import restudio.rebase.content.ContentService;
import restudio.rebase.content.ContentModels;
import restudio.rebase.controller.ControllerBinding;
import restudio.rebase.controller.ControllerCall;
import restudio.rebase.controller.ControllerCatalogue;
import restudio.rebase.controller.ControllerClient;
import restudio.rebase.controller.ControllerClients;
import restudio.rebase.controller.ControllerCodecs;
import restudio.rebase.controller.ControllerInvocationResult;
import restudio.rebase.controller.ControllerInvoke;
import restudio.rebase.controller.ControllerNativeRecovery;
import restudio.rebase.controller.ControllerOperation;
import restudio.rebase.controller.ControllerRequest;
import restudio.rebase.controller.ControllerScope;
import restudio.rebase.controller.ControllerTransport;
import restudio.rebase.controller.ControllerWireCodecs;
import restudio.rebase.controller.ControllerWorkspace;
import restudio.rebase.controller.ControllerWorkspaceKind;
import restudio.rebase.health.ServerHealth;
import restudio.rebase.java.ControllerJava;
import restudio.rebase.resource.marketplace.ResourceMarketplaceProviderAdapter;
import restudio.rebase.restudio.api.models.ServerModels.ClientServerView;
import restudio.rebase.restudio.api.models.ServerModels.ServerStatus;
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
import java.util.Comparator;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

final class BrowserRemoteHosts implements AutoCloseable {
    static final String HOST_TYPE = "CONTROLLER";
    static final String SERVER_TYPE = "DIRECT_CONTROLLER";
    static final String CREATE = SshHostCreation.CREATE;
    static final String INSTALL_PACK = SshHostCreation.INSTALL_PACK;
    static final String IMPORT = "direct-import-server";
    static final String WORLD_MAP = SshHostWorldMap.READ;
    private static final String IMPORT_CANDIDATES = "direct-import-candidates";
    private static final ControllerCodecs CODECS = CollaborationControllerCodecs.create();
    private final BrowserRemotelyServerApi api;
    private final TaskScheduler scheduler;
    private final KeyValueStore labels;
    private final SshHostSetup onboarding;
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
        onboarding = new SshHostSetup(this::openSsh, BrowserSshAssets::download, labels.namespace("fingerprints"), this::active, Runnable::run);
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
                Host host = host(value);
                if (current.putIfAbsent(host.id, host) != null) throw invalid();
            }
            for (String id : List.copyOf(hosts.keySet())) {
                if (!hosts.get(id).equals(current.get(id))) {
                    Connected former = connections.remove(id);
                    if (former != null) former.link.close();
                    Async<Connected> attempt = pending.remove(id);
                    if (attempt != null) attempt.cancel();
                    replaceWorkspaces(id, Map.of());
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
        onboarding.forget(address, port);
    }

    private Async<SshSetup.Connection> openSsh(SshSetup.Target host, SshSetup.Credentials credentials, Consumer<String> fingerprint) {
        URI origin = URI.create(BrowserLaunchSession.backendOrigin());
        JsonObject target = new JsonObject();
        target.addProperty("host", host.address());
        target.addProperty("port", host.port());
        return api.sshHostRequest("POST", "/setup", target, authority).thenApply(body -> {
            JsonObject value = BrowserJson.object(body);
            UUID attempt = UUID.fromString(uuid(BrowserJson.string(value, "attemptId")));
            if (!active() || BrowserJson.longValue(value, "expiresAt", 0L) <= System.currentTimeMillis()) throw invalid();
            return new SshSetup.Connection(attempt, BrowserSshSetup.open(origin, attempt, BrowserJson.string(value, "endpoint"),
                    BrowserJson.string(value, "ticket"), host.user(), credentials.password(), credentials.key(), credentials.passphrase(), fingerprint));
        });
    }

    Async<HostView> setup(RemoteHostDraft draft, byte[] key, boolean approveDefaultRoot, BiConsumer<String, Runnable> confirm, Consumer<String> status) {
        if (setup != null) {
            Arrays.fill(key, (byte) 0);
            return Async.failed(new IllegalStateException("SSH Host Setup Is Already Running"));
        }
        URI origin = URI.create(BrowserLaunchSession.backendOrigin());
        Async<HostView> result = onboarding.run(draft, key, true, environment(origin), confirm, status, (controller, retain) -> {
            status.accept("Enrolling The Host Controller");
            return controller.enroll(approveDefaultRoot, this::issueEnrollment).thenCompose(direct -> {
                controller.session().close();
                status.accept("Connecting To The Host Controller");
                Host host = new Host(uuid(direct.deviceId()), endpoint(direct.endpoint()), positive(direct.endpointRevision()));
                if (!active()) return Async.failed(new Async.Cancellation());
                if (inventory != null) inventory.cancel();
                hosts.put(host.id, host);
                labels.write(host.id, draft.name());
                return connect(host).thenApply(connection -> {
                    if (!active()) throw new Async.Cancellation();
                    return view(host);
                });
            });
        });
        setup = result;
        result.whenComplete((host, failure) -> {
            if (setup == result) setup = null;
        });
        return result;
    }

    private Async<String> issueEnrollment(UUID attempt, SshHostSetup.Proof proof) {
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
            replaceWorkspaces(host.id, Map.of());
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
        Async<Connected> result = open(host).thenApply(connected -> {
            connections.put(host.id, connected);
            return connected;
        });
        pending.put(host.id, result);
        result.whenComplete((connection, failure) -> {
            if (pending.get(host.id) == result) pending.remove(host.id);
        });
        return observe(result);
    }

    private Async<Connected> open(Host host) {
        JsonObject body = new JsonObject();
        body.addProperty("endpointRevision", host.revision);
        long started = System.nanoTime();
        return api.sshHostRequest("POST", "/" + host.id + "/admit", body, authority).thenCompose(payload -> {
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
                            return new Connected(host, serviceId, serviceEpoch, link, client, rows);
                        });
                        admitted.whenComplete((connected, failure) -> { if (failure != null) link.close(); });
                        return admitted;
                    });
        });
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
            Map<String, Workspace> seen = new LinkedHashMap<>();
            for (ControllerWorkspace workspace : rows) {
                if (workspace.removing() || !"remotely".equals(workspace.product())) continue;
                if (!connected.serviceId.equals(workspace.scope().serviceId()) || !connected.serviceEpoch.equals(workspace.scope().epoch())) throw invalid();
                String id = hostId + "/" + workspace.scope().workspaceId();
                Workspace previous = workspaces.get(id);
                boolean same = previous != null && previous.binding().sameOwner(workspace.binding());
                ClientServerView view = same ? previous.view
                        : SshHostServers.view(hostId, connected.host.endpoint.getHost(), SERVER_TYPE, workspace);
                Workspace target = previous != null && previous.host.equals(connected.host) && previous.data.equals(workspace)
                        ? previous : new Workspace(connected.host, workspace, view, same ? previous.resources : new SshHostResources.Slot());
                if (seen.putIfAbsent(id, target) != null) throw invalid();
            }
            connected.catalogues.keySet().removeIf(binding -> seen.values().stream().noneMatch(workspace -> workspace.data.binding().equals(binding)));
            replaceWorkspaces(hostId, seen);
            var ready = seen.values().stream().map(workspace -> workspace.data.kind() == ControllerWorkspaceKind.PROFILE
                    ? catalogue(connected, workspace.binding()).handle((ignored, failure) -> null)
                    : workspace.loadAppearance()).toArray(Async<?>[]::new);
            return Async.allOf(ready).thenApply(ignored -> {
                if (!active() || connections.get(hostId) != connected) throw new Async.Cancellation();
                return seen.values().stream().filter(workspace -> SshHostServers.visible(workspace.data)).map(workspace -> workspace.view).toList();
            });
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
        return SshHostCreation.create(owner.creationProfile(), kind,
                request -> owner.contentTask(operation, request, input, type, ControllerOperation.class),
                () -> originalProfile(owner), scheduler, progress);
    }

    private Async<SshHostCreation.Profile> originalProfile(Workspace owner) {
        String hostId = owner.host.id;
        String workspaceId = owner.view.identifier;
        return hosts().thenCompose(ignored -> servers(hostId)).thenApply(ignored -> {
            Workspace replacement = workspaces.get(workspaceId);
            if (replacement == null) throw invalid();
            return replacement.creationProfile();
        });
    }

    Workspace workspace(ClientServerView server) {
        Workspace workspace = workspaces.get(server.identifier);
        return workspace == null || workspace.view != server ? null : workspace;
    }

    List<ClientServerView> terminalServers() {
        return workspaces.values().stream().filter(workspace -> workspace.currentTarget() && SshHostServers.visible(workspace.data))
                .map(Workspace::serverView).sorted(Comparator.comparing(server -> server.name, String.CASE_INSENSITIVE_ORDER)).toList();
    }

    Workspace collaborationWorkspace(Server registered) {
        if (!"SSH".equals(registered.kind())) return null;
        List<Workspace> matches = workspaces.values().stream().filter(workspace -> workspace.currentTarget()
                && SshHostServers.sharingMatches(workspace.binding().association(), registered)).limit(2).toList();
        return matches.size() == 1 ? matches.getFirst() : null;
    }

    private void replaceWorkspaces(String hostId, Map<String, Workspace> next) {
        workspaces.entrySet().removeIf(entry -> {
            if (!hostId.equals(entry.getValue().host.id) || next.containsKey(entry.getKey())) return false;
            entry.getValue().resources.close();
            return true;
        });
        next.forEach((id, target) -> {
            Workspace previous = workspaces.put(id, target);
            if (previous != null && previous.resources != target.resources) previous.resources.close();
        });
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
        return workspace == null ? Async.failed(invalid()) : workspace.health();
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

    private static Host host(JsonObject value) {
        return new Host(uuid(BrowserJson.string(value, "deviceId")), endpoint(BrowserJson.string(value, "endpoint")),
                positive(BrowserJson.string(value, "endpointRevision")));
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
        workspaces.values().forEach(workspace -> workspace.resources.close());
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
        private static final String STATUS = SshHostServers.STATUS;
        private static final String HEALTH = SshHostServers.HEALTH;
        private static final String SCOPE = "controller.server-execution.direct-scope";
        private static final String SUBMIT = SshHostServers.SUBMIT;
        private static final String FIND = "controller.server-execution.direct-find";
        private static final String CONTENT = "controller." + ContentService.FEATURE + ".";
        private static final String JOB = "controller.jobs.read";
        private static final List<String> ACTIONS = List.of("server.state", "health.read", "server.lifecycle", "server.kill", "console.command", "console.terminal",
                "files.list", "files.write", "files.upload", "files.download", "files.storage", "settings.read", "settings.write", "resources.read", WORLD_MAP);
        private final Host host;
        private final ControllerWorkspace data;
        private final ClientServerView view;
        private final SshHostResources.Slot resources;
        private final SshHostServers.Appearance appearance = new SshHostServers.Appearance();
        private final SshHostFiles files;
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
                return SshHostServers.status(Workspace.this::read);
            }

            @Override
            public Async<Void> sendCommand(ClientServerView server, String command) {
                if (server != view) return Async.failed(invalid());
                return control(ExecutionControl.Action.COMMAND, command);
            }

            @Override
            public Async<Void> setPower(ClientServerView server, String signal) {
                if (server != view || signal == null) return Async.failed(invalid());
                return SshHostServers.power(Workspace.this::read, SCOPE, FIND, signal, scheduler, Workspace.this::currentTarget);
            }
        };

        Workspace(Host host, ControllerWorkspace data, ClientServerView view, SshHostResources.Slot resources) {
            this.host = host;
            this.data = data;
            this.view = view;
            this.resources = resources;
            files = new SshHostFiles(view, () -> currentWorkspace().repairTarget(() -> true), action -> currentWorkspace().allows(action),
                    new BrowserDirectTransfers(this, actions, scheduler));
        }

        boolean allows(String action) { return ui.availability(view, action).available(); }
        SshHostFiles files() { return files; }
        ControllerBinding binding() { return data.binding(); }

        ClientServerView serverView() { return view; }

        ServerCollaborationSettingsProvider collaborationSettings(CollaborationComposition composition, Supplier<KeyValueStore> store) {
            if (!sharingReady()) return ServerCollaborationSettingsProvider.unavailable("This Controller Does Not Offer ReCollab Settings");
            return composition.sshOwner(binding().association(), view, this::sharingReady, store);
        }

        private boolean sharingReady() {
            Workspace selected = currentWorkspace();
            return selected.currentTarget() && SshHostServers.sharingReady(selected.data);
        }

        Async<ServerMetrics> metrics() { return SshHostServers.metrics(this::read); }

        ContentResourceUi resources(ResourceMarketplaceProviderAdapter marketplace, RebaseConfigStore settings) {
            if (!currentTarget()) return null;
            return resources.get(() -> new SshHostResources(view, this::controllerSource, this::controllerReceipt, scheduler, marketplace,
                    actions.persistentStore("ssh.resources." + view.identifier), settings, this::refreshResources));
        }

        private Async<Void> refreshResources() {
            Workspace target = currentWorkspace();
            return servers(host.id).<Void>thenApply(ignored -> null).exceptionallyCompose(failure ->
                    failure instanceof Async.Cancellation || !target.currentTarget() ? Async.failed(failure) : target.reconnectResources());
        }

        private Async<Void> reconnectResources() {
            RepairHandoff handoff = new RepairHandoff(this, () -> true);
            return handoff.retry(handoff::replacement, 10).thenAccept(handoff::adopt).whenComplete((ignored, failure) -> handoff.close());
        }

        AsyncServerScheduleFeature schedules() { return SshHostSchedules.create(this::controllerSource, this::controllerReceipt, scheduler); }

        BackupSettingsProvider backups(RemoteServerConfigurationTarget draft) {
            return SshHostBackups.create(this::controllerSource, this::controllerReceipt, scheduler, draft,
                    () -> SshHostServers.status(currentWorkspace()::read), null);
        }

        private SshHostServers.Source controllerSource() {
            Workspace target = workspace(view);
            return target == null || !target.currentTarget() ? null : new SshHostServers.Source(target.binding(), target::knownCatalogue,
                    () -> target.current().thenCompose(connected -> catalogue(connected, target.binding())),
                    target::invokeController);
        }

        private Async<ControllerInvocationResult> invokeController(ControllerCall<ControllerInvoke> call) {
            return current().thenCompose(connected -> {
                Async<ControllerCatalogue> loaded = connected.catalogues.get(binding());
                return connected.client.invoke(call).whenComplete((unused, failure) -> {
                    ControllerCatalogue known = loaded == null ? null : loaded.getNow(null);
                    if (failure != null && known != null && known.stamp().equals(call.input().catalogueStamp())) connected.catalogues.remove(binding(), loaded);
                });
            });
        }

        private Async<ControllerOperation> controllerReceipt(ControllerScope scope, String feature, ControllerRequest request) {
            Workspace target = workspace(view);
            if (target == null || !target.data.scope().equals(scope)) return Async.failed(new Async.Cancellation());
            Async<ControllerOperation> received = target.receipt(feature, request);
            if (!ContentService.FEATURE.equals(feature)) return received;
            return received.exceptionallyCompose(failure -> {
                if (failure instanceof Async.Cancellation || !target.currentTarget()) return Async.failed(failure);
                return target.reconnectResources().thenCompose(ignored -> {
                    Workspace replacement = workspace(view);
                    return replacement != null && replacement.data.scope().equals(scope)
                            ? replacement.receipt(feature, request) : Async.failed(new Async.Cancellation());
                });
            });
        }

        private ControllerCatalogue knownCatalogue() {
            Connected connected = connections.get(host.id);
            Async<ControllerCatalogue> pending = connected == null ? null : connected.catalogues.get(data.binding());
            return pending == null ? null : pending.getNow(null);
        }

        private Async<Void> loadAppearance() { return appearance.load(this::read, view, this::currentTarget); }

        SshHostWorldMap worldMap() {
            Workspace owner = currentWorkspace();
            var source = owner.controllerSource();
            return source == null ? null : new SshHostWorldMap(source, owner::currentTarget);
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
                case "resources.read" -> operation(catalogue, SshHostServers.RESOURCES) != null;
                case "server.lifecycle", "server.kill", "console.command" -> operation(catalogue, SCOPE) != null
                        && operation(catalogue, SUBMIT) != null && operation(catalogue, FIND) != null;
                case "console.terminal" -> streams && SshHostConsole.supported(catalogue, SCOPE);
                case "files.list", "files.write", "files.storage" -> SshHostFiles.supports(catalogue, action);
                case "files.upload" -> streams && operation(catalogue, CONTENT + "files-query") != null
                        && operation(catalogue, CONTENT + "files-upload") != null && operation(catalogue, CONTENT + "files-ready") != null
                        && operation(catalogue, CONTENT + "files-transfer") != null && operation(catalogue, JOB) != null;
                case "files.download" -> streams && operation(catalogue, CONTENT + "files-query") != null
                        && operation(catalogue, CONTENT + "files-download") != null && operation(catalogue, CONTENT + "files-ready") != null
                        && operation(catalogue, CONTENT + "files-transfer") != null && operation(catalogue, CONTENT + "files-read-batch") != null;
                case "settings.read" -> SshHostSettings.supports(catalogue, action);
                case "settings.write" -> SshHostSettings.supports(catalogue, action) && operation(catalogue, JOB) != null;
                case WORLD_MAP -> SshHostWorldMap.supported(catalogue);
                default -> false;
            };
        }

        private ControllerCatalogue.Entry operation(ControllerCatalogue catalogue, String id) {
            return SshHostServers.operation(catalogue, id);
        }

        private Async<Void> control(ExecutionControl.Action action, String command) {
            return SshHostServers.control(this::read, SCOPE, FIND, action, command, scheduler, this::currentTarget);
        }

        TerminalSessionProvider terminal() {
            return SshHostConsole.provider(view.name, () -> currentTarget() && allows("console.terminal"), this::read, SCOPE,
                    (input, output) -> streamRead(SshHostConsole.OUTPUT, input, ServerExecutionRequests.Output.class, LinkLane.STREAMS, bytes -> Async.supply(() -> {
                        if (!currentTarget()) throw new Async.Cancellation();
                        if (bytes.length != 0) output.accept(new String(bytes, StandardCharsets.UTF_8));
                        return null;
                    })).thenCompose(stream -> {
                        Async<Void> completion = stream.completion();
                        completion.whenComplete((ignored, failure) -> stream.close());
                        return completion;
                    }));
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

        boolean supportsRepair(String repair) {
            Connected connected = connections.get(host.id);
            Async<ControllerCatalogue> pending = connected == null ? null : connected.catalogues.get(data.binding());
            ControllerCatalogue known = pending == null ? null : pending.getNow(null);
            return currentTarget() && known != null && connected.link.available()
                    && SshHostRepairs.supported(known, repair, operation(known, JOB) != null);
        }

        Async<Void> repair(String repair, BooleanSupplier selected) {
            if (!selected.getAsBoolean() || !supportsRepair(repair)) return Async.failed(new UnsupportedOperationException("Server Repair Is Unavailable"));
            if (!SshHostRepairs.changesBinding(repair)) return SshHostRepairs.repair(repairTarget(selected), repair, supportsRepair("java-runtime"));
            RepairHandoff handoff = new RepairHandoff(this, selected);
            var target = new SshHostRepairs.Target(data.binding(), this::read, this::submitRepair, handoff::receipt, scheduler, handoff::current);
            return SshHostRepairs.repair(target, repair, supportsRepair("java-runtime"))
                    .thenCompose(ignored -> handoff.refresh()).whenComplete((ignored, failure) -> handoff.close());
        }

        private Async<ServerHealth> health() {
            return read(HEALTH, new ServerExecutionRequests.Empty(), ServerExecutionRequests.Empty.class, ServerHealth.class)
                    .thenCompose(value -> supportsRepair("java-runtime") ? SshHostJava.health(repairTarget(() -> true), value) : Async.completed(value));
        }

        private SshHostRepairs.Target repairTarget(BooleanSupplier selected) {
            return new SshHostRepairs.Target(data.binding(), this::read, this::submitRepair, this::repairReceipt, scheduler,
                    () -> selected.getAsBoolean() && currentTarget());
        }

        private Async<ControllerOperation> repairReceipt(String feature, ControllerRequest request) {
            return "java".equals(feature) ? read("controller.java.result", request, ControllerRequest.class, ControllerJava.Result.class)
                    .thenApply(ControllerJava.Result::operation) : receipt(feature, request);
        }

        private <Q> Async<ControllerOperation> submitRepair(String operation, ControllerRequest request, Q input, Class<Q> type) {
            return invoke(operation, request, input, type).thenApply(value -> CODECS.require(ControllerOperation.class).decode(value.value()));
        }

        private SshHostCreation.Profile creationProfile() {
            return new SshHostCreation.Profile(data.binding(), request -> receipt(ContentService.FEATURE, request),
                    request -> content("outcome", new ContentModels.OperationRequest(request), ContentModels.OperationRequest.class, ContentModels.Outcome.class),
                    binding -> {
                        Workspace published = workspaces.get(host.id + "/" + binding.scope().workspaceId());
                        return published == null ? null : new SshHostCreation.Published(published.data, published.view);
                    }, this::currentTarget);
        }

        ControllerOperation checkReceipt(ControllerRequest request, String feature, String kind, ControllerOperation receipt) {
            return SshHostCreation.checkReceipt(data.scope(), request, feature, kind, receipt);
        }

        Async<ControllerOperation> settle(ControllerRequest request, String feature, String kind, Async<ControllerOperation> submit,
                                           Supplier<Async<ControllerOperation>> receipt) {
            return SshHostCreation.settle(data.scope(), feature, request, kind, submit, receipt, this::currentTarget, scheduler, null);
        }

        Async<ControllerOperation> receipt(String feature, ControllerRequest request) {
            return invoke(JOB, newRequest(), receiptInput(feature, request)).thenApply(value -> CODECS.require(ControllerOperation.class).decode(value.value()));
        }

        private JsonObject receiptInput(String feature, ControllerRequest request) {
            JsonObject input = new JsonObject();
            input.addProperty("feature", feature);
            input.add("request", CODECS.require(ControllerRequest.class).encode(request));
            return input;
        }

        private Workspace currentWorkspace() {
            Workspace resident = workspaces.get(view.identifier);
            return resident != null && resident.view == view && binding().sameOwner(resident.binding()) ? resident : this;
        }

        boolean selected() { return currentWorkspace().currentTarget(); }

        Async<JsonObject> settingsRequest(String action, JsonObject arguments) {
            Workspace selected = currentWorkspace();
            if (!selected.currentTarget()) return Async.failed(new Async.Cancellation());
            if (!"settings.save".equals(action)) {
                var target = selected.repairTarget(() -> true);
                return SshHostSettings.request(target, false, action, arguments, () -> Async.completed(target));
            }
            RepairHandoff handoff = new RepairHandoff(selected, this::selected);
            var target = new SshHostRepairs.Target(selected.binding(), selected::read, selected::submitRepair,
                    handoff::receipt, scheduler, handoff::current);
            return SshHostSettings.request(target, selected.allows("settings.write"), action, arguments,
                    () -> handoff.refresh().thenApply(ignored -> currentWorkspace().repairTarget(() -> true)))
                    .whenComplete((ignored, failure) -> handoff.close());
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
                return operation.apply(connected, SshHostServers.call(catalogue, selected, id, request, input));
            }));
        }
    }

    private final class RepairHandoff implements AutoCloseable {
        private final Workspace original;
        private final BooleanSupplier selected;
        private final Connected previous;
        private Repaired replacement;
        private boolean closed;

        private RepairHandoff(Workspace original, BooleanSupplier selected) {
            this.original = original;
            this.selected = selected;
            previous = connections.get(original.host.id);
        }

        private boolean current() {
            Host resident = hosts.get(original.host.id);
            return !closed && selected.getAsBoolean() && original.currentTarget() && resident != null && original.host.endpoint.equals(resident.endpoint);
        }

        private Async<ControllerOperation> receipt(String feature, ControllerRequest request) {
            if (!"settings".equals(feature)) return original.repairReceipt(feature, request);
            if (replacement != null || !previous.link.available()) return readReceipt(feature, request);
            return catalogue(previous, original.binding()).thenCompose(known -> readReceipt(previous, known, feature, request))
                    .exceptionallyCompose(failure -> readReceipt(feature, request));
        }

        private Async<ControllerOperation> readReceipt(String feature, ControllerRequest request) {
            return retry(() -> replacement().thenCompose(value -> readReceipt(value.connection(), value.catalogue(), feature, request)), 10);
        }

        private Async<ControllerOperation> readReceipt(Connected connected, ControllerCatalogue catalogue, String feature, ControllerRequest request) {
            if (!current()) return Async.failed(new Async.Cancellation());
            ControllerCatalogue.Entry entry = SshHostServers.operation(catalogue, Workspace.JOB);
            if (entry == null) return Async.failed(invalid());
            return connected.client.invoke(SshHostServers.call(catalogue, entry, Workspace.JOB, original.newRequest(), original.receiptInput(feature, request)))
                    .thenApply(reply -> CODECS.require(ControllerOperation.class).decode(reply.value()));
        }

        private Async<Repaired> replacement() {
            if (!current()) return Async.failed(new Async.Cancellation());
            if (replacement != null && replacement.connection().link.available()) return Async.completed(replacement);
            discard();
            return api.sshHostRequest("GET", "", null, authority).thenCompose(body -> {
                Host match = null;
                for (JsonElement item : BrowserJson.array(body)) {
                    Host observed = host(BrowserJson.object(item));
                    if (!original.host.id.equals(observed.id)) continue;
                    if (match != null || !original.host.endpoint.equals(observed.endpoint)) throw invalid();
                    match = observed;
                }
                if (!current() || match == null) return Async.failed(invalid());
                return open(match);
            }).thenCompose(connected -> {
                Async<Repaired> admission = connected.workspaces().thenCompose(rows -> {
                    ControllerWorkspace updated = SshHostRepairs.repairWorkspace(original.binding(), rows);
                    return catalogue(connected, updated.binding()).thenApply(known -> {
                        if (!current()) throw new Async.Cancellation();
                        return replacement = new Repaired(connected, updated, known, rows);
                    });
                });
                admission.whenComplete((ignored, failure) -> { if (failure != null) connected.link.close(); });
                return admission;
            });
        }

        private <T> Async<T> retry(Supplier<Async<T>> attempt, int remaining) {
            if (!current()) return Async.failed(new Async.Cancellation());
            return attempt.get().exceptionallyCompose(failure -> {
                discard();
                if (!current() || remaining == 1) return Async.failed(failure);
                Async<Void> delay = Async.pending();
                TaskScheduler.ScheduledTask task = scheduler.schedule(() -> delay.complete(null), Duration.ofMillis(600));
                return delay.onCancel(task::cancel).thenCompose(ignored -> retry(attempt, remaining - 1));
            });
        }

        private Async<Void> refresh() {
            if (!current()) return Async.failed(new Async.Cancellation());
            if (replacement != null && replacement.connection().link.available() && !original.binding().equals(replacement.workspace().binding())) {
                return Async.supply(() -> { adopt(replacement); return null; });
            }
            return previous.client.workspaces().handle((rows, failure) -> failure == null && Arrays.stream(rows)
                    .anyMatch(row -> SshHostServers.visible(row) && original.binding().equals(row.binding()))).thenCompose(unchanged -> {
                if (unchanged) return Async.completed(null);
                return retry(this::replacement, 10).thenAccept(this::adopt);
            });
        }

        private void adopt(Repaired value) {
            if (!current() || !value.connection().link.available()) throw new Async.Cancellation();
            Connected next = value.connection();
            Map<String, Workspace> refreshed = new LinkedHashMap<>();
            for (ControllerWorkspace row : value.rows()) {
                if (row.removing() || !"remotely".equals(row.product())) continue;
                if (!next.serviceId.equals(row.scope().serviceId()) || !next.serviceEpoch.equals(row.scope().epoch())) throw invalid();
                String id = next.host.id + "/" + row.scope().workspaceId();
                Workspace resident = workspaces.get(id);
                boolean same = resident != null && resident.binding().sameOwner(row.binding());
                ClientServerView view = same ? resident.view
                        : SshHostServers.view(next.host.id, next.host.endpoint.getHost(), SERVER_TYPE, row);
                if (refreshed.putIfAbsent(id, new Workspace(next.host, row, view, same ? resident.resources : new SshHostResources.Slot())) != null) throw invalid();
            }
            Workspace repaired = refreshed.get(original.view.identifier);
            if (repaired == null || repaired.view != original.view || !repaired.binding().equals(value.workspace().binding())) throw invalid();
            Async<Connected> opening = pending.remove(next.host.id);
            if (opening != null) opening.cancel();
            hosts.put(next.host.id, next.host);
            Connected former = connections.put(next.host.id, next);
            replaceWorkspaces(next.host.id, refreshed);
            replacement = null;
            if (former != null && former != next) former.link.close();
            if (previous != null && previous != former && previous != next) previous.link.close();
        }

        private void discard() {
            Repaired value = replacement;
            replacement = null;
            if (value != null) value.connection().link.close();
        }

        @Override public void close() {
            closed = true;
            discard();
        }
    }

    private record Repaired(Connected connection, ControllerWorkspace workspace, ControllerCatalogue catalogue, ControllerWorkspace[] rows) { }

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
            if (ControllerNativeRecovery.PATH.equals(path)) return Async.failed(new ControllerNativeRecovery.Unsupported());
            if ("/controller/catalogue".equals(path) && request instanceof ControllerBinding binding) {
                return link.request("controller.catalogue", binding.scope().workspaceId(), new JsonObject()).thenApply(value -> decode(value, "catalogue", response));
            }
            if ("/controller/invoke".equals(path) && request instanceof ControllerCall<?> call && call.input() instanceof ControllerInvoke input
                    && response == ControllerInvocationResult.class) {
                ControllerCall<ControllerInvoke> invoke = new ControllerCall<>(call.request(), call.binding(), call.revision(), input);
                JsonObject parameters = new JsonObject();
                parameters.add("call", encode(invoke));
                String workspace = call.binding().scope().workspaceId();
                return (ServerExecutionActions.launch(input)
                        ? link.request("controller.invoke", workspace, parameters, Duration.ofSeconds(ServerExecutionActions.LAUNCH_SECONDS))
                        : link.request("controller.invoke", workspace, parameters)).thenApply(value -> decode(value, "controllerInvoke", response));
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
