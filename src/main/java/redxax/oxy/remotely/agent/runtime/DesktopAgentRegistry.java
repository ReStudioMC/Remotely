package redxax.oxy.remotely.agent.runtime;

import restudio.rebase.agent.AgentContext;
import restudio.rebase.agent.AgentException;
import restudio.rebase.agent.AgentResult;
import restudio.rebase.agent.AgentTarget;
import restudio.rebase.agent.files.AgentFileRegistry;
import restudio.rebase.agent.files.AgentFileDisclosure;
import restudio.rebase.agent.resources.JvmResourceCollectionPreview;
import restudio.rebase.agent.resources.ResourceAgentTarget;
import restudio.rebase.agent.server.AgentServerRegistry;
import restudio.rebase.agent.server.AgentControllerTools;
import restudio.rebase.backend.feature.ControllerUiAccess;
import restudio.rebase.controller.ControllerCatalogue;
import restudio.rebase.controller.ControllerTransport;
import restudio.rebase.controller.ControllerOwner;
import restudio.rebase.controller.ControllerBinding;
import restudio.rebase.settings.ControllerSettingsClient;
import restudio.rebase.settings.ControllerSettingsModels;
import restudio.rebase.agent.server.AgentServerLogs;
import restudio.rebase.backend.CapabilityDescriptor;
import restudio.rebase.backend.ExecutionStatus;
import restudio.rebase.backend.FileSpace;
import restudio.rebase.backend.FileSystemProvider;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.backend.RootedFileSystem;
import restudio.rebase.backend.ServerBackend;
import restudio.rebase.backend.feature.ExecutionControl;
import restudio.rebase.backend.feature.PlayerManagementFeature;
import restudio.rebase.backend.feature.ResourceCollectionFeature;
import restudio.rebase.backend.feature.ServerHealthFeature;
import restudio.rebase.backend.feature.ResourceUsageFeature;
import restudio.rebase.backend.impl.LocalBackend;
import restudio.rebase.backend.impl.SshBackend;
import restudio.rebase.health.ServerHealth;
import restudio.rebase.instance.Instance;
import restudio.rebase.instance.InstanceManager;
import restudio.rebase.instance.InstanceLogger;
import restudio.rebase.instance.OwnerPublications;
import restudio.rebase.restudio.ReStudio.AuthorityPublication;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rebase.resource.ResourceType;
import restudio.rebase.resource.marketplace.JvmResourceMarketplaceProvider;
import restudio.rebase.resource.provider.ResourceCompatibilityTokens;
import restudio.rebase.util.Executors;
import restudio.rebase.util.RebaseLogger;
import restudio.rebase.util.ssh.SSHManager;
import restudio.rescreen.platform.Async;

import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import restudio.resync.contract.canonical.CanonicalDigests;
import java.util.LinkedHashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Comparator;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

public final class DesktopAgentRegistry implements AgentServerRegistry, AgentFileRegistry, AutoCloseable {
    private final InstanceManager instances;
    private final OwnerPublications authority = new OwnerPublications();
    private final Object publicationLock = new Object();
    private final Runnable invalidation = this::refresh;
    private volatile Prepared resident = new Prepared("", new Snapshot("loading", List.of()), Map.of(), Map.of(), true, "Server Catalog Is Loading");
    private long generation;
    private String requestedRevision;
    private boolean admitting;
    private boolean closed;
    private DesktopAgentWorkspace workspaces;
    private final Map<String, AutoCloseable> controllerObservations = new LinkedHashMap<>();

    public DesktopAgentRegistry(InstanceManager instances) {
        this.instances = Objects.requireNonNull(instances, "instances");
        instances.addCatalogListener(invalidation);
        refresh();
    }

    @Override
    public Snapshot snapshot() {
        return resident.snapshot();
    }

    @Override
    public boolean ready() {
        Prepared prepared = resident;
        InstanceManager.Catalog catalog = instances.catalog();
        return !closed && !prepared.loading() && prepared.detail().isEmpty() && prepared.revision().equals(catalog.revision()) && instances.catalogCurrent(catalog);
    }

