package redxax.oxy.remotely.android;

import redxax.oxy.remotely.collaboration.CollaborationComposition;
import redxax.oxy.remotely.ui.settings.controllers.ServerCollaborationSettingsProvider;
import restudio.rebase.collaboration.ServerCollaborationModels.Server;
import restudio.rebase.restudio.ReStudio;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.AssetManager;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import redxax.oxy.remotely.RemotelyServerApi.CapabilityAvailability;
import redxax.oxy.remotely.RemotelyServerApi.ServerCapabilities;
import redxax.oxy.remotely.data.flow.FlowManager;
import redxax.oxy.remotely.ssh.SshHostCreation;
import redxax.oxy.remotely.ssh.SshHostConsole;
import redxax.oxy.remotely.ssh.SshHostBackups;
import redxax.oxy.remotely.ssh.SshHostFiles;
import redxax.oxy.remotely.ssh.SshHostJava;
import redxax.oxy.remotely.ssh.SshHostRepairs;
import redxax.oxy.remotely.ssh.SshHostReSync;
import redxax.oxy.remotely.ssh.SshHostResources;
import redxax.oxy.remotely.ssh.SshHostServers;
import redxax.oxy.remotely.ssh.SshHostSettings;
import redxax.oxy.remotely.ssh.SshHostWorldMap;
import redxax.oxy.remotely.ssh.SshHostSchedules;
import redxax.oxy.remotely.ssh.SshHostSetup;
import redxax.oxy.remotely.ui.server.ServerScreenHost.HostView;
import redxax.oxy.remotely.ui.server.ServerScreenHost.RemoteHostDraft;
import redxax.oxy.remotely.ui.server.ServerScreenHost.ServerMetrics;
import redxax.oxy.remotely.ui.server.ServerUiCapabilityProvider;
import redxax.oxy.remotely.ui.server.RemoteServerConfigurationTarget;
import restudio.rebase.backup.ControllerBackupClient;
import restudio.rebase.settings.controllers.BackupSettingsProvider;
import restudio.rebase.backend.ServerExecutionRequests;
import restudio.rebase.backend.TerminalSession;
import restudio.rebase.backend.TerminalSessionProvider;
import restudio.rebase.backend.TerminalSize;
import restudio.rebase.backend.feature.AsyncServerScheduleFeature;
import restudio.rebase.backend.feature.ExecutionControl;
import restudio.rebase.collaboration.CollaborationControllerCodecs;
import restudio.rebase.config.RebaseConfigStore;
import restudio.rebase.content.ContentClient;
import restudio.rebase.content.ContentFileModels;
import restudio.rebase.content.ContentModels;
import restudio.rebase.content.ContentResourceUi;
import restudio.rebase.content.ContentService;
import restudio.rebase.controller.ControllerAssociation;
import restudio.rebase.controller.ControllerBinding;
import restudio.rebase.controller.ControllerCall;
import restudio.rebase.controller.ControllerCatalogue;
import restudio.rebase.controller.ControllerClient;
import restudio.rebase.controller.ControllerClients;
import restudio.rebase.controller.ControllerCodecs;
import restudio.rebase.controller.ControllerFeature;
import restudio.rebase.controller.ControllerHandoff;
import restudio.rebase.controller.ControllerInfo;
import restudio.rebase.controller.ControllerInvocationResult;
import restudio.rebase.controller.ControllerInvoke;
import restudio.rebase.controller.ControllerLocalWorkspace;
import restudio.rebase.controller.ControllerOperation;
import restudio.rebase.controller.ControllerOwner;
import restudio.rebase.controller.ControllerPolicy;
import restudio.rebase.controller.ControllerProducts;
import restudio.rebase.controller.ControllerProfile;
import restudio.rebase.controller.ControllerReady;
import restudio.rebase.controller.ControllerRegistration;
import restudio.rebase.controller.ControllerRejected;
import restudio.rebase.controller.ControllerRequest;
import restudio.rebase.controller.ControllerReleaseCatalog;
import restudio.rebase.controller.ControllerReleaseDownloads;
import restudio.rebase.controller.ControllerScope;
import restudio.rebase.controller.ControllerWorkspace;
import restudio.rebase.controller.ControllerWorkspaceKind;
import restudio.rebase.health.ServerHealth;
import restudio.rebase.restudio.ReStudioEnvironment;
import restudio.rebase.resource.marketplace.ResourceMarketplaceProviderAdapter;
import restudio.rebase.restudio.api.models.ServerModels.ClientServerView;
import restudio.rebase.restudio.api.models.ServerModels.ServerStatus;
import restudio.rebase.util.CredentialsManager;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.KeyValueStore;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.platform.http.HttpTransport;
import restudio.rescreen.platform.websocket.WebSocketTransport;
import restudio.rescreen.ui.core.ScreenManager;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

final class AndroidSshHosts implements AutoCloseable {
    static final String SERVER_TYPE = "SSH_CONTROLLER";
    private static final String SERVICE = "remotely.android.ssh";
    private static final String INVENTORY = "hosts-v1";
    private static final String CONTENT = "controller." + ContentService.FEATURE + ".";
    private static final List<String> ACTIONS = List.of("server.state", "health.read", "server.lifecycle", "server.kill", "console.command", "console.terminal",
            "files.list", "files.write", "files.upload", "files.download", "files.storage", "settings.read", "settings.write", "resources.read", SshHostWorldMap.READ);
    private static final Gson JSON = new Gson();
    private static final ControllerCodecs CODECS = CollaborationControllerCodecs.create();

    private final Context context;
    private final AssetManager assets;
    private final HttpTransport http;
    private final SharedPreferences metadata;
    private final Supplier<ReStudioEnvironment> environment;
    private final TaskScheduler scheduler;
    private final Consumer<Runnable> dispatch;
    private final SshHostSetup onboarding;
    private final Map<String, Connected> connected = new ConcurrentHashMap<>();
    private final Map<String, Async<Connected>> pending = new ConcurrentHashMap<>();
    private volatile Map<String, Saved> saved = Map.of();
    private final Async<Void> initialized;
    private volatile Async<HostView> setup;
    private volatile boolean closed;

    AndroidSshHosts(Context context, HttpTransport http, KeyValueStore store, Supplier<ReStudioEnvironment> environment,
                    TaskScheduler scheduler, Consumer<Runnable> dispatch) {
        this.context = context.getApplicationContext();
        assets = context.getAssets();
        this.http = http;
        metadata = context.getSharedPreferences("remotely.ssh", Context.MODE_PRIVATE);
        this.environment = environment;
        this.scheduler = scheduler;
        this.dispatch = dispatch;
        onboarding = new SshHostSetup(new AndroidSshSetup(), this::asset, store.namespace("fingerprints"), () -> !closed, dispatch, false,
                BuildConfig.SSH_CONTROLLER_DEV_RELEASES ? ReStudioEnvironment.DEVELOPMENT : null);
        initialized = Async.supplyAsync(() -> {
            String value = metadata.getString(INVENTORY, null);
            Saved[] rows = value == null ? new Saved[0] : JSON.fromJson(value, Saved[].class);
            Map<String, Saved> hosts = new LinkedHashMap<>();
            if (rows != null) {
                for (Saved host : rows) {
                    if (host != null && host.id != null && host.id.matches("[0-9a-f-]{36}")) hosts.put(host.id, host);
                }
            }
            CredentialsManager.retainAccounts(Set.of(SERVICE), hosts.keySet());
            saved = Map.copyOf(hosts);
            return null;
        });
    }

