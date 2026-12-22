package redxax.oxy.remotely.collaboration;

import restudio.rebase.collaboration.CollaborationWire;
import restudio.rebase.settings.MinecraftPropertySettings;

import com.google.gson.JsonObject;
import restudio.rebase.collaboration.CollaborationControllerRoutes;
import restudio.rebase.collaboration.CollaborationControllerSession;
import restudio.rebase.backend.player.PlayerCommand;
import restudio.rebase.backend.player.PlayerCustomActions;
import restudio.rebase.backend.player.PlayerActionResult;
import restudio.rebase.backend.player.PlayerHistory;
import restudio.rebase.backend.player.PlayerPolicies;
import restudio.rebase.backend.player.PlayerDetails;
import restudio.rebase.backend.player.PlayerEquipment;
import restudio.rebase.backend.player.PlayerStatistics;
import restudio.rebase.minecraft.PlayerRead;
import java.util.UUID;
import java.util.stream.Stream;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import redxax.oxy.remotely.RemotelyServerApi;
import redxax.oxy.remotely.data.flow.FlowManager;
import redxax.oxy.remotely.util.TaskSchedulers;
import redxax.oxy.remotely.ui.server.ServerScreenHost;
import redxax.oxy.remotely.ui.server.ServerUiCapabilityProvider;
import restudio.rebase.backend.CapabilityDescriptor;
import restudio.rebase.backend.CapabilityIds;
import restudio.rebase.backend.DeveloperCapabilityProvider;
import restudio.rebase.backend.RemoteFileSystemProvider;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.backend.TerminalSession;
import restudio.rebase.backend.TerminalSize;
import restudio.rebase.backend.player.PlayerSnapshot;
import restudio.rebase.backend.player.PlayerRosterObservation;
import restudio.rebase.backend.player.PlayerWire;
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.Presentation;
import restudio.rescreen.platform.TaskScheduler;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import restudio.rebase.backend.ServerExecutionRequests;

public final class CollaborationGuestCapabilities implements ServerUiCapabilityProvider {
    private static final Set<String> CONTROLLER_ACTIONS = CollaborationControllerRoutes.all().stream().flatMap(route -> route.actions().stream()).collect(Collectors.toUnmodifiableSet());
    private static final List<String> ACTIONS = Stream.concat(List.of("file.list", "file.read", "file.write", "file.create", "file.delete", "file.move", "terminal.view", "terminal.sendCommand", "server.start", "server.stop", "server.restart", "server.kill", "server.state", "players.list", MinecraftPropertySettings.READ, MinecraftPropertySettings.SAVE, "settings.read", "settings.save", "backup.list", "backup.create", "backup.delete", "backup.restore", "backup.extend", "backup.download", "resync.open", "resync.send", "resync.poll", "resync.close", "controller.workspace", "controller.receipt", "backup.policy", "backup.cleanup").stream(), CollaborationControllerRoutes.all().stream().flatMap(route -> route.actions().stream())).distinct().toList();
    private static final long STATUS_RESIDENT_MS = 2_000;
    private static final long STATUS_HIDDEN_MS = 5_000;
    private static final long STATUS_STUCK_MS = 15_000;
    private final CollaborationGuestTarget target;
    private Async<ServerModels.ServerStatus> statusRead;
    private long statusReadAt;
    private volatile Map<String, CapabilityDescriptor> actions;
    private final DeveloperCapabilityProvider developer;
    private volatile RemotelyServerApi.ServerCapabilities inventory;
    private Map<String, CapabilityDescriptor> hostStamp = Map.of();
    private Map<String, CapabilityDescriptor> developerInventory;
    private final Set<Runnable> listeners = new LinkedHashSet<>();

