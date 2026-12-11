package redxax.oxy.remotely.agent.runtime;

import redxax.oxy.remotely.agent.resync.ReSyncAgentScope;
import redxax.oxy.remotely.data.flow.FlowManager;
import redxax.oxy.remotely.data.flow.ReSyncConnectionManager.LiveBridge;
import restudio.rebase.agent.runtime.AgentWorkspace;
import restudio.rebase.agent.AgentAuthority.TaskOwner;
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
import restudio.rebase.controller.ControllerScope;
import restudio.rebase.settings.ControllerSettingsClient;
import restudio.rebase.settings.ControllerSettingsModels;
import restudio.rebase.agent.server.AgentServerLogs;
import restudio.rebase.backend.CapabilityDescriptor;
import restudio.rebase.backend.CapabilityIds;
import restudio.rebase.backend.ExecutionProvider;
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
import restudio.rebase.backend.impl.ReStudioBackend;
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
import restudio.resync.contract.canonical.CanonicalDigests;

import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.IdentityHashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Comparator;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

public final class DesktopAgentRegistry implements AgentServerRegistry, AgentFileRegistry, AutoCloseable {
    private final InstanceManager instances;
    private final Executor worker;
    private final Supplier<List<Instance>> hostedInstances;
    private final OwnerPublications authority = new OwnerPublications();
    private final Object publicationLock = new Object();
    private final Runnable invalidation = this::refresh;
    private final AtomicLong hostedRevision = new AtomicLong();
    private final Runnable hostedInvalidation = () -> {
        hostedRevision.incrementAndGet();
        refresh();
    };
    private Catalog selectedCatalog;
    private volatile Prepared resident = new Prepared("", new Snapshot("loading", List.of()), Map.of(), Map.of(), true, "Server Catalog Is Loading");
    private long generation;
    private String requestedRevision;
    private boolean admitting;
    private volatile boolean closed;
    private Async<?> preparation;
    private Async<Void> admissionReady = Async.pending();
    private Async<Void> admissionRefresh = Async.completed(null);
    private AgentWorkspace workspaces;
    private volatile BridgeView bridgeView;

    private record BridgeView(Snapshot base, LiveBridge bridge, String name, Snapshot snapshot, Target target) {}

    private record BridgeTarget(Server server) implements Target {
        @Override public boolean connected() { return true; }
        @Override public CapabilityDescriptor statusAvailability() { return CapabilityDescriptor.unavailable("server.status", "ReSync Only"); }
        @Override public CapabilityDescriptor healthAvailability() { return CapabilityDescriptor.unavailable("server.health", "ReSync Only"); }
        @Override public Async<ExecutionStatus> status() { return Async.failed(new IllegalStateException("ReSync Only")); }
        @Override public Async<ServerHealth> health() { return Async.failed(new IllegalStateException("ReSync Only")); }
    }
    private final Map<String, ControllerObservation> controllerObservations = new LinkedHashMap<>();

    public DesktopAgentRegistry(InstanceManager instances) {
        this(instances, Executors.IO, List::of);
    }

    DesktopAgentRegistry(InstanceManager instances, Executor worker, Supplier<List<Instance>> hostedInstances) {
        this.worker = Objects.requireNonNull(worker, "worker");
        this.instances = Objects.requireNonNull(instances, "instances");
        this.hostedInstances = Objects.requireNonNull(hostedInstances, "hostedInstances");
        instances.addCatalogListener(invalidation);
        refresh();
    }

    @Override
    public Snapshot snapshot() {
        refresh();
        Snapshot base = resident.snapshot();
        BridgeView view = bridgeView(base);
        return view == null ? base : view.snapshot();
    }