    Async<List<HostView>> hosts() {
        return observe(initialized).thenApply(ignored -> saved.values().stream().map(this::view).toList());
    }

    Async<HostView> setup(RemoteHostDraft draft, byte[] key, boolean approveDefaultRoot, BiConsumer<String, Runnable> confirm, Consumer<String> progress) {
        if (closed || setup != null) {
            Arrays.fill(key, (byte) 0);
            return Async.failed(new IllegalStateException("SSH Host Setup Is Already Running"));
        }
        String id = draft.id().isEmpty() ? UUID.randomUUID().toString() : draft.id();
        Saved host = new Saved(id, draft.name(), draft.address(), draft.port(), draft.user(), draft.authMode());
        Async<HostView> work = observe(initialized).thenCompose(ignored -> Async.supplyAsync(() -> {
            Saved former = saved.get(id);
            if (!draft.id().isEmpty() && former == null) throw new IllegalStateException("The Saved SSH Host Is Unavailable");
            requireUnique(host);
            String stored = former == null ? null : CredentialsManager.getPasswordFresh(SERVICE, id);
            boolean sameLogin = former != null && former.address.equalsIgnoreCase(host.address) && former.port == host.port
                    && former.user.equals(host.user) && former.authMode.equals(host.authMode);
            Secret previous = sameLogin && stored != null ? JSON.fromJson(stored, Secret.class) : null;
            boolean useKey = "KEY".equals(host.authMode);
            String password = useKey ? "" : draft.password().isEmpty() && previous != null ? previous.password : draft.password();
            boolean storedKey = useKey && key.length == 0 && previous != null;
            byte[] privateKey = useKey ? storedKey ? Base64.getDecoder().decode(previous.key) : key.clone() : new byte[0];
            String passphrase = useKey ? storedKey && draft.keyPassphrase().isEmpty() ? previous.passphrase : draft.keyPassphrase() : "";
            return new Credentials(former, stored, password, privateKey, passphrase);
        })).thenCompose(credentials -> owner(() -> {
            RemoteHostDraft admitted = host.draft(credentials.password, credentials.passphrase);
            Async<HostView> configuring = onboarding.run(admitted, credentials.key.clone(), true, environment.get().name(), confirm, progress,
                    (controller, retain) -> {
                        progress.accept("Connecting To The Host Controller");
                        return attach(controller).thenCompose(session -> {
                            if (!approveDefaultRoot) return Async.completed(session);
                            progress.accept("Preparing Server Storage");
                            return approveStorage(session, () -> !closed && saved.get(id) == credentials.former && session.ssh.current())
                                    .thenApply(ready -> session);
                        }).thenCompose(session -> Async.supplyAsync(() -> commit(host, credentials, session))).thenApply(session -> {
                            retain.run();
                            return view(host);
                        });
                    });
            configuring.whenComplete((hostView, failure) -> Arrays.fill(credentials.key, (byte) 0));
            return configuring;
        }));
        setup = work;
        work.whenComplete((hostView, failure) -> {
            Arrays.fill(key, (byte) 0);
            if (setup == work) setup = null;
        });
        return work;
    }

    private synchronized Connected commit(Saved host, Credentials credentials, Connected session) {
        if (closed || !session.ssh.current() || saved.get(host.id) != credentials.former || pending.containsKey(host.id)) throw new Async.Cancellation();
        requireUnique(host);
        String secret = JSON.toJson(new Secret(credentials.password, Base64.getEncoder().encodeToString(credentials.key), credentials.passphrase));
        CredentialsManager.setPassword(SERVICE, host.id, secret);
        try {
            Map<String, Saved> hosts = new LinkedHashMap<>(saved);
            hosts.put(host.id, host);
            save(hosts);
            Connected previous = connected.put(host.id, session);
            if (previous != null) previous.close();
            return session;
        } catch (RuntimeException failure) {
            if (credentials.stored == null) CredentialsManager.deletePassword(SERVICE, host.id);
            else CredentialsManager.setPassword(SERVICE, host.id, credentials.stored);
            throw failure;
        }
    }

    private void requireUnique(Saved host) {
        for (Saved former : saved.values()) {
            if (!former.id.equals(host.id) && former.address.equalsIgnoreCase(host.address) && former.port == host.port && former.user.equals(host.user)) {
                throw new IllegalStateException("This SSH Host Is Already Saved");
            }
        }
    }

    private record Credentials(Saved former, String stored, String password, byte[] key, String passphrase) {
        @Override public String toString() { return "Credentials[Redacted]"; }
    }

    private void save(Map<String, Saved> hosts) {
        if (!metadata.edit().putString(INVENTORY, JSON.toJson(hosts.values().toArray(Saved[]::new))).commit()) {
            throw new IllegalStateException("The SSH Host Could Not Be Saved");
        }
        saved = Map.copyOf(hosts);
    }

    boolean connected(String id) {
        Connected session = connected.get(id);
        return session != null && session.ssh.current();
    }

    boolean savedHost(String id) { return !closed && saved.containsKey(id); }

    Connected shellConnection(String id) {
        Connected session = connected.get(id);
        return session != null && session.current(id) ? session : null;
    }

    List<ClientServerView> terminalServers() {
        return connected.values().stream().flatMap(session -> session.workspaces.values().stream())
                .filter(workspace -> workspace.current() && SshHostServers.visible(workspace.data))
                .map(Workspace::view).sorted(Comparator.comparing(server -> server.name, String.CASE_INSENSITIVE_ORDER)).toList();
    }

    private HostView view(Saved host) {
        return new HostView(host.id, host.name, "SSH", host.address, host.port, connected(host.id), false,
                host.user, host.authMode, "", "");
    }

    Async<List<ClientServerView>> servers(String id) {
        Saved host = saved.get(id);
        if (host == null) return Async.failed(new IllegalStateException("The Saved SSH Host Is Unavailable"));
        return connect(id).thenCompose(value -> value.client.workspaces().thenCompose(rows -> {
            if (closed || saved.get(id) != host || connected.get(id) != value) throw new Async.Cancellation();
            List<Workspace> workspaces = value.inventory(host, rows);
            var ready = workspaces.stream().map(workspace -> workspace.data.kind() == ControllerWorkspaceKind.PROFILE
                    ? workspace.catalogue().handle((ignored, failure) -> null) : workspace.loadAppearance()).toArray(Async<?>[]::new);
            return Async.allOf(ready).thenApply(ignored -> {
                if (closed || saved.get(id) != host || connected.get(id) != value || !value.ssh.current()) throw new Async.Cancellation();
                return workspaces.stream().filter(workspace -> SshHostServers.visible(workspace.data)).map(Workspace::view).toList();
            });
        }));
    }