    public CollaborationGuestCapabilities(CollaborationGuestTarget target, Map<String, CapabilityDescriptor> hostActions) {
        this.target = Objects.requireNonNull(target);
        install(hostActions);
        developer = new DeveloperCapabilityProvider() {
            @Override public RemoteFileSystemProvider logicalFilesystem() { return target.files(); }
            @Override public TaskScheduler scheduler() { return TaskSchedulers.current(); }
            @Override public Async<TerminalSession> openTerminal(TerminalSize size, Consumer<String> outputConsumer) {
                try {
                    TerminalSession session = target.terminal().open(size);
                    if (outputConsumer != null) session.transport().onOutput(outputConsumer);
                    return Async.completed(session);
                } catch (Throwable failure) {
                    return Async.failed(failure);
                }
            }
            @Override public Map<String, CapabilityDescriptor> capabilities() {
                synchronized (CollaborationGuestCapabilities.this) {
                    if (developerInventory != null) return developerInventory;
                    Map<String, CapabilityDescriptor> result = new LinkedHashMap<>(DeveloperCapabilityProvider.unavailable().capabilities());
                    result.putAll(target.files().capabilities());
                    CapabilityDescriptor files = actions.get("file.list");
                    CapabilityDescriptor terminal = actions.get("terminal.view");
                    result.put(CapabilityIds.DEVELOPER, new CapabilityDescriptor(CapabilityIds.DEVELOPER, files.available(), files.detail()));
                    result.put(CapabilityIds.TERMINAL, new CapabilityDescriptor(CapabilityIds.TERMINAL, terminal.available(), terminal.detail()));
                    developerInventory = Map.copyOf(result);
                    return developerInventory;
                }
            }
            @Override public CapabilityDescriptor capability(String id) {
                return target.active() ? DeveloperCapabilityProvider.super.capability(id) : CapabilityDescriptor.unavailable(id, "Collaboration Session Has Ended");
            }
        };
    }

    private synchronized void install(Map<String, CapabilityDescriptor> hostActions) {
        Map<String, CapabilityDescriptor> supported = Map.copyOf(hostActions);
        Set<String> permissions = Set.copyOf(target.authorization().permissions());
        Map<String, CapabilityDescriptor> admitted = new LinkedHashMap<>();
        for (String action : ACTIONS) {
            CapabilityDescriptor host = supported.get(action);
            if (host == null || !host.available()) {
                admitted.put(action, CapabilityDescriptor.unavailable(action, host == null ? "Owner Backend Does Not Support This Action" : host.detail()));
            } else if (!permissions.contains("*") && !permissions.containsAll(CollaborationWire.permissions(action))) {
                admitted.put(action, CapabilityDescriptor.unavailable(action, "Your Shared Server Permissions Do Not Allow This Action"));
            } else if (action.startsWith("file.") && target.authorization().scopes().stream().noneMatch(scope -> scope.actions().contains(action))) {
                admitted.put(action, CapabilityDescriptor.unavailable(action, "No Shared File Scope Allows This Action"));
            } else if (!action.equals("controller.receipt") && !action.startsWith("file.") && target.authorization().scopes().stream()
                    .noneMatch(scope -> CollaborationWire.contains(scope, action, "/") || CONTROLLER_ACTIONS.contains(action)
                            && CollaborationWire.contains(scope, "controller.operation", "/"))) {
                admitted.put(action, CapabilityDescriptor.unavailable(action, "Your Shared Session Does Not Include This Action"));
            } else {
                admitted.put(action, CapabilityDescriptor.supported(action));
            }
        }
        if (admitted.get("resync.open").available()) {
            for (String action : List.of("resync.send", "resync.poll", "resync.close")) {
                CapabilityDescriptor capability = admitted.get(action);
                if (capability.available()) continue;
                admitted.put("resync.open", CapabilityDescriptor.unavailable("resync.open", capability.detail()));
                break;
            }
        }
        actions = Map.copyOf(admitted);
        Map<String, RemotelyServerApi.CapabilityAvailability> available = new LinkedHashMap<>();
        actions.forEach((action, value) -> available.put(action, new RemotelyServerApi.CapabilityAvailability(value.available(), value.detail(), "collaboration")));
        for (String alias : List.of("files.list", "files.read", "files.write", "console.command", "console.terminal")) {
            String semantic = switch (alias) {
                case "files.list" -> "file.list";
                case "files.read" -> "file.read";
                case "files.write" -> "file.write";
                case "console.command" -> "terminal.sendCommand";
                default -> "terminal.view";
            };
            available.put(alias, available.get(semantic));
        }
        hostStamp = supported;
        developerInventory = null;
        inventory = new RemotelyServerApi.ServerCapabilities(target.id(), available, new RemotelyServerApi.ReSyncAvailability(actions.get("resync.open").available(), actions.get("resync.open").detail(), "collaboration", List.of()));
    }

