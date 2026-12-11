package redxax.oxy.remotely.ui.widgets.management;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import restudio.rebase.backend.player.PlayerSnapshot;
import restudio.rebase.backend.player.PlayerHistory;
import restudio.rebase.backend.player.PlayerCommand;
import restudio.rebase.backend.player.PlayerActionResult;
import restudio.rebase.backend.player.PlayerPolicies;
import restudio.rebase.platform.jvm.JvmTaskScheduler;
import restudio.rescreen.platform.TaskScheduler;
import redxax.oxy.remotely.util.TaskSchedulers;
import redxax.oxy.remotely.RemotelyServerApi;
import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
import redxax.oxy.remotely.data.player.management.PlayerOperation;
import redxax.oxy.remotely.ui.server.ServerUiCapabilityProvider;
import restudio.rescreen.platform.Async;
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.rescreen.ui.core.ScreenManager;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.Set;
import java.util.Locale;
import java.util.LinkedHashMap;
import java.util.Map;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import com.google.gson.JsonParser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlayerManagerControllerCapabilityTest {
    private Async.Snapshot previousAsync;
    private TaskScheduler previousScheduler;
    private JvmTaskScheduler scheduler;

    @BeforeEach
    void prepare() {
        previousAsync = Async.snapshot();
        Async.installExecutor(Runnable::run, ignored -> { });
        previousScheduler = TaskSchedulers.current();
        scheduler = new JvmTaskScheduler();
        TaskSchedulers.configure(new TaskScheduler() {
            @Override public void execute(Runnable task) { task.run(); }
            @Override public ScheduledTask schedule(Runnable task, Duration delay) { return scheduler.schedule(task, delay); }
            @Override public ScheduledTask scheduleAtFixedRate(Runnable task, Duration initialDelay, Duration period) {
                return scheduler.scheduleAtFixedRate(task, initialDelay, period);
            }
        });
    }

    @AfterEach
    void restore() {
        Async.restore(previousAsync);
        TaskSchedulers.configure(previousScheduler);
        scheduler.close();
    }

    @Test
    void loadsWhenPlayerCapabilityBecomesReady() {
        ServerModels.ClientServerView server = server("capability-ready");
        MutablePlayerCapabilities capabilities = new MutablePlayerCapabilities();
        PlayerManagerController controller = PlayerManagerController.getOrCreate(server, capabilities);

        controller.addPlayerListener(players -> { });
        controller.setUiBindings(null, null);
        await(() -> !ScreenManager.getInstance().hasPendingTasks());

        assertEquals(PlayerManagerController.LoadState.LOADING, controller.getLoadState());
        assertEquals(0, capabilities.requests);
        var management = controller.getPlayerManagementService();

        capabilities.supported = true;
        ScreenManager screenManager = ScreenManager.getInstance();
        var runtime = screenManager.runtime();
        screenManager.restoreRuntimeReference(screenManager);
        try {
            capabilities.notifyListeners();
            await(() -> controller.getLoadState() == PlayerManagerController.LoadState.LOADED);
        } finally {
            screenManager.restoreRuntimeReference(runtime);
        }

        assertEquals(1, capabilities.requests);
        assertEquals(PlayerManagerController.LoadState.LOADED, controller.getLoadState());
        assertSame(management, controller.getPlayerManagementService());
    }

    @Test
    void exposesPlayerLoadFailure() {
        ServerModels.ClientServerView server = server("capability-failure");
        MutablePlayerCapabilities capabilities = new MutablePlayerCapabilities();
        capabilities.supported = true;
        capabilities.failure = new IllegalStateException("Player Snapshot Timed Out");
        PlayerManagerController controller = PlayerManagerController.getOrCreate(server, capabilities);

        controller.addPlayerListener(players -> { });
        controller.setUiBindings(null, null);
        await(() -> controller.getLoadState() == PlayerManagerController.LoadState.FAILED);

        assertEquals(PlayerManagerController.LoadState.FAILED, controller.getLoadState());
        assertEquals("Player Snapshot Timed Out", controller.getLoadFailure());
    }

    @Test
    void loadsSavedPlayersWithoutLivePresenceOrAddresses() {
        UUID playerId = UUID.randomUUID();
        PlayerSnapshot stopped = new PlayerSnapshot("test", "", "0", "0", 0, 0,
                new PlayerSnapshot.Availability(PlayerSnapshot.Status.STALE, "Player Presence Is Unavailable"),
                false, List.of(), PlayerHistory.Coverage.unknown(), Set.of());
        Async<PlayerPolicies.Snapshot> saved = Async.pending();
        MutablePlayerCapabilities capabilities = new MutablePlayerCapabilities() {
            @Override public boolean residentPlayers(Object server) { return true; }
            @Override public Async<PlayerSnapshot> playerSnapshot(Object server) { return Async.completed(stopped); }
            @Override public Async<PlayerPolicies.Snapshot> playerPolicies(Object server, PlayerPolicies.Query query) { return saved; }
            @Override public boolean playerIpPoliciesAvailable(Object server) { return true; }
            @Override public Async<PlayerPolicies.IpSnapshot> playerIpPolicies(Object server, PlayerPolicies.Query query) {
                PlayerPolicies.IpBan ban = new PlayerPolicies.IpBan("192.0.2.1", new PlayerPolicies.Ban("", "", "", ""));
                PlayerPolicies.Address address = new PlayerPolicies.Address(playerId, "Saved_Player", "192.0.2.1", 0);
                return Async.completed(new PlayerPolicies.IpSnapshot(stopped.stamp(), "ip:unavailable", 0,
                        List.of(ban), List.of(address), "", "Live Player Addresses Are Unavailable"));
            }
        };
        capabilities.supported = true;
        PlayerManagerController controller = PlayerManagerController.getOrCreate(server("saved-roster"), capabilities);
        List<PlayerManagerController.PlayerListSnapshot> snapshots = new ArrayList<>();
        Consumer<PlayerManagerController.PlayerListSnapshot> listener = snapshots::add;
        controller.addPlayerListener(listener);
        try {
            await(() -> !ScreenManager.getInstance().hasPendingTasks());
            assertEquals(PlayerManagerController.LoadState.LOADING, controller.getLoadState());

            saved.complete(new PlayerPolicies.Snapshot(stopped.stamp(), "saved", 0, false,
                    List.of(new PlayerPolicies.Entry(playerId, "Saved_Player", true, false, null)), "", ""));
            await(() -> controller.getLoadState() == PlayerManagerController.LoadState.LOADED
                    && !snapshots.isEmpty() && !snapshots.getLast().players().isEmpty());

            PlayerManagerController.PlayerListSnapshot roster = snapshots.getLast();
            assertEquals(List.of(playerId), roster.players().stream().map(UnifiedPlayer::getUuid).toList());
            assertFalse(roster.presenceKnown());
            assertEquals(PlayerSnapshot.Presence.UNKNOWN, roster.players().getFirst().presence());
            assertNull(roster.players().getFirst().getIp().getValue());
            assertFalse(controller.canExecutePlayerAction("kick"));
        } finally {
            controller.removePlayerListener(listener);
        }
    }

    private static ServerModels.ClientServerView server(String id) {
        ServerModels.ClientServerView server = new ServerModels.ClientServerView();
        server.identifier = id;
        server.name = id;
        return server;
    }

    @Test
    void readsWhitelistMembershipAndRejectsActionsAfterPropertiesSwitchOff() {
        MutablePlayerCapabilities capabilities = new MutablePlayerCapabilities();
        capabilities.supported = true;
        capabilities.properties = "white-list=true\n";
        UnifiedPlayer player = new UnifiedPlayer(UUID.fromString("123e4567-e89b-12d3-a456-426614174000"), "Player_1");
        capabilities.whitelist = "[{\"uuid\":\"" + player.getUuid() + "\",\"name\":\"Player_1\"}]";
        PlayerManagerController controller = PlayerManagerController.getOrCreate(server("whitelist-gate"), capabilities);
        controller.addPlayerListener(players -> { });
        controller.setUiBindings(null, null);
        await(() -> controller.isWhitelistEnabled() && controller.isWhitelisted(player));
        assertTrue(controller.isWhitelistEnabled());
        assertTrue(controller.isWhitelisted(player));
        assertTrue(controller.canExecutePlayerAction("unwhitelist"));

        capabilities.properties = "white-list=false\n";
        controller.setWhitelisted(player, false);
        await(() -> !controller.isWhitelistEnabled());
        await(() -> !ScreenManager.getInstance().hasPendingTasks());
        assertFalse(controller.isWhitelistEnabled());
        assertFalse(controller.canExecutePlayerAction("whitelist"));
        assertTrue(capabilities.actions.isEmpty());

        capabilities.properties = "white-list=true\n";
        capabilities.whitelist = "[]";
        complete(controller.refreshWhitelist());
        assertFalse(controller.isWhitelisted(player));
        controller.setWhitelisted(List.of(player, new UnifiedPlayer(UUID.randomUUID(), "Player_2")), true);
        await(() -> capabilities.actions.size() >= 2 && controller.isWhitelisted(player));
        await(() -> !ScreenManager.getInstance().hasPendingTasks());
        assertEquals(List.of("whitelist", "whitelist"), capabilities.actions);

        capabilities.stopped = true;
        capabilities.files.put("ops.json", "[{\"uuid\":\"123e4567-e89b-12d3-a456-426614174001\",\"name\":\"Owner\",\"level\":2,\"custom\":true}]");
        controller.fullRefresh();
        ScreenManager.getInstance().processTasks();
        assertTrue(controller.canExecutePlayerAction("op"));
        assertFalse(controller.canExecutePlayerAction("kick"));
        assertTrue(complete(controller.submitPlayerOperation(player, PlayerOperation.Type.OP, "", false)).success());
        var operators = JsonParser.parseString(capabilities.files.get("ops.json")).getAsJsonArray();
        assertEquals(2, operators.size());
        assertTrue(operators.get(0).getAsJsonObject().get("custom").getAsBoolean());
        assertEquals(4, operators.get(1).getAsJsonObject().get("level").getAsInt());
        assertTrue(complete(controller.submitPlayerOperation(player, PlayerOperation.Type.BAN, "Offline Ban", false)).success());
        assertEquals("Offline Ban", JsonParser.parseString(capabilities.files.get("banned-players.json")).getAsJsonArray().get(0).getAsJsonObject().get("reason").getAsString());
        assertTrue(complete(controller.submitPlayerOperation(player, PlayerOperation.Type.UNBAN, "", false)).success());
        assertEquals("[]", capabilities.files.get("banned-players.json"));
        assertTrue(complete(controller.submitPlayerOperation(player, PlayerOperation.Type.UNWHITELIST, "", false)).success());
        assertFalse(controller.isWhitelisted(player));
        assertEquals(List.of("whitelist", "whitelist"), capabilities.actions);
    }

    private static <T> T complete(Async<T> result) {
        await(result::isDone);
        return result.join();
    }

    private static void await(BooleanSupplier ready) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!ready.getAsBoolean() && System.nanoTime() < deadline) {
            ScreenManager.getInstance().processTasks();
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        assertTrue(ready.getAsBoolean(), "Player capability work did not settle");
    }

    private static class MutablePlayerCapabilities implements ServerUiCapabilityProvider {
        private final List<String> namespace = List.of("player-capability-test", UUID.randomUUID().toString());
        private final List<Runnable> listeners = new ArrayList<>();
        private boolean supported;
        private RuntimeException failure;
        private int requests;
        private String properties = "white-list=false\n";
        private String whitelist = "[]";
        private final List<String> actions = new ArrayList<>();
        private final Map<String, String> files = new LinkedHashMap<>();
        private boolean stopped;

        @Override public ObservationKey observationKey(Object server) {
            return new ObservationKey(namespace, ((ServerModels.ClientServerView) server).identifier);
        }

        @Override public boolean serverRunning(Object server) { return !stopped; }
        @Override public boolean serverStopped(Object server) { return stopped; }
        @Override public Availability playerFilesAvailability(Object server) { return Availability.supported(); }

        @Override
        public Async<ServerModels.ServerStatus> status(ServerModels.ClientServerView server) {
            ServerModels.ServerStatus status = new ServerModels.ServerStatus();
            status.currentState = stopped ? "offline" : "running";
            return Async.completed(status);
        }

        @Override
        public Async<List<ServerModels.PteroFileObjectAttributes>> listFiles(ServerModels.ClientServerView server, String directory) {
            List<String> names = new ArrayList<>(files.keySet());
            names.add("whitelist.json");
            return Async.completed(names.stream().map(name -> {
                ServerModels.PteroFileObjectAttributes file = new ServerModels.PteroFileObjectAttributes();
                file.name = name;
                file.isFile = true;
                return file;
            }).toList());
        }

        @Override
        public Async<Void> writeFile(ServerModels.ClientServerView server, String path, String content) {
            if ("whitelist.json".equals(path)) whitelist = content;
            else files.put(path, content);
            return Async.completed(null);
        }

        @Override
        public Async<String> readFile(ServerModels.ClientServerView server, String path) {
            return Async.completed("server.properties".equals(path) ? properties : "whitelist.json".equals(path) ? whitelist : files.get(path));
        }

        @Override
        public Async<Void> playerAction(ServerModels.ClientServerView server, RemotelyServerApi.PlayerAction action) {
            actions.add(action.action());
            if ("whitelist".equals(action.action())) {
                String entry = "{\"uuid\":\"" + action.playerId() + "\",\"name\":\"" + action.playerName() + "\"}";
                whitelist = "[]".equals(whitelist) ? "[" + entry + "]" : whitelist.substring(0, whitelist.length() - 1) + "," + entry + "]";
            }
            return Async.completed(null);
        }

        @Override
        public Availability availability(ServerModels.ClientServerView server, Capability capability) {
            return supported ? Availability.supported() : Availability.missing("Server Capabilities Are Loading");
        }

        @Override
        public Async<PlayerSnapshot> playerSnapshot(Object server) {
            if (!supported) return Async.pending();
            requests++;
            if (failure != null) return Async.failed(failure);
            long now = System.currentTimeMillis();
            return Async.completed(new PlayerSnapshot("test", "session", "1", "1", now, now + 60000,
                new PlayerSnapshot.Availability(PlayerSnapshot.Status.AVAILABLE, ""), true, List.of(),
                PlayerHistory.Coverage.unknown(), Set.of(PlayerCommand.Action.values())));
        }

        @Override
        public Async<PlayerActionResult> playerCommand(Object server, PlayerCommand command) {
            PlayerCommand.Moderation payload = (PlayerCommand.Moderation) command.payload();
            return playerAction((ServerModels.ClientServerView) server, new RemotelyServerApi.PlayerAction(
                payload.action().name().toLowerCase(Locale.ROOT), command.playerId(), payload.name(), payload.reason(), false))
                .thenApply(ignored -> new PlayerActionResult(command.operationId(), PlayerActionResult.Outcome.CONFIRMED, "", command.expected()));
        }

        @Override
        public Async<List<RemotelyServerApi.Player>> players(ServerModels.ClientServerView server) {
            requests++;
            return failure == null ? Async.completed(List.of()) : Async.failed(failure);
        }

        @Override
        public void addCapabilityListener(Runnable listener) {
            listeners.add(listener);
        }

        @Override
        public void removeCapabilityListener(Runnable listener) {
            listeners.remove(listener);
        }

        private void notifyListeners() {
            List.copyOf(listeners).forEach(Runnable::run);
        }
    }
}