    boolean allowsHostAction(String hostId, String operation) { return profile(hostId, nativeOperation(operation)) != null; }

    Async<Void> approveServerStorage(String id) {
        Saved host = saved.get(id);
        if (closed || host == null) return Async.failed(new IllegalStateException("The Saved SSH Host Is Unavailable"));
        return connect(id).thenCompose(link -> {
            BooleanSupplier current = () -> !closed && saved.get(id) == host && connected.get(id) == link && link.ssh.current();
            return approveStorage(link, current).thenCompose(ignored -> {
                if (!current.getAsBoolean()) return Async.failed(new Async.Cancellation());
                return servers(id).thenApply(rows -> {
                    if (!current.getAsBoolean()) throw new Async.Cancellation();
                    return null;
                });
            });
        });
    }

    <Q> Async<ClientServerView> create(String hostId, String operation, String kind, Q input, Class<Q> type, Consumer<ControllerOperation> progress) {
        String nativeOperation = nativeOperation(operation);
        Workspace owner = profile(hostId, nativeOperation);
        if (owner == null) return Async.failed(new SecurityException("The Controller Has No Approved Server Storage"));
        return SshHostCreation.create(owner.creationProfile(), kind,
                request -> owner.invoke(nativeOperation, request, input, type).thenApply(result -> CODECS.require(ControllerOperation.class).decode(result.value())),
                () -> originalProfile(owner), scheduler, progress);
    }

    private static String nativeOperation(String operation) {
        return switch (operation) {
            case SshHostCreation.CREATE -> CONTENT + "server-create";
            case SshHostCreation.INSTALL_PACK -> CONTENT + "install-pack";
            default -> "";
        };
    }

    private Workspace profile(String hostId, String operation) {
        Connected link = connected.get(hostId);
        if (operation.isEmpty() || link == null || !link.ssh.current()) return null;
        return link.workspaces.values().stream().filter(workspace -> workspace.data.kind() == ControllerWorkspaceKind.PROFILE)
                .filter(workspace -> workspace.allows(operation))
                .min(Comparator.comparing(workspace -> workspace.data.scope().workspaceId())).orElse(null);
    }

    private Async<SshHostCreation.Profile> originalProfile(Workspace owner) {
        return servers(owner.host.id).thenApply(ignored -> {
            Connected link = connected.get(owner.host.id);
            Workspace replacement = link == null ? null : link.workspaces.get(owner.view.identifier);
            if (replacement == null || replacement.host != owner.host || !replacement.current()) {
                throw new SecurityException("The SSH Server Profile Changed");
            }
            return replacement.creationProfile();
        });
    }

    static boolean server(ClientServerView server) { return server != null && SERVER_TYPE.equals(server.backendType); }

    Workspace workspace(ClientServerView server) {
        if (!server(server) || server.identifier == null) return null;
        int delimiter = server.identifier.indexOf('/');
        if (delimiter < 0) return null;
        Connected link = connected.get(server.identifier.substring(0, delimiter));
        Workspace selected = link == null ? null : link.workspaces.get(server.identifier);
        return selected != null && selected.view == server && selected.current() ? selected : null;
    }

    Workspace collaborationWorkspace(Server registered) {
        if (!"SSH".equals(registered.kind())) return null;
        List<Workspace> matches = connected.values().stream().flatMap(link -> link.workspaces.values().stream())
                .filter(workspace -> workspace.current() && SshHostServers.sharingMatches(workspace.binding().association(), registered)).limit(2).toList();
        return matches.size() == 1 ? matches.getFirst() : null;
    }

    synchronized Async<Connected> connect(String id) {
        Saved host = saved.get(id);
        if (closed || host == null) return Async.failed(new IllegalStateException("The Saved SSH Host Is Unavailable"));
        Async<Connected> waiting = pending.get(id);
        if (waiting != null) return observe(waiting);
        Connected live = connected.get(id);
        if (live != null && live.ssh.current()) return Async.completed(live);
        if (live != null && connected.remove(id, live)) live.close();
        return trackConnection(id, reopen(host, ignored -> { }, (controller, retain) -> attach(controller)
                .thenApply(session -> publishConnection(host, session, retain))));
    }

    boolean controllerUpdateAvailable(String id) {
        Connected session = connected.get(id);
        return session != null && session.ssh.current() && !session.info.build().equals(session.controller.releaseBuild());
    }

    synchronized Async<Void> updateController(String id, Consumer<String> progress) {
        Saved host = saved.get(id);
        if (closed || host == null) return Async.failed(new IllegalStateException("The Saved SSH Host Is Unavailable"));
        Async<Connected> waiting = pending.get(id);
        if (waiting != null) return Async.failed(new IllegalStateException("An SSH Connection Or Update Is Already In Progress"));
        Connected former = connected.get(id);
        BooleanSupplier current = () -> !closed && saved.get(id) == host;
        Consumer<String> report = value -> dispatch.accept(() -> { if (current.getAsBoolean()) progress.accept(value); });
        return trackConnection(id, reopen(host, report, (controller, retain) ->
                controller.update(id, scheduler, current, report).thenCompose(build -> {
                    report.accept("Reconnecting To The Updated Controller");
                    return attach(controller).thenApply(next -> {
                        if (!build.equals(next.info.build()) || former != null && !former.info.serviceId().equals(next.info.serviceId())) {
                            throw new SecurityException("The Updated SSH Controller Identity Changed");
                        }
                        return publishConnection(host, next, retain);
                    });
                }))).thenApply(ignored -> null);
    }

    private Async<Connected> reopen(Saved host, Consumer<String> progress, SshHostSetup.Finish<Connected> finish) {
        return Async.supplyAsync(() -> {
            String stored = CredentialsManager.getPasswordFresh(SERVICE, host.id);
            if (stored == null) throw new IllegalStateException("The Saved SSH Credential Is Unavailable");
            return JSON.fromJson(stored, Secret.class);
        }).thenCompose(secret -> owner(() -> onboarding.run(host.draft(secret.password, secret.passphrase), Base64.getDecoder().decode(secret.key),
                false, environment.get().name(), null, progress, finish)));
    }

    private synchronized Connected publishConnection(Saved host, Connected next, Runnable retain) {
        if (closed || saved.get(host.id) != host || !next.ssh.current()) throw new Async.Cancellation();
        Connected former = connected.put(host.id, next);
        retain.run();
        if (former != null) former.close();
        return next;
    }

    private Async<Connected> trackConnection(String id, Async<Connected> work) {
        pending.put(id, work);
        work.whenComplete((result, failure) -> pending.remove(id, work));
        return observe(work);
    }

    private <T> Async<T> owner(Supplier<Async<T>> operation) {
        Async<T> result = Async.pending();
        dispatch.accept(() -> {
            if (result.isDone()) return;
            try {
                Async<T> work = operation.get();
                result.onCancel(work::cancel);
                work.whenComplete((value, failure) -> {
                    if (failure == null) result.complete(value);
                    else result.fail(failure);
                });
            } catch (RuntimeException failure) { result.fail(failure); }
        });
        return result;
    }