    private BridgeView bridgeView(Snapshot base) {
        FlowManager flows = FlowManager.getInstance();
        LiveBridge bridge = closed || flows == null ? null : flows.liveBridge();
        if (bridge == null || bridge.resolving() || !flows.isFlowClientConnected(bridge.serverId())
            || !bridge.targetId().isBlank() && base.server(bridge.targetId()) != null && ownedEntry(bridge.targetId())) return null;
        Server known = base.server(bridge.targetId());
        String name = known == null ? flows.studioServerName(bridge.serverId()) : known.name();
        if (name.isBlank() || name.equals(bridge.serverId()) || name.length() > 256 || name.chars().anyMatch(Character::isISOControl)) name = "Live Server";
        BridgeView prior = bridgeView;
        if (prior != null && prior.base() == base && prior.bridge() == bridge && prior.name().equals(name)) return prior;
        String id = ReSyncAgentScope.liveId(bridge.serverId());
        if (base.server(id) != null) return null;
        String generation = "bridge:" + bridge.generation() + ":" + bridge.serverId();
        Server server = new Server(id, name, "ReSync Only", generation, generation, new Software("", "", "", "", ""));
        List<Server> servers = new ArrayList<>();
        servers.add(server);
        servers.addAll(base.servers());
        String revision = CanonicalDigests.hex(CanonicalDigests.sha256((base.revision() + server).getBytes(StandardCharsets.UTF_8)));
        BridgeView next = new BridgeView(base, bridge, name, new Snapshot(revision, servers), new BridgeTarget(server));
        bridgeView = next;
        return next;
    }

    private Target bridgeTarget(String id) {
        if (!ReSyncAgentScope.restricted(id)) return null;
        BridgeView view = bridgeView(resident.snapshot());
        return view != null && view.target().server().id().equals(id) ? view.target() : null;
    }

    private Catalog catalog() {
        synchronized (publicationLock) {
            Catalog previous = selectedCatalog;
            if (closed) return previous;
            InstanceManager.Catalog local = instances.catalog();
            List<Instance> hosted = hostedInstances.get();
            Set<Instance> members = previous == null ? Set.of() : previous.members();
            if (previous == null || previous.hosted() != hosted) {
                Set<Instance> updated = Collections.newSetFromMap(new IdentityHashMap<>());
                updated.addAll(hosted);
                for (Instance instance : members) if (!updated.contains(instance)) instance.removeBackendListener(hostedInvalidation);
                for (Instance instance : updated) if (!members.contains(instance)) instance.addBackendListener(hostedInvalidation);
                members = updated;
                hostedRevision.incrementAndGet();
            }
            long revision = hostedRevision.get();
            if (previous != null && previous.local() == local && previous.hosted() == hosted && previous.hostedRevision() == revision) return previous;
            Map<String, Instance.Binding> bindings = new LinkedHashMap<>(local.index());
            Map<String, Instance.Binding> hostedBindings = new LinkedHashMap<>();
            Set<String> ambiguous = new HashSet<>();
            for (Instance instance : hosted) {
                Instance.Binding binding = instance.catalogBinding();
                if (binding == null || !hosted(binding) || !binding.current()) continue;
                String id = agentId(binding);
                if (bindings.putIfAbsent(id, binding) != null) ambiguous.add(id);
                else hostedBindings.put(id, binding);
            }
            ambiguous.forEach(bindings::remove);
            ambiguous.forEach(hostedBindings::remove);
            selectedCatalog = new Catalog(local, hosted, members, revision, local.revision() + ":hosted:" + revision,
                    List.copyOf(bindings.values()), Map.copyOf(bindings), Map.copyOf(hostedBindings));
            if (previous == null ? !hosted.isEmpty() : previous.hostedRevision() != revision) {
                FlowManager flows = FlowManager.getInstance();
                if (flows != null) flows.refreshLiveBridge();
            }
            return selectedCatalog;
        }
    }

    private boolean catalogCurrent(Catalog catalog) {
        return catalog == catalog() && instances.catalogCurrent(catalog.local());
    }

    private record Catalog(InstanceManager.Catalog local, List<Instance> hosted, Set<Instance> members, long hostedRevision,
                           String revision, List<Instance.Binding> bindings, Map<String, Instance.Binding> index, Map<String, Instance.Binding> hostedBindings) { }

    @Override
    public boolean ready() {
        Prepared prepared = resident;
        Catalog catalog = catalog();
        return !closed && !prepared.loading() && prepared.detail().isEmpty() && prepared.revision().equals(catalog.revision()) && catalogCurrent(catalog);
    }

    @Override
    public Admission admission() {
        Prepared prepared = resident;
        Catalog catalog = catalog();
        if (closed) return Admission.FAILED;
        if (prepared.loading() || !prepared.revision().equals(catalog.revision()) || !catalogCurrent(catalog)) return Admission.LOADING;
        return prepared.detail().isEmpty() ? Admission.READY : Admission.FAILED;
    }

    @Override
    public String admissionFailure() {
        return admission() == Admission.FAILED ? resident.detail() : "";
    }