    void refreshHost(Map<String, CapabilityDescriptor> hostActions) {
        synchronized (this) {
            if (hostStamp.equals(hostActions)) return;
            install(hostActions);
        }
        changed();
    }

    public CapabilityDescriptor action(String action) {
        if (!target.active()) return CapabilityDescriptor.unavailable(action, "Collaboration Session Has Ended");
        CapabilityDescriptor value = actions.get(action);
        return value == null ? CapabilityDescriptor.unavailable(action, "This Action Is Unavailable In Collaboration") : value;
    }

    public Map<String, CapabilityDescriptor> actions() { return actions; }
    @Override public ObservationKey observationKey(Object server) {
        if (!owns(server)) throw new IllegalStateException("The Shared Server Target Changed");
        return target.observationKey();
    }
    @Override public Async<RemotelyServerApi.ServerCapabilities> refresh(ServerModels.ClientServerView server) {
        return owns(server) && target.active() ? Async.completed(inventory) : unavailable();
    }
    @Override public void addCapabilityListener(Runnable listener) { synchronized (listeners) { listeners.add(Objects.requireNonNull(listener)); } }
    @Override public void removeCapabilityListener(Runnable listener) { synchronized (listeners) { listeners.remove(listener); } }
    void changed() {
        List<Runnable> snapshot;
        synchronized (listeners) { snapshot = List.copyOf(listeners); }
        for (Runnable listener : snapshot) {
            try { listener.run(); }
            catch (RuntimeException ignored) { }
        }
    }
    void closed() { changed(); synchronized (listeners) { listeners.clear(); } }
    @Override public String serverId(Object server) { return owns(server) ? target.id() : ""; }
    @Override public String serverId(ServerModels.ClientServerView server) { return serverId((Object) server); }
    @Override public String reSyncServerId(Object server) { return owns(server) ? target.reSyncServerId() : ""; }
    @Override public void connectReSync(Object server, FlowManager flows) {
        if (owns(server) && action("resync.open").available()) CollaborationReSyncTransport.ensure(target, flows, TaskSchedulers.current());
    }
    @Override public String serverName(Object server) { return owns(server) ? target.name() : ""; }
    @Override public String serverDataRoot(Object server) { return owns(server) ? target.path() : ""; }
    @Override public DeveloperCapabilityProvider developer(Object server) { return owns(server) ? developer : DeveloperCapabilityProvider.unavailable(); }
    @Override public DeveloperCapabilityProvider developer(ServerModels.ClientServerView server) { return developer((Object) server); }
    @Override public DeveloperCapabilityProvider developer(String serverId) { return target.id().equals(serverId) ? developer : DeveloperCapabilityProvider.unavailable(); }
    @Override public boolean serverRunning(Object server) { return owns(server) && target.state() == ServerScreenHost.ServerState.RUNNING; }
    @Override public boolean serverStopped(Object server) { return owns(server) && target.state() == ServerScreenHost.ServerState.STOPPED; }
    @Override public void observeStatus(Object server, ServerModels.ServerStatus status) {
        if (owns(server) && target.active() && status != null) target.setState(status.installing ? ServerScreenHost.ServerState.INSTALLING : ServerScreenHost.ServerState.parse(status.currentState));
    }

    @Override public Availability availability(Object server, Capability capability) {
        if (!owns(server)) return Availability.missing("Shared Server Is Unavailable");
        return availability(server, capability.action());
    }