    private static <T> Async<T> observe(Async<T> operation) {
        Async<T> result = Async.pending();
        operation.whenComplete((value, failure) -> {
            if (failure == null) result.complete(value);
            else result.fail(failure);
        });
        return result;
    }

    private Async<Connected> attach(SshHostSetup.InstalledController controller) {
        AndroidSshSetup.SshSession ssh = (AndroidSshSetup.SshSession) controller.session();
        return controller.discover().thenCompose(endpoint -> ssh.forward(endpoint.port()).thenCompose(port -> {
            AndroidControllerTransport transport = new AndroidControllerTransport(http, port, endpoint, ssh::current);
            ControllerClient client = ControllerClients.create(transport);
            return client.info().thenCompose(info -> {
                if (!endpoint.epoch().equals(info.epoch()) || !endpoint.serviceId().equals(info.serviceId())) {
                    return Async.failed(new SecurityException("The SSH Controller Identity Changed"));
                }
                return client.workspaces().thenApply(ignored -> new Connected(ssh, client, transport, info, controller));
            });
        }));
    }

    private Async<Void> approveStorage(Connected link, BooleanSupplier current) {
        if (!current.getAsBoolean()) return Async.failed(new Async.Cancellation());
        return link.client.workspaces().thenCompose(rows -> {
            if (!current.getAsBoolean()) return Async.failed(new Async.Cancellation());
            String profileId = "remotely:profile:" + storageClient(link);
            if (Arrays.stream(rows).anyMatch(workspace -> profileId.equals(workspace.scope().workspaceId())
                    && workspace.features().stream().anyMatch(feature -> feature.owner() != ControllerOwner.SERVICE))) {
                return link.controller.serverStorage().thenCompose(root -> enrollStorage(link, root, current));
            }
            var profiles = Arrays.stream(rows).filter(workspace -> profile(workspace) && link.matches(workspace.scope()))
                    .map(workspace -> link.client.catalogue(workspace.binding()).handle((catalogue, failure) -> failure == null && catalogue != null
                            && workspace.binding().equals(catalogue.binding()) && allowsCreation(catalogue, nativeOperation(SshHostCreation.CREATE))
                            && allowsCreation(catalogue, nativeOperation(SshHostCreation.INSTALL_PACK)))).toList();
            return Async.allOf(profiles.toArray(Async<?>[]::new)).thenCompose(ignored -> {
                if (!current.getAsBoolean()) return Async.failed(new Async.Cancellation());
                if (profiles.stream().anyMatch(value -> Boolean.TRUE.equals(value.getNow(false)))) return Async.completed(null);
                return link.controller.serverStorage().thenCompose(root -> enrollStorage(link, root, current));
            });
        });
    }

    private static boolean profile(ControllerWorkspace workspace) {
        return !workspace.removing() && "remotely".equals(workspace.product()) && workspace.kind() == ControllerWorkspaceKind.PROFILE;
    }

    private static boolean allowsCreation(ControllerCatalogue catalogue, String operation) {
        return SshHostServers.operation(catalogue, operation) != null && SshHostServers.operation(catalogue, CONTENT + "outcome") != null;
    }

    private static String storageClient(Connected link) {
        return UUID.nameUUIDFromBytes(("remotely-direct-profile:" + link.info.serviceId()).getBytes(StandardCharsets.UTF_8)).toString();
    }

    private Async<Void> enrollStorage(Connected link, String root, BooleanSupplier current) {
        String clientId = storageClient(link);
        String profileId = "remotely:profile:" + clientId;
        var association = new ControllerAssociation(ControllerAssociation.State.UNLINKED_LOCAL, ControllerAssociation.Source.SSH,
                ControllerAssociation.ResourceKind.PROFILE, "local:" + link.info.serviceId() + ":" + profileId, profileId, "");
        var registration = new ControllerRegistration(profileId, ControllerWorkspaceKind.PROFILE, "remotely", "Server Storage", root, clientId,
                new ControllerProfile(profileId, "", "", "", Map.of()), ControllerProducts.profile("remotely"), new ControllerPolicy(true, true), association);
        return storageWorkspace(link, registration, current).thenCompose(existing -> {
            if (!current.getAsBoolean()) return Async.failed(new Async.Cancellation());
            if (existing != null) return Async.completed(existing);
            ControllerRequest request = link.request();
            return link.client.register(request, registration).thenCompose(receipt -> {
                verifyEnrollment(link, registration, request, receipt, "register");
                return storageWorkspace(link, registration, current);
            });
        }).thenCompose(workspace -> finishStorage(link, registration, workspace, current));
    }

    private Async<ControllerLocalWorkspace> storageWorkspace(Connected link, ControllerRegistration registration, BooleanSupplier current) {
        if (!current.getAsBoolean()) return Async.failed(new Async.Cancellation());
        return link.client.workspaces().thenCompose(rows -> {
            if (!current.getAsBoolean()) return Async.failed(new Async.Cancellation());
            ControllerWorkspace workspace = Arrays.stream(rows).filter(row -> registration.id().equals(row.scope().workspaceId())).findFirst().orElse(null);
            if (workspace == null) return Async.completed(null);
            if (!link.matches(workspace.scope()) || workspace.removing() || workspace.kind() != registration.kind()
                    || !registration.product().equals(workspace.product()) || !registration.association().equals(workspace.binding().association())
                    || !registration.id().equals(workspace.binding().profileId()) || !workspace.binding().instanceId().isEmpty()
                    || !workspace.policy().background() || !workspace.features().stream().map(ControllerFeature::id).collect(Collectors.toSet()).equals(registration.features())) {
                throw new SecurityException("The SSH Server Storage Profile Changed");
            }
            return link.client.local(workspace.scope(), registration.clientId()).thenApply(local -> {
                if (!workspace.binding().equals(local.workspace().binding()) || !registration.root().equals(local.root())
                        || !registration.clientId().equals(local.clientId())) throw new SecurityException("The SSH Server Storage Profile Changed");
                return local;
            });
        });
    }