    @Override
    public Admission admission() {
        Prepared prepared = resident;
        InstanceManager.Catalog catalog = instances.catalog();
        if (closed) return Admission.FAILED;
        if (prepared.loading() || !prepared.revision().equals(catalog.revision()) || !instances.catalogCurrent(catalog)) return Admission.LOADING;
        return prepared.detail().isEmpty() ? Admission.READY : Admission.FAILED;
    }

    @Override
    public String admissionFailure() {
        return admission() == Admission.FAILED ? resident.detail() : "";
    }

    @Override
    public void retryAdmission() {
        Map<ControllerTransport, ControllerUiAccess> controllers = new IdentityHashMap<>();
        for (Instance.Binding binding : instances.catalog().bindings()) {
            if (!binding.current() || binding.backend() == null) continue;
            ControllerUiAccess access = binding.backend().getFeature(ControllerUiAccess.class).orElse(null);
            if (access != null) controllers.putIfAbsent(access.transport(), access);
        }
        Async.allOf(controllers.values().stream().map(ControllerUiAccess::refresh).toArray(Async<?>[]::new))
                .whenComplete((ignored, failure) -> retry());
    }

    public AutoCloseable registerAuthorityPublication(AuthorityPublication publication) {
        return authority.register(publication);
    }

    public CapabilityDescriptor availability() {
        Prepared prepared = resident;
        InstanceManager.Catalog catalog = instances.catalog();
        String detail = prepared.revision().equals(catalog.revision()) && instances.catalogCurrent(catalog) ? prepared.detail() : "Server Catalog Is Loading";
        return detail.isEmpty() ? CapabilityDescriptor.supported("agent.servers") : CapabilityDescriptor.unavailable("agent.servers", detail);
    }

    public void retry() {
        synchronized (publicationLock) { requestedRevision = null; }
        refresh();
    }

    private void refresh() {
        boolean start;
        synchronized (publicationLock) {
            if (closed) return;
            String revision = instances.catalog().revision();
            if (revision.equals(requestedRevision)) return;
            try (OwnerPublications.Scope ignored = authority.open()) {
                requestedRevision = revision;
                generation++;
                resident = new Prepared(revision, resident.snapshot(), resident.entries(), resident.resources(), true, "Server Catalog Is Loading");
                start = !admitting;
                admitting = true;
            }
        }
        if (start) submitAdmission();
    }

    private void submitAdmission() {
        try {
            Executors.IO.execute(this::admit);
        } catch (RejectedExecutionException failure) {
            synchronized (publicationLock) {
                admitting = false;
                if (closed) return;
                try (OwnerPublications.Scope ignored = authority.open()) {
                    resident = new Prepared(requestedRevision, new Snapshot(requestedRevision + ":unavailable", List.of()), Map.of(), Map.of(), false, "Server Catalog Is Unavailable");
                }
            }
            RebaseLogger.log("Agent catalog admission failed: " + failure.getMessage());
        }
    }

    private void admit() {
        long ticket;
        Prepared previous = resident;
        synchronized (publicationLock) {
            if (closed) return;
            ticket = generation;
        }
        InstanceManager.Catalog catalog = instances.catalog();
        try {
            for (Instance.Binding binding : catalog.bindings()) {
                if (binding.current() && binding.backend() == null && local(binding.metadata()) && binding.owner().getBackend() == null) {
                    throw new IllegalStateException("The Registered Local Server Backend Is Unavailable");
                }
            }
            catalog = instances.catalog();
            synchronized (publicationLock) { ticket = generation; }
            Prepared prepared = prepare(catalog, previous);
            boolean published = false;
            synchronized (publicationLock) {
                if (closed) return;
                if (ticket == generation && instances.catalogCurrent(catalog) && prepared.revision().equals(requestedRevision)) {
                    try (OwnerPublications.Scope ignored = authority.open()) {
                        resident = prepared;
                        observeControllers(prepared);
                        admitting = false;
                        published = true;
                    }
                }
            }
            if (published) {
                if (prepared.entries().values().stream().anyMatch(entry -> !entry.controllerCurrent())) retry();
                return;
            }
        } catch (RuntimeException failure) {
            RebaseLogger.log("Agent catalog admission failed: " + failure.getMessage());
            synchronized (publicationLock) {
                if (closed) return;
                if (ticket == generation) {
                    try (OwnerPublications.Scope ignored = authority.open()) {
                        resident = new Prepared(requestedRevision, new Snapshot(requestedRevision + ":unavailable", List.of()), Map.of(), Map.of(), false, "Server Catalog Is Unavailable");
                        admitting = false;
                    }
                    return;
                }
            }
        }
        submitAdmission();
    }