    @Override public Availability availability(ServerModels.ClientServerView server, Capability capability) { return availability((Object) server, capability); }
    @Override public Availability availability(ServerModels.ClientServerView server, String action) { return availability((Object) server, action); }

    public Availability availability(Object server, String action) {
        if (!owns(server)) return Availability.missing("Shared Server Is Unavailable");
        if ("resources.read".equals(action) && !target.executionRouteAvailable("resources")) return Availability.missing("This Session Does Not Provide Server Metrics");
        if ("health.read".equals(action) && !target.executionRouteAvailable("health")) return Availability.missing("This Session Does Not Provide Server Health");
        String semantic = switch (action) {
            case "settings.read" -> action(MinecraftPropertySettings.READ).available() ? MinecraftPropertySettings.READ : action;
            case "settings.save" -> action(MinecraftPropertySettings.SAVE).available() ? MinecraftPropertySettings.SAVE : action;
            case "resync.connect" -> "resync.open";
            case "resources.read", "health.read" -> "server.state";
            case "files.list" -> "file.list";
            case "files.read" -> "file.read";
            case "files.write" -> "file.write";
            case "console.command" -> "terminal.sendCommand";
            case "console.terminal" -> "terminal.view";
            default -> action;
        };
        if ("server.lifecycle".equals(semantic)) {
            for (String power : List.of("server.start", "server.stop", "server.restart", "server.kill")) if (action(power).available()) return Availability.supported();
        }
        CapabilityDescriptor value = action(semantic);
        return value.available() ? Availability.supported() : Availability.missing(value.detail());
    }

    @Override public Async<List<ServerModels.PteroFileObjectAttributes>> listFiles(ServerModels.ClientServerView server, String directory) {
        if (!owns(server)) return unavailable();
        return target.files().ls(RemotePath.of(directory)).thenApply(entries -> entries.stream().map(entry -> {
            ServerModels.PteroFileObjectAttributes value = new ServerModels.PteroFileObjectAttributes();
            value.name = entry.path().fileName();
            value.isFile = !entry.isDirectory();
            try { value.size = Long.parseLong(entry.size()); } catch (NumberFormatException ignored) { value.size = null; }
            value.modifiedAt = entry.created();
            return value;
        }).toList());
    }

    @Override public Async<String> readFile(ServerModels.ClientServerView server, String path) { return owns(server) ? target.files().read(RemotePath.of(path)) : unavailable(); }
    @Override public Async<Void> writeFile(ServerModels.ClientServerView server, String path, String content) { return owns(server) ? target.files().write(RemotePath.of(path), content) : unavailable(); }
    @Override public Async<Void> deleteFiles(ServerModels.ClientServerView server, String root, List<String> files) {
        if (!owns(server)) return unavailable();
        try { return target.files().delete(files.stream().map(path -> resolve(root, path)).toList()); }
        catch (Throwable failure) { return Async.failed(failure); }
    }
    @Override public Async<Void> renameFiles(ServerModels.ClientServerView server, String root, List<ServerModels.PteroFileRenameItem> files) {
        if (!owns(server) || files == null || files.isEmpty() || files.size() > 256) return unavailable();
        Async<Void> result = Async.completed(null);
        for (ServerModels.PteroFileRenameItem file : files) result = result.thenCompose(ignored -> target.files().rename(resolve(root, file.from), resolve(root, file.to)));
        return result;
    }
    @Override public Async<Void> createFolder(ServerModels.ClientServerView server, String root, String name) {
        if (!owns(server)) return unavailable();
        try { return target.files().createDirectory(resolve(root, name)); }
        catch (Throwable failure) { return Async.failed(failure); }
    }
    private static RemotePath resolve(String root, String child) {
        RemotePath path = RemotePath.of(child);
        return path.isAbsolute() ? path : RemotePath.of(root).resolve(path);
    }