    private Async<Void> finishStorage(Connected link, ControllerRegistration registration, ControllerLocalWorkspace storage, BooleanSupplier current) {
        if (!current.getAsBoolean()) return Async.failed(new Async.Cancellation());
        if (storage == null) return Async.failed(new SecurityException("The SSH Server Storage Profile Was Not Published"));
        ControllerWorkspace workspace = storage.workspace();
        ControllerFeature feature = workspace.features().stream().filter(value -> value.owner() != ControllerOwner.SERVICE).findFirst().orElse(null);
        if (feature == null) return Async.completed(null);
        boolean begin = feature.owner() == ControllerOwner.CLIENT;
        ControllerHandoff handoff = begin ? new ControllerHandoff(feature.id(), registration.clientId(), UUID.randomUUID().toString())
                : storage.handoffs().stream().filter(value -> feature.id().equals(value.featureId()) && registration.clientId().equals(value.clientId()))
                        .findFirst().orElseThrow(() -> new SecurityException("The SSH Server Storage Handoff Changed"));
        ControllerRequest request = new ControllerRequest(workspace.scope().requestNamespace(), UUID.randomUUID().toString());
        var call = new ControllerCall<>(request, workspace.binding(), feature.revision(), handoff);
        Async<ControllerOperation> transfer = begin ? link.client.beginHandoff(call) : link.client.completeHandoff(call);
        return transfer.thenCompose(receipt -> {
            verifyEnrollment(link, registration, request, receipt, begin ? "handoff.begin" : "handoff.complete");
            return storageWorkspace(link, registration, current);
        }).thenCompose(updated -> {
            ControllerOwner expected = begin ? ControllerOwner.DRAINING : ControllerOwner.SERVICE;
            if (updated == null || updated.workspace().features().stream().noneMatch(value -> feature.id().equals(value.id())
                    && value.owner() == expected && !feature.revision().equals(value.revision()))) {
                return Async.failed(new SecurityException("The SSH Server Storage Handoff Was Not Published"));
            }
            return finishStorage(link, registration, updated, current);
        });
    }

    private static void verifyEnrollment(Connected link, ControllerRegistration registration, ControllerRequest request, ControllerOperation receipt, String kind) {
        if (receipt == null || !request.id().equals(receipt.id()) || !link.matches(receipt.scope())
                || !registration.id().equals(receipt.scope().workspaceId()) || !"registry".equals(receipt.feature())
                || !request.namespace().equals(receipt.scope().requestNamespace()) || !kind.equals(receipt.kind()) || receipt.state() != ControllerOperation.State.SUCCEEDED) {
            throw new SecurityException("The SSH Server Storage Enrollment Was Not Confirmed");
        }
    }

    Async<Void> remove(String id) {
        return Async.supplyAsync(() -> {
            synchronized (this) {
                Saved host = saved.get(id);
                if (host == null || closed) return null;
                Map<String, Saved> hosts = new LinkedHashMap<>(saved);
                hosts.remove(id);
                save(hosts);
                var attempt = pending.remove(id);
                if (attempt != null) attempt.cancel();
                var session = connected.remove(id);
                if (session != null) session.close();
                CredentialsManager.deletePassword(SERVICE, id);
                if (saved.values().stream().noneMatch(value -> value.address.equalsIgnoreCase(host.address) && value.port == host.port)) {
                    onboarding.forget(host.address, host.port);
                }
                return null;
            }
        });
    }

    void forget(String address, int port) { onboarding.forget(address, port); }