    @Override
    public void close() {
        synchronized (publicationLock) {
            if (closed) return;
            try (OwnerPublications.Scope ignored = authority.open()) {
                closed = true;
                generation++;
                resident = new Prepared("closed", new Snapshot("closed", List.of()), Map.of(), Map.of(), false, "Server Catalog Is Closed");
            }
        }
        instances.removeCatalogListener(invalidation);
        synchronized (publicationLock) {
            controllerObservations.values().forEach(DesktopAgentRegistry::closeObservation);
            controllerObservations.clear();
        }
    }

    private Prepared prepare(InstanceManager.Catalog catalog, Prepared previous) {
        AgentFileDisclosure disclosure = AgentConfigurationDisclosure.prepare();
        Map<String, Entry> next = new LinkedHashMap<>();
        Map<String, ResourceAgentTarget> markets = new LinkedHashMap<>();
        for (Instance.Binding binding : catalog.bindings()) {
            Entry prior = previous.entries().get(binding.metadata().id());
            Entry entry = prior != null && prior.binding.equals(binding) && prior.controllerCurrent() ? prior : new Entry(binding, disclosure, prior);
            next.put(entry.server.id(), entry);
            if (entry.marketplace != null) {
                AgentTarget target = new AgentTarget(entry.server.id(), "server", entry.server.generation(), entry.server.revision(), entry.server.name());
                markets.put(target.id(), new ResourceAgentTarget(target, entry.marketplace, entry.loaders, entry.server.software().version(), true,
                        entry.backend.getFeature(ResourceCollectionFeature.class).map(owner -> new JvmResourceCollectionPreview(binding.owner(), owner)).orElse(null)));
            }
        }
        List<Server> servers = next.values().stream().map(entry -> entry.server).sorted(Comparator.comparing(Server::id)).toList();
        String revision = CanonicalDigests.hex(CanonicalDigests.sha256(servers.toString().getBytes(StandardCharsets.UTF_8)));
        return new Prepared(catalog.revision(), new Snapshot(revision, servers), next, markets, false, "");
    }

    private void observeControllers(Prepared prepared) {
        controllerObservations.values().forEach(DesktopAgentRegistry::closeObservation);
        controllerObservations.clear();
        for (Entry entry : prepared.entries().values()) {
            if (entry.controllerAccess == null) continue;
            controllerObservations.put(entry.server.id(), entry.controllerAccess.observe(() -> {
                if (!entry.controllerCurrent()) retry();
            }));
        }
    }

    private static void closeObservation(AutoCloseable observation) {
        try { observation.close(); }
        catch (Exception failure) { RebaseLogger.log("Agent Controller Observation Closed"); }
    }

    @Override
    public Target resolve(String serverId) {
        return current(serverId);
    }

    @Override
    public List<Root> roots(String targetId) {
        Entry entry = current(targetId);
        return entry == null ? List.of() : entry.roots;
    }

    @Override
    public Root resolve(String targetId, String rootId) {
        Entry entry = current(targetId);
        return entry == null || entry.roots.isEmpty() || !entry.roots.getFirst().id().equals(rootId) ? null : entry.roots.getFirst();
    }