    @Override public Async<Void> sendCommand(ServerModels.ClientServerView server, String command) { return owns(server) ? target.terminal().sendCommand(command) : unavailable(); }
    @Override public Async<Void> setPower(ServerModels.ClientServerView server, String signal) {
        if (!owns(server) || !List.of("start", "stop", "restart", "kill").contains(signal)) return unavailable();
        return target.request("server." + signal, "/", new JsonObject()).thenApply(ignored -> null);
    }

    @Override public int playerTimeoutMillis(Object server) { return 30000; }

    @Override public Async<PlayerSnapshot> playerSnapshot(Object server) {
        if (!owns(server)) return unavailable();
        Async<PlayerSnapshot> read = target.controllerAvailable() ? target.controller().ready().thenCompose(workspace ->
                CollaborationControllerSession.supports(workspace, "players") ? target.players().snapshot(UUID.randomUUID().toString())
                        : playerPage("", null, new JsonArray(), new LinkedHashSet<>())) : playerPage("", null, new JsonArray(), new LinkedHashSet<>());
        return read.thenApply(snapshot -> {
            if (snapshot.actions().isEmpty() || action("players.action").available()) return snapshot;
            return new PlayerSnapshot(snapshot.owner(), snapshot.epoch(), snapshot.generation(), snapshot.revision(), snapshot.capturedAt(),
                    snapshot.freshUntil(), snapshot.availability(), snapshot.complete(), snapshot.players(), snapshot.coverage(), Set.of(), snapshot.targetPolicy());
        });
    }

    @Override public PlayerRosterObservation observePlayerRoster(Object server, Runnable changed, Consumer<Throwable> failure) {
        return owns(server) && action("players.list").available() ? target.observePlayerRoster(changed, failure) : null;
    }

    @Override public Async<ServerModels.ServerStats> stats(ServerModels.ClientServerView server) {
        if (!owns(server) || !target.controllerAvailable() || !action("server.state").available()) {
            return Async.failed(new UnsupportedOperationException("Server Metrics Are Unavailable"));
        }
        return target.readyExecutionCatalogue().thenCompose(ignored -> target.executionRouteAvailable("resources")
                ? target.controllerTransport().read("server-execution", "resources", new JsonObject(), ServerExecutionRequests.Resources.class)
                : Async.<ServerExecutionRequests.Resources>failed(new UnsupportedOperationException("Server Metrics Are Unavailable"))).thenApply(value -> {
            ServerModels.ServerResources resources = new ServerModels.ServerResources();
            resources.memoryBytes = Long.parseLong(value.memoryBytes());
            resources.cpuAbsolute = value.cpuPercent();
            resources.diskBytes = Long.parseLong(value.diskBytes());
            resources.networkRxBytes = Long.parseLong(value.networkRxBytes());
            resources.networkTxBytes = Long.parseLong(value.networkTxBytes());
            resources.uptime = Long.parseLong(value.uptimeMillis());
            resources.limits = new ServerModels.Limits();
            resources.limits.memory = (int) Math.min(Integer.MAX_VALUE, Long.parseLong(value.memoryLimitBytes()) / (1024 * 1024));
            ServerModels.ServerStats stats = new ServerModels.ServerStats();
            stats.currentState = target.state().name();
            stats.resources = resources;
            return stats;
        });
    }

    @Override public boolean residentPlayers(Object server) {
        return owns(server) && target.controllerAvailable() && action("players.policies").available();
    }
    @Override public boolean playerIpPoliciesAvailable(Object server) { return owns(server) && action("players.ip-policies").available(); }
    @Override public Async<PlayerPolicies.Snapshot> playerPolicies(Object server, PlayerPolicies.Query query) {
        if (!owns(server) || !action("players.policies").available()) {
            PlayerSnapshot.Stamp stamp = query.expected();
            if (stamp == null) stamp = PlayerSnapshot.unavailable(target.id(), "").stamp();
            return Async.completed(PlayerPolicies.Snapshot.unavailable(stamp, "Player Policies Are Unavailable"));
        }
        return target.controller().ready().thenCompose(ignored -> target.players().policies(UUID.randomUUID().toString(), query));
    }
    @Override public Async<PlayerPolicies.IpSnapshot> playerIpPolicies(Object server, PlayerPolicies.Query query) {
        if (!playerIpPoliciesAvailable(server)) return unavailable();
        return target.controller().ready().thenCompose(ignored -> target.players().ipPolicies(UUID.randomUUID().toString(), query));
    }