    private Async<byte[]> asset(String location, int exact, int limit, String integrity) {
        ReStudioEnvironment packages = BuildConfig.SSH_CONTROLLER_DEV_RELEASES ? ReStudioEnvironment.DEVELOPMENT : environment.get();
        return Async.supplyAsync(() -> {
            try {
                byte[] bytes;
                if ("controller/install/unix.sh".equals(location)) {
                    try (var input = assets.open(location, AssetManager.ACCESS_STREAMING)) {
                        bytes = input.readNBytes(limit + 1);
                    }
                } else {
                    if (limit > ControllerReleaseCatalog.MANIFEST_LIMIT) throw new IOException("Only Controller Release Metadata Can Be Downloaded On Android");
                    bytes = ControllerReleaseDownloads.read(URI.create(location), packages, limit);
                }
                if (bytes.length == 0 || bytes.length > limit || exact != 0 && bytes.length != exact) {
                    throw new IOException("The Controller Asset Size Does Not Match");
                }
                if (!integrity.isEmpty()) {
                    String digest = "sha256-" + Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes));
                    if (!integrity.equals(digest)) throw new IOException("The Controller Asset Checksum Does Not Match");
                }
                return bytes;
            } catch (IOException failure) { throw new UncheckedIOException(failure); }
            catch (NoSuchAlgorithmException failure) { throw new IllegalStateException(failure); }
        });
    }

    @Override public synchronized void close() {
        closed = true;
        if (setup != null) setup.cancel();
        List.copyOf(pending.values()).forEach(Async::cancel);
        pending.clear();
        connected.values().forEach(Connected::close);
        connected.clear();
    }

    final class Connected {
        private final String terminalIdentity = UUID.randomUUID().toString();
        private final AndroidSshSetup.SshSession ssh;
        private final ControllerClient client;
        private final AndroidControllerTransport transport;
        private final ContentClient content;
        private final ControllerInfo info;
        private final SshHostSetup.InstalledController controller;
        private final Map<String, Workspace> workspaces = new ConcurrentHashMap<>();
        private final Map<ClientServerView, SshHostReSync> reSync = new LinkedHashMap<>();

        private Connected(AndroidSshSetup.SshSession ssh, ControllerClient client, AndroidControllerTransport transport, ControllerInfo info,
                          SshHostSetup.InstalledController controller) {
            this.ssh = ssh;
            this.client = client;
            this.transport = transport;
            this.content = new ContentClient(transport);
            this.info = info;
            this.controller = controller;
        }

        String terminalIdentity() { return terminalIdentity; }

        boolean current(String id) { return savedHost(id) && connected.get(id) == this && ssh.current(); }

        TerminalSession openShell(String id, TerminalSize size) throws IOException {
            if (!current(id)) throw new IOException("The SSH Connection Changed");
            return ssh.openShell(size);
        }

        private boolean matches(ControllerScope scope) {
            return scope != null && info.serviceId().equals(scope.serviceId()) && info.epoch().equals(scope.epoch());
        }

        private ControllerRequest request() { return new ControllerRequest(info.requestNamespace(), UUID.randomUUID().toString()); }

        private synchronized void close() {
            ssh.close();
            reSync.values().forEach(SshHostReSync::close);
            reSync.clear();
            workspaces.values().forEach(workspace -> workspace.resources.close());
            workspaces.clear();
        }

        private synchronized List<Workspace> inventory(Saved host, ControllerWorkspace[] rows) {
            Map<String, Workspace> current = new LinkedHashMap<>();
            for (ControllerWorkspace row : rows) {
                if (!SshHostServers.visible(row) && !profile(row)) continue;
                if (!matches(row.scope())) throw new SecurityException("The SSH Controller Identity Changed");
                String id = host.id + "/" + row.scope().workspaceId();
                Workspace previous = workspaces.get(id);
                boolean same = previous != null && previous.retainsView(row.binding());
                Workspace value = same && previous.data.equals(row) ? previous
                        : same ? new Workspace(host, this, row, previous.view, previous.resources) : new Workspace(host, this, row);
                if (current.putIfAbsent(id, value) != null) throw new IllegalStateException("Controller Workspace Was Duplicated");
            }
            workspaces.entrySet().removeIf(entry -> {
                if (current.containsKey(entry.getKey())) return false;
                entry.getValue().resources.close();
                closeReSync(entry.getValue().view);
                return true;
            });
            current.forEach((id, next) -> {
                Workspace previous = workspaces.put(id, next);
                if (previous != null && previous.resources != next.resources) {
                    previous.resources.close();
                    closeReSync(previous.view);
                }
            });
            return List.copyOf(current.values());
        }

        private synchronized SshHostReSync reSync(Workspace workspace, FlowManager flows, WebSocketTransport sockets) {
            if (!workspace.selected()) throw new Async.Cancellation();
            return reSync.computeIfAbsent(workspace.view, view -> new SshHostReSync(flows, view.name, workspace::reSyncFile,
                    workspace::selected, sockets, ssh::forwardReSync, release -> Async.supplyAsync(() -> { release.run(); return null; })));
        }

        private void closeReSync(ClientServerView view) {
            SshHostReSync session = reSync.remove(view);
            if (session != null) session.close();
        }
    }

    final class Workspace implements ServerUiCapabilityProvider {
        private final Saved host;
        private final Connected link;
        private final ControllerWorkspace data;
        private final ClientServerView view;
        private final SshHostServers.Appearance appearance = new SshHostServers.Appearance();
        private volatile ControllerAssociation sharingAssociation;
        private final SshHostResources.Slot resources;
        private final SshHostFiles files;
        private final AndroidSshTransfers transfers;
        private Async<ControllerCatalogue> catalogue;

        private Workspace(Saved host, Connected link, ControllerWorkspace data) {
            this(host, link, data, SshHostServers.view(host.id, host.address, SERVER_TYPE, data), new SshHostResources.Slot());
        }

        private Workspace(Saved host, Connected link, ControllerWorkspace data, ClientServerView view, SshHostResources.Slot resources) {
            this.host = host;
            this.link = link;
            this.data = data;
            this.view = view;
            this.resources = resources;
            Supplier<SshHostRepairs.Target> selected = () -> currentWorkspace().repairTarget(() -> true);
            transfers = new AndroidSshTransfers(context, selected, () -> currentWorkspace().supportsBatchDownload());
            files = new SshHostFiles(view, selected, action -> currentWorkspace().availability(view, action).available(), transfers);
        }

        private ClientServerView view() { return view; }
        SshHostFiles files() { return files; }
        SshHostReSync reSync(FlowManager flows, WebSocketTransport sockets) { return link.reSync(this, flows, sockets); }

        private Async<ContentFileModels.View> reSyncFile(ContentFileModels.Query query) {
            Workspace selected = currentWorkspace();
            if (!selected.current()) return Async.failed(new Async.Cancellation());
            ControllerFeature content = selected.data.features().stream().filter(feature -> ContentService.FEATURE.equals(feature.id())
                    && feature.owner() == ControllerOwner.SERVICE && feature.ready() == ControllerReady.READY).findFirst().orElse(null);
            if (content == null) return Async.failed(new UnsupportedOperationException("Controller File Access Is Unavailable"));
            return link.content.fileQuery(new ControllerCall<>(selected.request(), selected.binding(), content.revision(), query)).thenApply(value -> {
                if (!selected.current()) throw new Async.Cancellation();
                return value;
            });
        }

        private Workspace currentWorkspace() {
            Workspace resident = link.workspaces.get(view.identifier);
            return resident != null && resident.view == view && retainsView(resident.binding()) ? resident : this;
        }

        private boolean retainsView(ControllerBinding candidate) {
            if (binding().sameOwner(candidate)) return true;
            ControllerAssociation approved = sharingAssociation;
            ControllerBinding original = binding();
            return approved != null && new ControllerBinding(original.scope(), original.kind(), original.profileId(), original.instanceId(),
                    original.revision(), approved).sameOwner(candidate);
        }

        boolean selected() { return currentWorkspace().current(); }

        Async<JsonObject> settingsRequest(String action, JsonObject arguments) {
            Workspace selected = currentWorkspace();
            if (!selected.current()) return Async.failed(new Async.Cancellation());
            return SshHostSettings.request(selected.repairTarget(() -> true), selected.availability(view, "settings.write").available(),
                    action, arguments, () -> selected.refreshRepairBinding(() -> true).thenApply(ignored -> currentWorkspace().repairTarget(() -> true)));
        }
        private Async<Void> loadAppearance() { return appearance.load(this::read, view, this::current); }
        ControllerBinding binding() { return data.binding(); }

        ClientServerView serverView() { return view; }

        ServerCollaborationSettingsProvider collaborationSettings(CollaborationComposition composition) {
            if (!sharingReady()) return ServerCollaborationSettingsProvider.unavailable("This Controller Does Not Offer ReCollab Settings");
            var service = environment.get();
            if (service == ReStudioEnvironment.LOCAL) return ServerCollaborationSettingsProvider.unavailable("Sign In To ReStudio To Share This Server");
            String account = service == ReStudioEnvironment.DEVELOPMENT ? "ReStudio Dev" : "ReStudio";
            if (!binding().profileId().equals("remotely:profile:" + storageClient(link))) {
                return composition.sshOwner(binding().association(), view, this::sharingReady, this::sharingStore);
            }
            return composition.sshOwner(binding().association(), view, this::sharingReady,
                    this::sharingStore,
                    (cloud, active) -> sharing(composition, active, service).restore(cloud),
                    (cloud, active) -> sharing(composition, active, service).prepare(cloud, composition.accountSubject().get(), view.name),
                    "90-Day Hosting Permission Through " + account);
        }

        private KeyValueStore sharingStore() {
            return ScreenManager.getInstance().getHostActionHandler().persistentStore("ssh.collaboration." + view.identifier);
        }

        private boolean sharingReady() {
            Workspace selected = currentWorkspace();
            return selected.current() && SshHostServers.sharingReady(selected.data);
        }

        private AndroidSshSharing sharing(CollaborationComposition composition, BooleanSupplier active, ReStudioEnvironment service) {
            Workspace selected = currentWorkspace();
            ReStudio studio = ReStudio.getInstance();
            String subject = composition.accountSubject().get();
            if (!active.getAsBoolean() || studio == null || !studio.isAuthenticated() || studio.authority() == null
                    || studio.getEnvironment() != service || !subject.equals(studio.authority().userId())) {
                throw new SecurityException("The Signed In ReStudio Account Changed");
            }
            String fingerprint = link.ssh.sharingFingerprint();
            BooleanSupplier current = () -> active.getAsBoolean() && studio.getEnvironment() == service && studio.authority() != null
                    && subject.equals(studio.authority().userId()) && fingerprint.equals(link.ssh.sharingFingerprint());
            return new AndroidSshSharing(link.client, link.transport, selected.binding(), storageClient(link), fingerprint,
                    service.name(), studio.getApi().async(), current, selected::approveSharing, selected::adoptSharing);
        }

        private void approveSharing(ControllerAssociation association) {
            synchronized (link) {
                Workspace selected = currentWorkspace();
                if (!selected.current() || !binding().sameOwner(selected.binding())) throw new Async.Cancellation();
                sharingAssociation = association;
                selected.sharingAssociation = association;
            }
        }

        private void adoptSharing(ControllerWorkspace committed) {
            synchronized (link) {
                Workspace selected = currentWorkspace();
                if (!selected.current()) throw new Async.Cancellation();
                if (!selected.retainsView(committed.binding()) || !SshHostServers.sharingReady(committed)) throw new SecurityException("The SSH Server Sharing Source Changed");
                link.workspaces.put(view.identifier, new Workspace(host, link, committed, view, resources));
            }
        }

        ContentResourceUi resources(ResourceMarketplaceProviderAdapter marketplace, RebaseConfigStore settings) {
            if (!current()) return null;
            return resources.get(() -> {
                KeyValueStore preferences = ScreenManager.getInstance().getHostActionHandler().persistentStore("ssh.resources." + view.identifier);
                return new SshHostResources(view, this::controllerSource, this::controllerReceipt,
                        scheduler, marketplace, preferences, settings, () -> servers(host.id).thenApply(ignored -> null));
            });
        }

        AsyncServerScheduleFeature schedules() { return SshHostSchedules.create(this::controllerSource, this::controllerReceipt, scheduler); }

        BackupSettingsProvider backups(RemoteServerConfigurationTarget draft) {
            return SshHostBackups.create(this::controllerSource, this::controllerReceipt, scheduler, draft,
                    () -> SshHostServers.status(currentWorkspace()::read), this::downloadBackup);
        }

        private Async<SshHostBackups.ArchiveFile> downloadBackup(String id, BiConsumer<Long, Long> progress, BooleanSupplier cancelled) {
            Workspace selected = currentWorkspace();
            if (!selected.current()) return Async.failed(new Async.Cancellation());
            ControllerFeature backups = selected.data.features().stream()
                    .filter(feature -> "backups".equals(feature.id()) && feature.owner() == ControllerOwner.SERVICE && feature.ready() == ControllerReady.READY)
                    .findFirst().orElse(null);
            if (backups == null) return Async.failed(new UnsupportedOperationException("Controller Backup Downloads Are Unavailable"));
            var client = new ControllerBackupClient(link.transport, selected::binding, backups::revision);
            var read = new SshHostServers.Read() {
                @Override public <Q, T> Async<T> read(String path, Q input, Class<Q> type, Class<T> result) {
                    if (!selected.current()) return Async.failed(new Async.Cancellation());
                    var call = new ControllerCall<>(selected.request(), selected.binding(), backups.revision(), input);
                    return link.transport.post(path, call, result).thenApply(value -> {
                        if (!selected.current()) throw new Async.Cancellation();
                        return value;
                    });
                }
            };
            return transfers.downloadBackup(client, read, id, progress, cancelled);
        }

        SshHostWorldMap worldMap() {
            Workspace owner = currentWorkspace();
            var source = owner.controllerSource();
            return source == null ? null : new SshHostWorldMap(source, owner::current);
        }

        private SshHostServers.Source controllerSource() {
            Workspace target = workspace(view);
            return target == null ? null : new SshHostServers.Source(target.binding(), target::knownCatalogue,
                    target::catalogue, target::invokeController);
        }

        private Async<ControllerInvocationResult> invokeController(ControllerCall<ControllerInvoke> call) {
            return link.client.invoke(call).whenComplete((unused, failure) -> {
                if (!(failure instanceof ControllerRejected rejected) || !rejected.catalogueChanged()) return;
                synchronized (this) {
                    ControllerCatalogue known = knownCatalogue();
                    if (known != null && known.stamp().equals(call.input().catalogueStamp())) catalogue = null;
                }
            });
        }

        private Async<ControllerOperation> controllerReceipt(ControllerScope scope, String feature, ControllerRequest request) {
            Workspace target = workspace(view);
            return target != null && target.data.scope().equals(scope) ? target.link.client.operation(scope, feature, request)
                    : Async.failed(new Async.Cancellation());
        }

        private synchronized ControllerCatalogue knownCatalogue() { return catalogue == null ? null : catalogue.getNow(null); }

        boolean current() {
            return !closed && link.ssh.current() && connected.get(host.id) == link && link.workspaces.get(view.identifier) == this;
        }

        private synchronized Async<ControllerCatalogue> catalogue() {
            if (!current()) return Async.failed(new Async.Cancellation());
            if (catalogue == null) {
                Async<ControllerCatalogue> request = link.client.catalogue(data.binding()).thenApply(value -> {
                    if (!current() || !data.binding().equals(value.binding())) throw new SecurityException("The SSH Server Changed");
                    return value;
                });
                catalogue = request;
                request.whenComplete((result, failure) -> {
                    if (failure != null) invalidate(request);
                });
                return observe(request);
            }
            return observe(catalogue);
        }

        private synchronized void invalidate(Async<ControllerCatalogue> request) {
            if (catalogue == request) catalogue = null;
        }

        private synchronized boolean allows(String operation) {
            ControllerCatalogue known = catalogue == null ? null : catalogue.getNow(null);
            return current() && known != null && allowsCreation(known, operation);
        }

        private ControllerRequest request() { return new ControllerRequest(data.scope().requestNamespace(), UUID.randomUUID().toString()); }

        private SshHostCreation.Profile creationProfile() {
            return new SshHostCreation.Profile(data.binding(), request -> link.client.operation(data.scope(), ContentService.FEATURE, request),
                    request -> read(CONTENT + "outcome", new ContentModels.OperationRequest(request), ContentModels.OperationRequest.class, ContentModels.Outcome.class),
                    binding -> {
                        Workspace published = link.workspaces.get(host.id + "/" + binding.scope().workspaceId());
                        return published == null ? null : new SshHostCreation.Published(published.data, published.view);
                    }, this::current);
        }

        private <Q> Async<ControllerInvocationResult> invoke(String operation, ControllerRequest id, Q input, Class<Q> request) {
            return catalogue().thenCompose(value -> {
                if (!current()) return Async.failed(new Async.Cancellation());
                ControllerCatalogue.Entry entry = SshHostServers.operation(value, operation);
                if (entry == null) return Async.failed(new UnsupportedOperationException("Controller Operation Is Unavailable"));
                return link.client.invoke(SshHostServers.call(value, entry, operation, id, CODECS.require(request).encode(input))).thenApply(reply -> {
                    if (!current()) throw new Async.Cancellation();
                    return reply;
                }).exceptionallyCompose(failure -> {
                    if (failure instanceof ControllerRejected rejected && rejected.catalogueChanged()) {
                        synchronized (this) { catalogue = null; }
                    }
                    return Async.failed(failure);
                });
            });
        }

        private <Q, T> Async<T> read(String operation, Q input, Class<Q> request, Class<T> result) {
            return invoke(operation, request(), input, request).thenApply(reply -> {
                if (reply.operation() != null && reply.operation().state() != ControllerOperation.State.SUCCEEDED) {
                    throw new IllegalStateException("Controller Operation Did Not Complete");
                }
                return CODECS.require(result).decode(reply.value());
            });
        }

        @Override public ObservationKey observationKey(Object server) {
            return new ObservationKey(List.of("ssh", host.id, data.scope().serviceId(), data.scope().epoch(), data.binding().revision()), view.identifier);
        }

        @Override public Async<ServerCapabilities> refresh(ClientServerView server) {
            if (server != view) return Async.failed(new Async.Cancellation());
            return catalogue().thenApply(value -> {
                Map<String, CapabilityAvailability> actions = new LinkedHashMap<>();
                for (String action : ACTIONS) {
                    boolean available = supports(value, action);
                    actions.put(action, new CapabilityAvailability(available, available ? "" : "Controller Operation Is Unavailable", "ssh"));
                }
                return new ServerCapabilities(view.identifier, actions, null);
            });
        }

        @Override public Availability availability(ClientServerView server, Capability capability) { return availability(server, capability.action()); }

        @Override public synchronized Availability availability(ClientServerView server, String action) {
            if (!current() || server != view) return Availability.missing("The Selected SSH Server Changed");
            if (!ACTIONS.contains(action)) {
                return Availability.missing("This SSH Server Operation Is Unavailable On Android");
            }
            ControllerCatalogue known = catalogue == null ? null : catalogue.getNow(null);
            if (known == null) return Availability.loading("Loading Controller Capabilities");
            return supports(known, action) ? Availability.supported() : Availability.missing("Controller Operation Is Unavailable");
        }

        private boolean supports(ControllerCatalogue value, String action) {
            return switch (action) {
                case "server.state" -> SshHostServers.operation(value, SshHostServers.STATUS) != null;
                case "health.read" -> SshHostServers.operation(value, SshHostServers.HEALTH) != null;
                case "resources.read" -> SshHostServers.operation(value, SshHostServers.RESOURCES) != null;
                case "server.lifecycle", "server.kill", "console.command" -> SshHostServers.operation(value, SshHostServers.NATIVE_SCOPE) != null
                        && SshHostServers.operation(value, SshHostServers.SUBMIT) != null && SshHostServers.operation(value, SshHostServers.NATIVE_FIND) != null;
                case "console.terminal" -> SshHostConsole.supported(value, SshHostServers.NATIVE_SCOPE);
                case "files.list", "files.write", "files.storage" -> SshHostFiles.supports(value, action);
                case "files.upload" -> supportsTransfer(value, "files-upload");
                case "files.download" -> supportsTransfer(value, "files-download");
                case "settings.read", "settings.write" -> SshHostSettings.supports(value, action);
                case SshHostWorldMap.READ -> SshHostWorldMap.supported(value);
                default -> false;
            };
        }

        private boolean supportsTransfer(ControllerCatalogue value, String operation) {
            return SshHostFiles.supports(value, "files.list") && SshHostServers.operation(value, CONTENT + operation) != null
                    && SshHostServers.operation(value, CONTENT + "files-ready") != null
                    && SshHostServers.operation(value, CONTENT + "files-transfer") != null;
        }

        private synchronized boolean supportsBatchDownload() {
            ControllerCatalogue known = catalogue == null ? null : catalogue.getNow(null);
            return current() && known != null && SshHostServers.operation(known, CONTENT + "files-read-batch") != null;
        }

        TerminalSessionProvider terminal(BooleanSupplier selected) {
            BooleanSupplier available = () -> selected.getAsBoolean() && availability(view, "console.terminal").available();
            return SshHostConsole.provider(view.name, available, this::read, SshHostServers.NATIVE_SCOPE,
                    (input, output) -> SshHostConsole.readPages(this::read, scheduler, available, input, output));
        }

        synchronized boolean supportsRepair(String repair) {
            ControllerCatalogue known = catalogue == null ? null : catalogue.getNow(null);
            return current() && known != null && SshHostRepairs.supported(known, repair, true);
        }

        Async<Void> repair(String repair, BooleanSupplier selected) {
            if (!selected.getAsBoolean() || !current()) return Async.failed(new Async.Cancellation());
            return catalogue().thenCompose(value -> {
                if (!SshHostRepairs.supported(value, repair, true)) return Async.failed(new UnsupportedOperationException("Server Repair Is Unavailable"));
                return SshHostRepairs.repair(repairTarget(selected), repair, SshHostRepairs.supported(value, "java-runtime", true));
            }).thenCompose(ignored -> SshHostRepairs.changesBinding(repair) ? refreshRepairBinding(selected) : Async.completed(null));
        }

        private Async<Void> refreshRepairBinding(BooleanSupplier selected) {
            if (!selected.getAsBoolean() || !current()) return Async.failed(new Async.Cancellation());
            return link.client.workspaces().thenCompose(rows -> {
                ControllerWorkspace updated = SshHostRepairs.repairWorkspace(data.binding(), rows);
                if (updated.binding().equals(data.binding())) return Async.completed(null);
                return link.client.catalogue(updated.binding()).thenAccept(known -> {
                    if (!selected.getAsBoolean() || !current() || !updated.binding().equals(known.binding())) throw new Async.Cancellation();
                    Workspace replacement = new Workspace(host, link, updated, view, resources);
                    replacement.catalogue = Async.completed(known);
                    if (!link.workspaces.replace(view.identifier, this, replacement)) throw new Async.Cancellation();
                });
            });
        }

        private SshHostRepairs.Target repairTarget(BooleanSupplier selected) {
            return new SshHostRepairs.Target(data.binding(), this::read, this::submitRepair,
                    (feature, request) -> link.client.operation(data.scope(), feature, request), scheduler,
                    () -> selected.getAsBoolean() && current());
        }

        private <Q> Async<ControllerOperation> submitRepair(String operation, ControllerRequest request, Q input, Class<Q> type) {
            return invoke(operation, request, input, type).thenApply(value -> CODECS.require(ControllerOperation.class).decode(value.value()));
        }

        @Override public Async<ServerStatus> status(ClientServerView server) { return SshHostServers.status(this::read); }

        Async<ServerMetrics> metrics() { return SshHostServers.metrics(this::read); }

        @Override public Async<Void> sendCommand(ClientServerView server, String command) {
            return SshHostServers.control(this::read, SshHostServers.NATIVE_SCOPE, SshHostServers.NATIVE_FIND, ExecutionControl.Action.COMMAND, command, scheduler, () -> server == view && current());
        }

        @Override public Async<Void> setPower(ClientServerView server, String signal) {
            return SshHostServers.power(this::read, SshHostServers.NATIVE_SCOPE, SshHostServers.NATIVE_FIND, signal, scheduler, () -> server == view && current());
        }

        Async<ServerHealth> health() {
            return read(SshHostServers.HEALTH, new ServerExecutionRequests.Empty(), ServerExecutionRequests.Empty.class, ServerHealth.class)
                    .thenCompose(value -> supportsRepair("java-runtime") ? SshHostJava.health(repairTarget(() -> true), value) : Async.completed(value));
        }
    }

    private record Saved(String id, String name, String address, int port, String user, String authMode) {
        private RemoteHostDraft draft(String password, String passphrase) {
            return new RemoteHostDraft(id, name, user, address, port, "SSH", authMode, password, "", "", passphrase, "");
        }
    }
    private record Secret(String password, String key, String passphrase) {
        @Override public String toString() { return "Secret[Redacted]"; }
    }
}