    public ResourceAgentTarget resources(String targetId) {
        Prepared prepared = resident;
        Entry entry = current(prepared, targetId);
        return entry == null || !entry.connected() ? null : prepared.resources().get(targetId);
    }

    public synchronized void workspaces(DesktopAgentWorkspace owner) {
        if (workspaces != null) throw new IllegalStateException("Agent Workspace Owner Is Already Set");
        workspaces = Objects.requireNonNull(owner, "owner");
    }

    public String localDirectory(String targetId) {
        Entry entry = current(targetId);
        return entry == null || !local(entry.binding.metadata()) || entry.roots.isEmpty() || !entry.roots.getFirst().path().isAbsolute()
                ? "" : entry.roots.getFirst().path().asString();
    }

    @Override
    public Workspace workspace(String sessionId, String targetId, AgentContext.Runtime runtime) {
        Entry entry = current(targetId);
        DesktopAgentWorkspace owner;
        synchronized (this) { owner = workspaces; }
        if (entry == null || entry.roots.isEmpty()) return null;
        DesktopAgentWorkspace.View view = runtime == AgentContext.Runtime.DESKTOP && owner != null ? owner.view(sessionId) : null;
        return new Workspace("server", entry.server.backend(), runtime == AgentContext.Runtime.DESKTOP ? localDirectory(targetId) : "",
                view == null ? "" : view.directory(), view == null ? "" : view.scratch(), view == null ? "" : view.targetId());
    }

    public boolean owned(String targetId) {
        Entry entry = resident.entries().get(targetId);
        return entry != null && entry.ownedBinding() && (local(entry.binding.metadata()) || entry.connected());
    }

    private Entry current(String id) {
        return current(resident, id);
    }

    private Entry current(Prepared prepared, String id) {
        Entry entry = prepared.entries().get(id);
        Instance.Binding binding = instances.currentBinding(id);
        if (entry == null || binding == null || !binding.generation().equals(entry.server.generation())
                || !entry.ownedBinding() || !entry.controllerCurrent()) return null;
        return entry;
    }

    private record Prepared(String revision, Snapshot snapshot, Map<String, Entry> entries, Map<String, ResourceAgentTarget> resources, boolean loading, String detail) {
        private Prepared {
            entries = Map.copyOf(entries);
            resources = Map.copyOf(resources);
        }
    }

    private static boolean local(Instance.Metadata metadata) {
        return "LOCAL".equalsIgnoreCase(metadata.backend());
    }

    private static boolean supported(Instance.Binding binding) {
        return local(binding.metadata()) && binding.backend() instanceof LocalBackend
                || "SSH".equalsIgnoreCase(binding.metadata().backend()) && binding.backend() != null
                && binding.backend().getClass() == SshBackend.class;
    }

    private static String text(String value) {
        return value == null ? "" : value;
    }

    private final class Entry implements Target {
        private final Instance.Binding binding;
        private final Server server;
        private final ControllerBinding softwareBinding;
        private final ServerBackend backend;
        private final SSHManager.ConnectionBinding connection;
        private final List<Root> roots;
        private final LiveOutput output;
        private final PlayerManagementFeature playerOwner;
        private final Players players;
        private final MetricsReader metrics;
        private final JvmResourceMarketplaceProvider marketplace;
        private final Map<ResourceType, List<String>> loaders;
        private final ControllerUiAccess controllerAccess;
        private final AgentControllerTools.Target controller;