    @Override
    public Async<Void> awaitAdmission() {
        refresh();
        Async<Void> pending;
        AdmissionChange change = null;
        synchronized (publicationLock) {
            Admission state = admission();
            if (state == Admission.LOADING && admissionReady.isDone()) change = requestAdmission(catalog().revision());
            pending = admissionReady;
        }
        beginAdmission(change);
        return isolated(pending);
    }

    private static <T> Async<T> isolated(Async<T> source) {
        Async<T> view = Async.pending();
        source.whenComplete((value, failure) -> {
            if (failure == null) view.complete(value);
            else view.fail(failure);
        });
        return view;
    }

    @Override
    public void retryAdmission() {
        Async<Void> refreshed = Async.pending();
        AdmissionChange change;
        synchronized (publicationLock) {
            if (closed) return;
            change = requestAdmission(catalog().revision());
            admissionRefresh = refreshed;
        }
        beginAdmission(change);
        try {
            Map<ControllerTransport, ControllerUiAccess> controllers = new IdentityHashMap<>();
            for (Instance.Binding binding : instances.catalog().bindings()) {
                if (!binding.current() || binding.backend() == null) continue;
                ControllerUiAccess access = binding.backend().getFeature(ControllerUiAccess.class).orElse(null);
                if (access != null) controllers.putIfAbsent(access.transport(), access);
            }
            Async.allOf(controllers.values().stream().map(ControllerUiAccess::refresh).toArray(Async<?>[]::new))
                    .whenComplete((ignored, failure) -> {
                        if (failure == null) refreshed.complete(null);
                        else refreshed.fail(failure);
                    });
        } catch (RuntimeException failure) {
            refreshed.fail(failure);
        }
    }

    public AutoCloseable registerAuthorityPublication(AuthorityPublication publication) {
        return authority.register(publication);
    }

    public CapabilityDescriptor availability() {
        Prepared prepared = resident;
        Catalog catalog = catalog();
        String detail = prepared.revision().equals(catalog.revision()) && catalogCurrent(catalog) ? prepared.detail() : "Server Catalog Is Loading";
        return detail.isEmpty() ? CapabilityDescriptor.supported("agent.servers") : CapabilityDescriptor.unavailable("agent.servers", detail);
    }

    public void retry() {
        refresh(true);
    }

    private void refresh() {
        refresh(false);
    }

    private void refresh(boolean force) {
        AdmissionChange change;
        synchronized (publicationLock) {
            if (closed) return;
            Catalog catalog = catalog();
            String revision = catalog.revision();
            if (!force && revision.equals(requestedRevision)) return;
            Prepared previous = resident;
            if (!force && !admitting && !previous.loading() && previous.detail().isEmpty()
                    && catalog.bindings().size() == previous.entries().size() && catalogCurrent(catalog)
                    && catalog.bindings().stream().allMatch(binding -> {
                        Entry entry = previous.entries().get(agentId(binding));
                        return entry != null && entry.binding.equals(binding) && binding.current() && entry.controllerCurrent();
                    }) && resident == previous && catalogCurrent(catalog)) {
                requestedRevision = revision;
                resident = new Prepared(revision, previous.snapshot(), previous.entries(), previous.resources(), false, "");
                return;
            }
            change = requestAdmission(revision);
        }
        beginAdmission(change);
    }

    private AdmissionChange requestAdmission(String revision) {
        try (OwnerPublications.Scope ignored = authority.open()) {
            requestedRevision = revision;
            generation++;
            if (admissionReady.isDone()) admissionReady = Async.pending();
            resident = new Prepared(revision, new Snapshot(revision + ":loading:" + generation, resident.snapshot().servers()),
                    resident.entries(), resident.resources(), true, "Server Catalog Is Loading");
            AdmissionChange change = new AdmissionChange(!admitting, preparation);
            preparation = null;
            admitting = true;
            return change;
        }
    }

    private void beginAdmission(AdmissionChange change) {
        if (change == null) return;
        if (change.cancel() != null) change.cancel().cancel();
        if (change.start()) submitAdmission();
    }

    private record AdmissionChange(boolean start, Async<?> cancel) {
    }

    private void submitAdmission() {
        try {
            worker.execute(this::admit);
        } catch (RejectedExecutionException failure) {
            AdmissionCompletion completion;
            synchronized (publicationLock) {
                admitting = false;
                if (closed) return;
                try (OwnerPublications.Scope ignored = authority.open()) {
                    resident = new Prepared(requestedRevision, new Snapshot(requestedRevision + ":unavailable", List.of()), resident.entries(), resident.resources(), false, "Server Catalog Is Unavailable");
                }
                completion = finishAdmission(failure);
            }
            deliver(completion);
            RebaseLogger.log("Agent catalog admission failed: " + failure.getMessage());
        }
    }