    @Override public Availability playerFilesAvailability(Object server) { return owns(server) ? availability(server, "players.file-action") : Availability.missing("Shared Server Is Unavailable"); }
    @Override public Async<PlayerCustomActions.Catalog> playerCustomActions(Object server) {
        if (!owns(server) || !action("players.custom-actions").available()) return ServerUiCapabilityProvider.super.playerCustomActions(server);
        return target.controller().ready().thenCompose(ignored -> target.players().customActions(UUID.randomUUID().toString()));
    }
    @Override public Async<PlayerActionResult> playerCustomCommand(Object server, PlayerCustomActions.Execute request) {
        if (!owns(server) || !action("players.custom-action").available()) return ServerUiCapabilityProvider.super.playerCustomCommand(server, request);
        return target.controller().ready().thenCompose(ignored -> target.players().customAction(request));
    }
    @Override public Async<PlayerActionResult> playerStoppedCommand(Object server, PlayerCommand command) {
        if (!owns(server)) return unavailable();
        String semantic = command.payload().action() == PlayerCommand.Action.BAN_IP || command.payload().action() == PlayerCommand.Action.UNBAN_IP ? "players.ip-file-action" : "players.file-action";
        if (!action(semantic).available()) return unavailable();
        return target.controller().ready().thenCompose(ignored -> target.players().fileAction(command));
    }

    @Override public Async<PlayerRead.Result> playerRead(Object server, PlayerRead.Request request) {
        if (!owns(server) || !action("players.read").available()) return Async.completed(PlayerRead.Result.unavailable(request, PlayerRead.Reason.DATA_UNAVAILABLE));
        return target.controller().ready().thenCompose(ignored -> target.players().read(UUID.randomUUID().toString(), request));
    }

    @Override public Async<PlayerHistory> playerHistory(Object server, PlayerHistory.Query query) {
        if (!owns(server) || !action("players.history").available()) return ServerUiCapabilityProvider.super.playerHistory(server, query);
        return target.controller().ready().thenCompose(ignored -> target.players().history(UUID.randomUUID().toString(), query));
    }

    private Async<Boolean> savedBatch(Object server, String route) {
        if (!owns(server) || !target.controllerAvailable() || !action("players.details-saved").available()) return Async.completed(false);
        return target.controller().ready().thenCompose(ignored -> target.controllerTransport().readyCatalogue())
                .thenApply(ignored -> target.controllerTransport().supportsRoute("players", route));
    }

    @Override public Async<PlayerEquipment.Snapshot> playerEquipment(Object server, PlayerEquipment.Query query) {
        return savedBatch(server, PlayerEquipment.ROUTE).thenCompose(available -> available
                ? target.players().equipment(UUID.randomUUID().toString(), query) : Async.completed(null));
    }

    @Override public int playerStatisticsBatchSize() { return 64; }

    @Override public Async<PlayerStatistics.Snapshot> playerStatistics(Object server, PlayerStatistics.Query query) {
        return savedBatch(server, PlayerStatistics.ROUTE).thenCompose(available -> available
                ? target.players().statistics(UUID.randomUUID().toString(), query) : Async.completed(null));
    }

    @Override public Async<PlayerDetails.Result> playerDetails(Object server, PlayerDetails.Request request) {
        String semantic = request.mode() == PlayerDetails.Mode.LIVE ? "players.details-live" : "players.details-saved";
        if (!owns(server) || !action(semantic).available()) {
            PlayerSnapshot.Stamp stamp = request.expected();
            if (stamp == null) stamp = PlayerSnapshot.unavailable(target.id(), "").stamp();
            return Async.completed(PlayerDetails.Result.unavailable(request, stamp, PlayerRead.Reason.DATA_UNAVAILABLE));
        }
        return target.controller().ready().thenCompose(ignored -> target.players().details(UUID.randomUUID().toString(), request));
    }