        private Entry(Instance.Binding binding, AgentFileDisclosure disclosure, Entry previous) {
            this.binding = binding;
            Instance.Metadata metadata = binding.metadata();
            backend = binding.backend();
            connection = supported(binding) && backend instanceof SshBackend ssh ? ssh.captureConnection() : null;
            boolean supported = supported(binding) && connectionCurrent();
            controllerAccess = supported ? backend.getFeature(ControllerUiAccess.class).orElse(null) : null;
            ControllerCatalogue catalogue = controllerAccess == null ? null : controllerAccess.catalogue();
            controller = catalogue == null ? null : new AgentControllerTools.Target(controllerAccess, AgentControllerTools.admit(catalogue));
            Software software = new Software(text(metadata.software()), text(metadata.version()), text(metadata.build()), text(metadata.loader()), text(metadata.loaderVersion()));
            softwareBinding = controllerAccess != null && controllerAccess.owner("settings") == ControllerOwner.SERVICE ? controllerAccess.binding() : null;
            if (softwareBinding != null) {
                if (previous != null && softwareBinding.equals(previous.softwareBinding)) software = previous.server.software();
                else {
                    ControllerSettingsClient settings = new ControllerSettingsClient(controllerAccess.transport(), controllerAccess::binding, () -> controllerAccess.revision("settings"));
                    ControllerSettingsModels.Snapshot configured = JvmAsyncBridge.toFuture(controllerAccess.ready("settings").thenCompose(ignored -> settings.snapshot())).orTimeout(30, TimeUnit.SECONDS).join();
                    if (!softwareBinding.equals(configured.binding())) throw new IllegalStateException("Server Software Ownership Changed");
                    ControllerSettingsModels.Values values = configured.values();
                    software = new Software(text(values.software()), text(values.version()), text(values.build()), text(values.loader()), text(values.loaderVersion()));
                }
            }
            server = new Server(metadata.id(), text(metadata.name()), text(metadata.backend()), binding.generation(),
                    binding.generation() + ":" + (catalogue == null ? "legacy" : catalogue.stamp()), software);
            FileSystemProvider files = supported ? backend.getFileSystem() : null;
            RemotePath root = metadata.path() == null || metadata.path().isBlank() ? null : RemotePath.of(metadata.path());
            boolean mapped = root != null && root.isAbsolute() && supported && (!local(metadata) || Path.of(metadata.path()).isAbsolute());
            RootedFileSystem rooted = mapped && files != null ? files.rooted() : null;
            roots = root == null ? List.of() : List.of(new Root("server", "Server Files", binding.generation(),
                    new FileSpace(metadata.backend(), supported ? local(metadata) ? "local" : "instance:" + metadata.id() : "", metadata.id(), "", root.value()), root, rooted, disclosure));
            InstanceLogger logger = supported ? binding.owner().getLogger() : null;
            output = logger == null ? null : query -> {
                if (!connected()) return Async.failed(new IllegalStateException("The Server Connection Changed"));
                InstanceLogger.LiveSnapshot snapshot = logger.snapshotLiveLog(query.maxLines(), query.maxBytes());
                return Async.completed(new AgentServerLogs.Snapshot("live-output", "retained-tail", Long.toString(snapshot.revision()),
                        snapshot.lines().stream().map(line -> new AgentServerLogs.Line(line.number(), line.text(), line.partial())).toList(),
                        snapshot.scannedBytes(), snapshot.truncated()));
            };
            playerOwner = supported ? backend.getFeature(PlayerManagementFeature.class).orElse(null) : null;
            players = playerOwner == null ? null : () -> {
                if (!connected() || backend.getFeature(PlayerManagementFeature.class).orElse(null) != playerOwner) return Async.failed(new IllegalStateException("The Player Provider Changed"));
                return JvmAsyncBridge.fromFuture(playerOwner.snapshot()).thenApply(snapshot -> {
                    if (!connected() || backend.getFeature(PlayerManagementFeature.class).orElse(null) != playerOwner) throw new IllegalStateException("The Player Provider Changed");
                    return snapshot;
                });
            };
            ExecutionControl execution = supported ? backend.getFeature(ExecutionControl.class).orElse(null) : null;
            ResourceUsageFeature resources = supported ? backend.getFeature(ResourceUsageFeature.class).orElse(null) : null;
            if (execution != null && resources != null) {
                metrics = () -> execution.scope().thenCompose(before -> JvmAsyncBridge.fromFuture(resources.getResources()).thenCompose(value -> execution.scope().thenApply(after -> {
                    if (!ownedBinding() || !before.equals(after) || backend.getFeature(ExecutionControl.class).orElse(null) != execution
                            || backend.getFeature(ResourceUsageFeature.class).orElse(null) != resources) throw new AgentException(AgentResult.Status.STALE, "The Server Changed While Reading Metrics");
                    boolean memory = resources.capability("resources.memory").available();
                    boolean cpu = resources.capability("resources.cpu").available();
                    return new Metrics(before.epoch(), before.generation(), memory ? value.memoryBytes() : null, cpu ? value.cpuPercent() : null,
                            value.memoryLimitBytes() > 0 ? value.memoryLimitBytes() : null, memory || cpu ? value.uptimeMs() : null);
                })));
            } else metrics = null;
            marketplace = supported && local(metadata) ? new JvmResourceMarketplaceProvider(binding.owner(), true) : null;
            Map<ResourceType, List<String>> compatibility = new LinkedHashMap<>();
            List<String> mods = metadata.compatibility().stream().filter(ResourceCompatibilityTokens::isModded).toList();
            List<String> plugins = metadata.compatibility().stream().filter(ResourceCompatibilityTokens::isPlugin).toList();
            if (!mods.isEmpty()) compatibility.put(ResourceType.MOD, mods);
            if (!plugins.isEmpty()) compatibility.put(ResourceType.PLUGIN, plugins);
            if (metadata.compatibility().stream().noneMatch(ResourceCompatibilityTokens::isProxy)) compatibility.put(ResourceType.DATA_PACK, List.of());
            loaders = Map.copyOf(compatibility);
        }