    private void admit() {
        long ticket;
        Prepared previous;
        Catalog catalog;
        Async<Void> refreshed;
        synchronized (publicationLock) {
            if (closed) return;
            ticket = generation;
            previous = resident;
            catalog = catalog();
            refreshed = admissionRefresh;
        }
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            await(isolated(refreshed), ticket, deadline);
            observeControllers(catalog, ticket);
            requireAdmission(ticket, catalog);
            Prepared prepared = prepare(catalog, previous, ticket, deadline);
            if (prepared.entries().values().stream().anyMatch(entry -> !entry.controllerCurrent())) {
                throw new IllegalStateException("Server Controller Publication Changed");
            }
            AdmissionCompletion completion = null;
            synchronized (publicationLock) {
                if (closed) return;
                if (ticket == generation && catalogCurrent(catalog) && prepared.revision().equals(requestedRevision)) {
                    try (OwnerPublications.Scope ignored = authority.open()) {
                        resident = prepared;
                        admitting = false;
                    }
                    completion = finishAdmission(null);
                }
            }
            if (completion != null) {
                deliver(completion);
                return;
            }
        } catch (RuntimeException failure) {
            AdmissionCompletion completion = null;
            synchronized (publicationLock) {
                if (closed) return;
                if (ticket == generation && catalogCurrent(catalog) && catalog.revision().equals(requestedRevision)) {
                    try (OwnerPublications.Scope ignored = authority.open()) {
                        resident = new Prepared(requestedRevision, new Snapshot(requestedRevision + ":unavailable", List.of()), resident.entries(), resident.resources(), false, "Server Catalog Is Unavailable");
                        admitting = false;
                    }
                    completion = finishAdmission(failure);
                }
            }
            if (completion != null) {
                deliver(completion);
                RebaseLogger.log("Agent catalog admission failed: " + failure.getMessage());
                return;
            }
        }
        AdmissionCompletion completion = null;
        synchronized (publicationLock) {
            if (closed) return;
            if (ticket == generation) {
                admitting = false;
                completion = finishAdmission(new CancellationException("Server Catalog Admission Changed"));
            }
        }
        if (completion != null) {
            deliver(completion);
            return;
        }
        submitAdmission();
    }

    private AdmissionCompletion finishAdmission(Throwable failure) {
        Async<Void> pending = admissionReady;
        admissionReady = failure == null ? Async.completed(null) : Async.failed(failure);
        admissionRefresh = Async.completed(null);
        return new AdmissionCompletion(pending, admissionReady, generation);
    }

    private void deliver(AdmissionCompletion completion) {
        synchronized (publicationLock) {
            Async<Void> outcome = completion.ticket() == generation ? completion.outcome() : admissionReady;
            outcome.whenComplete((ignored, failure) -> {
                if (failure == null) completion.pending().complete(null);
                else completion.pending().fail(failure);
            });
        }
    }

    private record AdmissionCompletion(Async<Void> pending, Async<Void> outcome, long ticket) {
    }

    private void requireAdmission(long ticket, Catalog catalog) {
        synchronized (publicationLock) {
            if (closed || ticket != generation || !catalogCurrent(catalog) || !catalog.revision().equals(requestedRevision)) {
                throw new CancellationException("Server Catalog Admission Changed");
            }
        }
    }

    private <T> T await(Async<T> request, long ticket, long deadline) {
        boolean accepted;
        synchronized (publicationLock) {
            accepted = !closed && ticket == generation;
            if (accepted) preparation = request;
        }
        if (!accepted) {
            request.cancel();
            throw new CancellationException("Server Catalog Admission Changed");
        }
        try {
            return JvmAsyncBridge.toFuture(request).orTimeout(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS).join();
        } finally {
            synchronized (publicationLock) {
                if (preparation == request) preparation = null;
            }
            if (!request.isDone()) request.cancel();
        }
    }

    @Override
    public void close() {
        List<ControllerObservation> observations;
        Async<?> pending;
        Async<Void> refreshed;
        AdmissionCompletion completion;
        synchronized (publicationLock) {
            if (closed) return;
            try (OwnerPublications.Scope ignored = authority.open()) {
                closed = true;
                selectedCatalog.members().forEach(instance -> instance.removeBackendListener(hostedInvalidation));
                generation++;
                resident = new Prepared("closed", new Snapshot("closed", List.of()), Map.of(), Map.of(), false, "Server Catalog Is Closed");
                pending = preparation;
                preparation = null;
                refreshed = admissionRefresh;
                completion = finishAdmission(new IllegalStateException("Server Catalog Is Closed"));
                observations = List.copyOf(controllerObservations.values());
                controllerObservations.clear();
            }
        }
        instances.removeCatalogListener(invalidation);
        deliver(completion);
        if (pending != null) pending.cancel();
        refreshed.cancel();
        observations.forEach(ControllerObservation::close);
    }

    private Prepared prepare(Catalog catalog, Prepared previous, long ticket, long deadline) {
        AgentFileDisclosure disclosure = AgentConfigurationDisclosure.prepare();
        Map<String, Entry> next = new LinkedHashMap<>();
        Map<String, ResourceAgentTarget> markets = new LinkedHashMap<>();
        for (Instance.Binding binding : catalog.bindings()) {
            requireAdmission(ticket, catalog);
            Entry prior = previous.entries().get(agentId(binding));
            Entry entry = prior != null && prior.binding.equals(binding) && prior.controllerCurrent() ? prior : new Entry(binding, disclosure, prior, ticket, deadline);
            requireAdmission(ticket, catalog);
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

    private void observeControllers(Catalog catalog, long ticket) {
        List<ControllerObservation> retired;
        synchronized (publicationLock) {
            requireAdmission(ticket, catalog);
            retired = controllerObservations.values().stream()
                    .filter(observation -> !observation.binding.equals(catalog.index().get(observation.binding.metadata().id()))).toList();
            retired.forEach(observation -> controllerObservations.remove(observation.binding.metadata().id()));
        }
        retired.forEach(ControllerObservation::close);
        for (Instance.Binding binding : catalog.bindings()) {
            requireAdmission(ticket, catalog);
            if (!binding.current() || !supported(binding)) continue;
            ControllerUiAccess access = binding.backend().getFeature(ControllerUiAccess.class).orElse(null);
            if (access == null) continue;
            ControllerObservation previous;
            synchronized (publicationLock) {
                previous = controllerObservations.get(binding.metadata().id());
            }
            if (previous != null && previous.binding.equals(binding) && previous.access == access && previous.subscription != null) {
                previous.changed();
                continue;
            }
            ControllerObservation observation = new ControllerObservation(binding, access);
            synchronized (publicationLock) {
                requireAdmission(ticket, catalog);
                controllerObservations.put(binding.metadata().id(), observation);
            }
            if (previous != null) previous.close();
            AutoCloseable subscription = access.observe(observation::changed);
            boolean retained;
            synchronized (publicationLock) {
                retained = !closed && controllerObservations.get(binding.metadata().id()) == observation;
                if (retained) observation.subscription = subscription;
            }
            if (!retained) closeObservation(subscription);
            observation.changed();
        }
    }

    private record ControllerStamp(ControllerBinding binding, ControllerBinding catalogueBinding, String catalogue,
                                   ControllerOwner settingsOwner, String settingsRevision) {
        private static ControllerStamp capture(ControllerUiAccess access) {
            ControllerBinding binding = null;
            ControllerCatalogue catalogue = null;
            ControllerOwner owner = null;
            String revision = null;
            try { binding = access.binding(); }
            catch (RuntimeException unavailable) { }
            try { catalogue = access.catalogue(); }
            catch (RuntimeException unavailable) { }
            try {
                owner = access.owner("settings");
                if (owner == ControllerOwner.SERVICE) revision = access.revision("settings");
            } catch (RuntimeException unavailable) { }
            return new ControllerStamp(binding, catalogue == null ? null : catalogue.binding(), catalogue == null ? null : catalogue.stamp(), owner, revision);
        }
    }

    private final class ControllerObservation {
        private final Instance.Binding binding;
        private final ControllerUiAccess access;
        private ControllerStamp stamp;
        private volatile AutoCloseable subscription;
        private boolean checking;
        private boolean notified;

        private ControllerObservation(Instance.Binding binding, ControllerUiAccess access) {
            this.binding = binding;
            this.access = access;
            stamp = ControllerStamp.capture(access);
        }

        private void changed() {
            synchronized (this) {
                if (checking) {
                    notified = true;
                    return;
                }
                checking = true;
                notified = false;
            }
            ControllerStamp next = null;
            boolean recheck;
            try {
                synchronized (publicationLock) {
                    if (closed || controllerObservations.get(binding.metadata().id()) != this || !binding.current()) return;
                }
                next = ControllerStamp.capture(access);
            } finally {
                AdmissionChange change = null;
                synchronized (publicationLock) {
                    synchronized (this) {
                        recheck = notified;
                        checking = false;
                    }
                    if (next != null && !closed && controllerObservations.get(binding.metadata().id()) == this && binding.current()
                            && !stamp.equals(next)) {
                        stamp = next;
                        change = requestAdmission(catalog().revision());
                    }
                }
                beginAdmission(change);
                if (recheck) {
                    try { worker.execute(this::changed); }
                    catch (RejectedExecutionException ignored) { }
                }
            }
        }

        private void close() {
            AutoCloseable current;
            synchronized (publicationLock) {
                current = subscription;
                subscription = null;
            }
            if (current != null) closeObservation(current);
        }
    }

    private static void closeObservation(AutoCloseable observation) {
        try { observation.close(); }
        catch (Exception failure) { RebaseLogger.log("Agent Controller Observation Closed"); }
    }

    @Override
    public Target resolve(String serverId) {
        return ReSyncAgentScope.restricted(serverId) ? bridgeTarget(serverId) : current(serverId);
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

    public synchronized void workspaces(AgentWorkspace owner) {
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
        AgentWorkspace owner;
        synchronized (this) { owner = workspaces; }
        if (entry == null || entry.roots.isEmpty()) return null;
        AgentWorkspace.View view = runtime == AgentContext.Runtime.DESKTOP && owner != null ? owner.view(sessionId) : null;
        return new Workspace("server", entry.server.backend(), runtime == AgentContext.Runtime.DESKTOP ? localDirectory(targetId) : "",
                view == null ? "" : view.directory(), view == null ? "" : view.scratch(), view == null ? "" : view.targetId());
    }

    public boolean owned(String targetId) {
        return ReSyncAgentScope.restricted(targetId) ? bridgeTarget(targetId) != null : ownedEntry(targetId);
    }

    private boolean ownedEntry(String targetId) {
        Entry entry = current(targetId);
        return entry != null && entry.ownedBinding() && (local(entry.binding.metadata()) || entry.connected());
    }

    public boolean taskOwned(String targetId) {
        return taskOwner(targetId) != null;
    }

    @Override
    public TaskOwner taskOwner(String targetId) {
        if (ReSyncAgentScope.restricted(targetId)) return AgentServerRegistry.super.taskOwner(targetId);
        return owner(targetId, true, null);
    }

    @Override
    public TaskOwner turnOwner(AgentTarget target) {
        if (ReSyncAgentScope.restricted(target.id())) return AgentServerRegistry.super.turnOwner(target);
        Entry entry = current(target.id());
        if (entry != null && hosted(entry.binding) && entry.server.generation().equals(target.connectionGeneration())) return entry::ownedBinding;
        return owner(target.id(), false, target.connectionGeneration());
    }

    private TaskOwner owner(String targetId, boolean connected, String generation) {
        if (closed) return null;
        Instance.Binding binding = instances.registeredBinding(targetId);
        if (binding == null || connected && !supported(binding) || generation != null && !generation.equals(binding.generation())) return null;
        try {
            TaskOwnership owner = new TaskOwnership(binding, connected);
            return owner.current() ? owner : null;
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private final class TaskOwnership implements TaskOwner {
        private final String id;
        private final Instance owner;
        private final ServerBackend backend;
        private final String backendStamp;
        private final long connectionGeneration;
        private final boolean connected;
        private final boolean task;
        private final SSHManager.ConnectionBinding connection;
        private final ControllerUiAccess access;
        private final ControllerBinding controller;

        private TaskOwnership(Instance.Binding binding, boolean requireConnection) {
            id = binding.metadata().id();
            owner = binding.owner();
            backend = binding.backend();
            backendStamp = owner.backendStamp();
            connectionGeneration = binding.connectionGeneration();
            task = requireConnection;
            connected = backend != null && backend.isConnected();
            if (requireConnection && !connected) throw new IllegalStateException("Task Connection Is Unavailable");
            connection = connected && backend instanceof SshBackend ssh ? ssh.captureConnection() : null;
            access = backend == null ? null : backend.getFeature(ControllerUiAccess.class).orElse(null);
            controller = access == null ? null : Objects.requireNonNull(access.binding(), "controller binding");
        }

        @Override
        public boolean current() {
            try {
                if (!bindingCurrent(instances.registeredBinding(id))) return false;
                if ((backend == null ? null : backend.getFeature(ControllerUiAccess.class).orElse(null)) != access) return false;
                if (access != null && !controllerIdentity(controller, access.binding())) return false;
                return bindingCurrent(instances.registeredBinding(id));
            } catch (RuntimeException unavailable) {
                return false;
            }
        }

        private boolean bindingCurrent(Instance.Binding live) {
            return !closed && live != null && live.owner() == owner && live.backend() == backend && owner.currentBackend() == backend
                    && live.connectionGeneration() == connectionGeneration && backendStamp.equals(owner.backendStamp())
                    && (backend != null && backend.isConnected()) == connected && (!task || supported(live)) && (connection == null || connection.current());
        }
    }

    private static boolean controllerIdentity(ControllerBinding expected, ControllerBinding live) {
        if (expected == null || live == null || expected.scope() == null || live.scope() == null) return false;
        ControllerScope before = expected.scope();
        ControllerScope after = live.scope();
        return Objects.equals(before.serviceId(), after.serviceId()) && Objects.equals(before.epoch(), after.epoch())
                && Objects.equals(before.workspaceId(), after.workspaceId()) && Objects.equals(before.requestNamespace(), after.requestNamespace())
                && expected.kind() == live.kind() && Objects.equals(expected.profileId(), live.profileId())
                && Objects.equals(expected.instanceId(), live.instanceId()) && Objects.equals(expected.association(), live.association());
    }

    private Entry current(String id) {
        return current(resident, id);
    }

    private Entry current(Prepared prepared, String id) {
        if (closed || prepared.loading() || !prepared.detail().isEmpty()) return null;
        Entry entry = prepared.entries().get(id);
        if (entry == null || !entry.ownedBinding() || !entry.controllerCurrent()) return null;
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

    private static boolean hosted(Instance.Binding binding) {
        return "RESTUDIO".equalsIgnoreCase(binding.metadata().backend()) && binding.backend() instanceof ReStudioBackend;
    }

    private static String agentId(Instance.Binding binding) {
        return hosted(binding) ? ((ReStudioBackend) binding.backend()).getServerId() : binding.metadata().id();
    }

    private static String text(String value) {
        return value == null ? "" : value;
    }

    private final class Entry implements Target {
        private final Instance.Binding binding;
        private final Server server;
        private final ControllerBinding softwareBinding;
        private final String softwareRevision;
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

        private Entry(Instance.Binding binding, AgentFileDisclosure disclosure, Entry previous, long ticket, long deadline) {
            this.binding = binding;
            Instance.Metadata metadata = binding.metadata();
            backend = binding.backend();
            connection = supported(binding) && backend instanceof SshBackend ssh ? ssh.captureConnection() : null;
            boolean supported = supported(binding) && connectionCurrent();
            boolean readable = supported || hosted(binding);
            controllerAccess = supported ? backend.getFeature(ControllerUiAccess.class).orElse(null) : null;
            ControllerBinding owner = controllerAccess == null ? null : controllerAccess.binding();
            ControllerCatalogue catalogue = controllerAccess == null ? null : await(controllerAccess.catalogueAsync(), ticket, deadline);
            if (controllerAccess != null && (catalogue == null || !owner.equals(catalogue.binding()) || !owner.equals(controllerAccess.binding())
                    || !binding.current() || !connectionCurrent())) {
                throw new IllegalStateException("Server Controller Catalog Is Unavailable");
            }
            controller = catalogue == null ? null : new AgentControllerTools.Target(controllerAccess, AgentControllerTools.admit(catalogue));
            Software software = new Software(text(metadata.software()), text(metadata.version()), text(metadata.build()), text(metadata.loader()), text(metadata.loaderVersion()));
            softwareBinding = controllerAccess != null && controllerAccess.owner("settings") == ControllerOwner.SERVICE ? controllerAccess.binding() : null;
            if (softwareBinding != null) {
                await(controllerAccess.ready("settings"), ticket, deadline);
                softwareRevision = controllerAccess.revision("settings");
                if (previous != null && softwareBinding.equals(previous.softwareBinding) && softwareRevision.equals(previous.softwareRevision)) {
                    software = previous.server.software();
                } else {
                    ControllerSettingsClient settings = new ControllerSettingsClient(controllerAccess.transport(), controllerAccess::binding, () -> controllerAccess.revision("settings"));
                    ControllerSettingsModels.Snapshot configured = await(settings.snapshot(), ticket, deadline);
                    if (!softwareBinding.equals(configured.binding()) || !softwareRevision.equals(controllerAccess.revision("settings"))) {
                        throw new IllegalStateException("Server Software Ownership Changed");
                    }
                    ControllerSettingsModels.Values values = configured.values();
                    software = new Software(text(values.software()), text(values.version()), text(values.build()), text(values.loader()), text(values.loaderVersion()));
                }
            } else softwareRevision = null;
            server = new Server(agentId(binding), text(metadata.name()), text(metadata.backend()), binding.generation(),
                    binding.generation() + ":" + (catalogue == null ? "legacy" : catalogue.stamp()), software);
            FileSystemProvider files = supported ? backend.getFileSystem() : null;
            RemotePath root = metadata.path() == null || metadata.path().isBlank() ? null : RemotePath.of(metadata.path());
            boolean mapped = root != null && root.isAbsolute() && supported && (!local(metadata) || Path.of(metadata.path()).isAbsolute());
            RootedFileSystem rooted = mapped && files != null ? files.rooted() : null;
            roots = root == null ? List.of() : List.of(new Root("server", "Server Files", binding.generation(),
                    new FileSpace(metadata.backend(), supported ? local(metadata) ? "local" : "instance:" + metadata.id() : "", metadata.id(), "", root.value()), root, rooted, disclosure));
            InstanceLogger logger = readable ? binding.owner().getLogger() : null;
            output = logger == null ? null : query -> {
                if (!connected()) return Async.failed(new IllegalStateException("The Server Connection Changed"));
                InstanceLogger.LiveSnapshot snapshot = logger.snapshotLiveLog(query.maxLines(), query.maxBytes());
                return Async.completed(new AgentServerLogs.Snapshot("live-output", "retained-tail", Long.toString(snapshot.revision()),
                        snapshot.lines().stream().map(line -> new AgentServerLogs.Line(line.number(), line.text(), line.partial())).toList(),
                        snapshot.scannedBytes(), snapshot.truncated()));
            };
            playerOwner = readable ? backend.getFeature(PlayerManagementFeature.class).orElse(null) : null;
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
            try {
                return controllerAccess == null || controller != null && controller.current()
                        && Objects.equals(softwareBinding, controllerAccess.owner("settings") == ControllerOwner.SERVICE ? controllerAccess.binding() : null)
                        && (softwareBinding == null || softwareRevision.equals(controllerAccess.revision("settings")));
            }
            catch (RuntimeException unavailable) { return false; }
        }

        @Override public AgentControllerTools.Target controller() { return controller; }

        @Override
        public Server server() {
            return server;
        }

        @Override
        public boolean connected() {
            return ownedBinding() && (connection != null || hosted(binding) || backend.isConnected());
        }

        private boolean connectionCurrent() {
            return connection == null || connection.current();
        }

        private boolean ownedBinding() {
            Prepared prepared = resident;
            if (closed || prepared.loading() || !prepared.detail().isEmpty() || prepared.entries().get(server.id()) != this) return false;
            Instance.Binding live = hosted(binding) ? catalog().hostedBindings().get(server.id()) : instances.currentBinding(server.id());
            return live != null && binding.current() && live.generation().equals(server.generation())
                    && live.backend() == backend && (supported(binding) || hosted(binding)) && connectionCurrent();
        }

        @Override
        public CapabilityDescriptor statusAvailability() {
            if (!connected()) {
                return CapabilityDescriptor.unavailable("server.status", "The Server Has No Current Registered Connection Binding");
            }
            ExecutionProvider execution = backend.getExecution();
            if (execution == null) return CapabilityDescriptor.unavailable("server.status", "Server Execution Is Unavailable");
            CapabilityDescriptor available = execution.capability(CapabilityIds.EXECUTION);
            return available.available() ? CapabilityDescriptor.supported("server.status")
                    : CapabilityDescriptor.unavailable("server.status", available.detail());
        }

        @Override
        public Async<ExecutionStatus> status() {
            CapabilityDescriptor available = statusAvailability();
            if (!available.available()) return Async.failed(new IllegalStateException(available.detail()));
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
            return supported(binding) && connected() ? backend.getFeature(ExecutionControl.class).orElse(null) : null;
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