    @Override public Async<PlayerActionResult> playerCommand(Object server, PlayerCommand command) {
        boolean stopped = target.state() == ServerScreenHost.ServerState.STOPPED;
        String semantic = stopped ? "players.file-action" : "players.action";
        if (!owns(server) || !action(semantic).available()) return Async.completed(PlayerActionResult.unavailable(command.operationId(), action(semantic).detail()));
        return target.controller().ready().thenCompose(ignored -> stopped
                ? target.players().fileAction(command) : target.players().action(command));
    }

    private Async<PlayerSnapshot> playerPage(String cursor, JsonObject header, JsonArray rows, Set<String> seen) {
        JsonObject arguments = new JsonObject();
        if (!cursor.isEmpty()) arguments.addProperty("cursor", cursor);
        return target.request("players.list", "/", arguments).thenCompose(page -> {
            JsonElement entries = page.remove("players");
            String next = CollaborationWire.string(page, "cursor");
            page.remove("cursor");
            if (entries == null || !entries.isJsonArray() || entries.getAsJsonArray().size() > 64
                    || next.length() > 128 || header != null && !header.equals(page)) {
                throw new IllegalArgumentException("Shared Player List Changed Or Is Invalid");
            }
            for (JsonElement entry : entries.getAsJsonArray()) rows.add(entry);
            if (rows.size() > 10000) throw new IllegalArgumentException("Shared Player List Is Too Large");
            if (!next.isEmpty()) {
                if (entries.getAsJsonArray().isEmpty() || !seen.add(next)) throw new IllegalArgumentException("Shared Player Cursor Is Invalid");
                return playerPage(next, page, rows, seen);
            }
            page.add("players", rows);
            return Async.completed(PlayerWire.snapshot(page));
        });
    }

    @Override public Async<List<RemotelyServerApi.Player>> players(ServerModels.ClientServerView server) {
        return playerSnapshot(server).thenApply(snapshot -> snapshot.players().stream().map(player -> new RemotelyServerApi.Player(
                player.uuid(), player.name(), player.presence() == PlayerSnapshot.Presence.ONLINE, Boolean.TRUE.equals(player.operator()),
                player.ping() == null ? -1 : player.ping(), "")).toList());
    }

    @Override public Async<ServerModels.ServerStatus> status(ServerModels.ClientServerView server) {
        if (!owns(server)) return unavailable();
        long now = System.currentTimeMillis();
        Async<ServerModels.ServerStatus> read;
        synchronized (this) {
            long resident = Presentation.active() ? STATUS_RESIDENT_MS : STATUS_HIDDEN_MS;
            boolean expired = statusRead != null && statusRead.isDone() && (statusRead.failure() != null || now - statusReadAt >= resident);
            boolean stuck = statusRead != null && !statusRead.isDone() && now - statusReadAt >= STATUS_STUCK_MS;
            if (statusRead == null || expired || stuck) {
                statusReadAt = now;
                statusRead = target.request("server.state", "/", new JsonObject()).thenApply(value -> {
                    ServerModels.ServerStatus status = new ServerModels.ServerStatus();
                    status.currentState = value.get("state").getAsString();
                    status.installing = value.has("installing") && value.get("installing").getAsBoolean();
                    observeStatus(server, status);
                    return status;
                });
            }
            read = statusRead;
        }
        Async<ServerModels.ServerStatus> result = Async.pending();
        read.whenComplete((value, failure) -> {
            if (failure != null) { result.fail(failure); return; }
            ServerModels.ServerStatus status = new ServerModels.ServerStatus();
            status.currentState = value.currentState;
            status.installing = value.installing;
            result.complete(status);
        });
        return result;
    }

    private boolean owns(Object server) { return server == target || server == target.view(); }
    private static <T> Async<T> unavailable() { return Async.failed(new UnsupportedOperationException("Shared Server Capability Is Unavailable")); }
}