        private boolean controllerCurrent() {
            try { return controllerAccess == null || (controller == null ? controllerAccess.catalogue() == null : controller.current()); }
            catch (RuntimeException unavailable) { return false; }
        }

        @Override public AgentControllerTools.Target controller() { return controller; }

        @Override
        public Server server() {
            return server;
        }

        @Override
        public boolean connected() {
            return ownedBinding() && (connection != null || backend.isConnected());
        }

        private boolean connectionCurrent() {
            return connection == null || connection.current();
        }

        private boolean ownedBinding() {
            Instance.Binding live = instances.currentBinding(server.id());
            return live != null && binding.current() && live.generation().equals(server.generation())
                    && live.backend() == backend && supported(binding) && connectionCurrent();
        }

        @Override
        public CapabilityDescriptor statusAvailability() {
            return connected() && backend.getExecution() != null ? CapabilityDescriptor.supported("server.status")
                    : CapabilityDescriptor.unavailable("server.status", "The Server Has No Current Registered Connection Binding");
        }

        @Override
        public Async<ExecutionStatus> status() {
            if (!statusAvailability().available()) return Async.failed(new IllegalStateException("The Server Connection Changed"));
            return JvmAsyncBridge.fromFuture(backend.getExecution().getStatus());
        }

        @Override
        public CapabilityDescriptor healthAvailability() {
            return connected() && backend.getFeature(ServerHealthFeature.class).isPresent() ? CapabilityDescriptor.supported("server.health")
                    : CapabilityDescriptor.unavailable("server.health", "The Current Server Owner Has No Health Checks");
        }

        @Override
        public Async<ServerHealth> health() {
            if (!healthAvailability().available()) return Async.failed(new IllegalStateException("The Server Connection Changed"));
            return JvmAsyncBridge.fromFuture(backend.getFeature(ServerHealthFeature.class).orElseThrow().checkHealth());
        }

        @Override
        public ExecutionControl executionControl() {
            return connected() ? backend.getFeature(ExecutionControl.class).orElse(null) : null;
        }

        @Override
        public MetricsReader metrics() {
            return connected() ? metrics : null;
        }

        @Override
        public LiveOutput liveOutput() {
            return connected() ? output : null;
        }

        @Override
        public Players players() {
            return connected() && backend.getFeature(PlayerManagementFeature.class).orElse(null) == playerOwner ? players : null;
        }
    }
}
