package redxax.oxy.remotely.servercontroller;

import restudio.rebase.backend.CapabilityDescriptor;
import restudio.rebase.backend.ExecutionAdmission;
import restudio.rebase.backend.player.PlayerActionResult;
import restudio.rebase.backend.player.PlayerCommand;
import restudio.rebase.backend.player.PlayerHistory;
import restudio.rebase.backend.player.PlayerSnapshot;
import restudio.rebase.backend.player.PlayerSnapshot.Player;
import restudio.rebase.backend.player.PlayerSnapshot.Presence;
import restudio.rebase.backend.player.PlayerSnapshot.Status;
import restudio.rebase.backend.player.PlayerSnapshot.TargetPolicy;
import restudio.rebase.collaboration.CapabilityCollaborationExecution;
import restudio.rebase.collaboration.CapabilityCollaborationExecution.ControlAccess;
import restudio.rebase.collaboration.CapabilityCollaborationExecution.State;
import restudio.rebase.minecraft.PlayerRead;
import restudio.rebase.process.ManagedControllerAuthority;
import restudio.rebase.backend.feature.ExecutionControl;
import restudio.rebase.process.ManagedPlayerHistory;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.Clock;
import restudio.rescreen.platform.TaskScheduler;

import java.time.Duration;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;

final class MinecraftExecution implements CapabilityCollaborationExecution.Source, ControlAccess, AutoCloseable {
    static final String PANEL = "The Hosting Panel Manages Starting Minecraft";
    private static final Set<String> ACTIONS = Set.of("terminal.sendCommand", "server.state", "server.stop", "players.list");
    private static final int MAX_PLAYERS = 10000;
    private static final int MAX_CONSOLE_LINES = 64;
    private static final int REPLAY_LINES = 48;
    private static final int REPLAY_CHARS = 16 * 1024;
    private static final int MAX_CONSOLE_LINE = 8192;
    private static final Pattern PLAYER_NAME = Pattern.compile("[A-Za-z0-9_]{1,16}");
    private final MinecraftHost host;
    private final Clock clock;
    private final TaskScheduler scheduler;
    private final BooleanSupplier active;
    private final String owner;
    private final String epoch = UUID.randomUUID().toString();
    private final Set<Consumer<PlayerSnapshot>> roster = new LinkedHashSet<>();
    private final Set<ConsoleListener> console = new LinkedHashSet<>();
    private final Set<Async<?>> queued = new LinkedHashSet<>();
    private final ArrayDeque<ConsoleLine> output = new ArrayDeque<>();
    private volatile PlayerSnapshot last;
    private volatile Set<PlayerCommand.Action> playerActions = Set.of();
    private volatile ManagedPlayerHistory.Embedded history;
    private TaskScheduler.ScheduledTask rosterPoll;
    private AutoCloseable consoleTap;
    private boolean sampling;
    private boolean delivering;
    private int consoleChars;
    private long consoleSequence;
    private volatile boolean closed;

    private static final class ConsoleListener {
        final Consumer<String> output;
        final Consumer<Throwable> failure;
        long after;
        volatile boolean active = true;

        ConsoleListener(Consumer<String> output, Consumer<Throwable> failure, long after) {
            this.output = output;
            this.failure = failure;
            this.after = after;
        }
    }
    private record ConsoleLine(long sequence, String text) { }

    MinecraftExecution(MinecraftHost host, Clock clock, TaskScheduler scheduler, BooleanSupplier active, String owner) {
        this.host = host;
        this.clock = clock;
        this.scheduler = scheduler;
        this.active = active;
        this.owner = owner;
    }

    @Override public CapabilityDescriptor availability(String action) {
        return ACTIONS.contains(action) ? CapabilityDescriptor.supported(action)
                : CapabilityDescriptor.unavailable(action, PANEL);
    }

    @Override public Async<PlayerSnapshot> players(ExecutionAdmission admission) {
        PlayerSnapshot resident = last;
        if (resident != null && resident.fresh(clock.millis()) && clock.millis() - resident.capturedAt() < 1000) {
            try { current(); if (admission != null) admission.check(); return Async.completed(resident); }
            catch (RuntimeException failure) { return Async.failed(failure); }
        }
        return readRoster(admission);
    }

    @Override public Async<State> state(ExecutionAdmission admission) {
        return onServer(admission, () -> new State("RUNNING", false));
    }

    @Override public boolean observesPlayerRoster() { return true; }

    @Override public synchronized AutoCloseable observePlayerRoster(Consumer<PlayerSnapshot> listener) {
        current();
        roster.add(listener);
        if (rosterPoll == null) rosterPoll = scheduler.scheduleAtFixedRate(this::sample, Duration.ZERO, Duration.ofSeconds(1));
        return () -> {
            synchronized (this) {
                roster.remove(listener);
                if (roster.isEmpty() && rosterPoll != null) { rosterPoll.cancel(); rosterPoll = null; }
            }
        };
    }

    private void sample() {
        synchronized (this) {
            if (closed || sampling || roster.isEmpty()) return;
            sampling = true;
        }
        readRoster(null).whenComplete((snapshot, failure) -> {
            List<Consumer<PlayerSnapshot>> listeners;
            synchronized (this) { sampling = false; listeners = List.copyOf(roster); }
            if (failure == null && !closed) for (Consumer<PlayerSnapshot> listener : listeners) {
                try { listener.accept(snapshot); }
                catch (RuntimeException ignored) { }
            }
        });
    }

    private Async<PlayerSnapshot> readRoster(ExecutionAdmission admission) {
        return onServer(admission, this::samplePlayers);
    }

    void enablePlayerActions() {
        playerActions = PlayerCommand.liveActions();
        last = null;
    }

    synchronized void enableHistory(Path root, Path state, Executor worker) {
        if (history != null) return;
        console();
        var capture = new ManagedPlayerHistory.Embedded(state, root, worker, owner, epoch);
        history = capture;
        observePlayerRoster(capture::roster);
    }

    PlayerHistory history(PlayerHistory.Query query) {
        ManagedPlayerHistory.Embedded captured = history;
        PlayerSnapshot.Stamp stamp = latestPlayers().stamp();
        return captured == null ? PlayerHistory.unavailable(stamp.owner(), "Player History Is Unavailable") : captured.read(query, stamp);
    }

    PlayerSnapshot latestPlayers() {
        PlayerSnapshot resident = last;
        if (resident == null) throw new IllegalStateException("Refresh Players Before Using Player Management");
        return resident;
    }

    private PlayerSnapshot samplePlayers() {
        long now = clock.millis();
        List<MinecraftHost.Player> online = host.players();
        List<Player> values = new ArrayList<>(Math.min(online.size(), MAX_PLAYERS));
        Set<UUID> identities = new LinkedHashSet<>();
        boolean complete = online.size() <= MAX_PLAYERS;
        for (MinecraftHost.Player player : online) {
            if (values.size() == MAX_PLAYERS) break;
            if (!identities.add(player.id())) continue;
            String name = PLAYER_NAME.matcher(player.name()).matches() ? player.name() : "";
            values.add(new Player(player.id(), name, Presence.ONLINE, null, null, null, null, null));
        }
        values.sort(Comparator.comparing(Player::uuid));
        PlayerSnapshot previous = last;
        long revision = previous == null ? 1 : Long.parseLong(previous.revision());
        if (previous != null && (!previous.players().equals(values) || previous.complete() != complete)) revision++;
        PlayerSnapshot fresh = new PlayerSnapshot(owner, epoch, "1", Long.toString(revision), now, now + 5000,
                new PlayerSnapshot.Availability(Status.AVAILABLE, ""), complete, values, null, playerActions, TargetPolicy.ONLINE_UUID);
        last = fresh;
        return fresh;
    }

    Async<PlayerRead.Result> read(PlayerRead.Request request, ManagedControllerAuthority authority) {
        return onServer(null, () -> {
            check(authority);
            PlayerSnapshot snapshot = latestPlayers();
            PlayerRead.Reason reason = PlayerRead.fence(request.expected(), snapshot.stamp());
            if (reason != PlayerRead.Reason.NONE) return PlayerRead.Result.unavailable(request, reason);
            if (snapshot.players().stream().noneMatch(player -> player.uuid().equals(request.playerId()) && player.name().equals(request.name()))) {
                return PlayerRead.Result.unavailable(request, PlayerRead.Reason.PLAYER_CHANGED);
            }
            String data = host.playerData(request.playerId(), request.name());
            if (data == null || data.isBlank() || data.length() > 262144) return PlayerRead.Result.unavailable(request, PlayerRead.Reason.DATA_UNAVAILABLE);
            check(authority);
            return new PlayerRead.Result(request.playerId(), request.name(), snapshot.epoch(), snapshot.generation(), clock.millis(), data, Map.of(), "");
        });
    }

    Async<PlayerActionResult> playerAction(PlayerCommand command, boolean savedAction, Runnable finalFence, ManagedControllerAuthority authority) {
        return onServer(null, () -> {
            check(authority);
            PlayerSnapshot snapshot = samplePlayers();
            String input;
            try {
                if (savedAction && command.payload() instanceof PlayerCommand.Custom) {
                    if (!snapshot.fresh(clock.millis()) || !snapshot.stamp().equals(command.expected())) {
                        throw new IllegalArgumentException("Player State Changed. Refresh Players");
                    }
                    input = PlayerCommand.render(command.payload());
                } else input = PlayerCommand.console(command, snapshot);
            } catch (IllegalArgumentException conflict) {
                return new PlayerActionResult(command.operationId(), PlayerActionResult.Outcome.CONFLICT, conflict.getMessage(), snapshot.stamp());
            }
            check(authority);
            finalFence.run();
            boolean submitted = host.command(input);
            return new PlayerActionResult(command.operationId(), submitted ? PlayerActionResult.Outcome.SUBMITTED : PlayerActionResult.Outcome.FAILED,
                    submitted ? "" : "Minecraft Rejected The Command", snapshot.stamp());
        });
    }

    private static void check(ManagedControllerAuthority authority) {
        try { authority.check(); }
        catch (IOException ended) { throw new SecurityException("Player Management Authority Ended", ended); }
    }

    @Override public Async<Void> command(String command, ExecutionAdmission admission) {
        return onServer(admission, () -> {
            try (ExecutionAdmission.Accepted permit = admission.admit()) {
                admission.check();
                if (!host.command(command.strip())) throw new IllegalArgumentException("Minecraft Rejected The Command");
            }
            return null;
        });
    }

    @Override public Async<Void> power(String signal, ExecutionAdmission admission) {
        if (!"stop".equals(signal)) return Async.failed(new UnsupportedOperationException(PANEL));
        return onServer(admission, () -> {
            try (ExecutionAdmission.Accepted permit = admission.admit()) {
                admission.check();
                host.stop();
            }
            return null;
        });
    }

    ExecutionControl.Scope scope() { return new ExecutionControl.Scope(epoch, 1); }

    Async<Boolean> worldsReady() { return onServer(null, () -> !host.worlds().isEmpty()); }

    @Override public Async<Void> revoke(ExecutionAdmission.Stamp stamp) { return Async.completed(null); }

    synchronized CapabilityCollaborationExecution.Console console() {
        current();
        if (consoleTap == null) consoleTap = host.console(this::onLog);
        return this::subscribeConsole;
    }

    private synchronized AutoCloseable subscribeConsole(Consumer<String> output, Consumer<Throwable> failure) {
        current();
        ConsoleListener listener = new ConsoleListener(output, failure, replayCursor());
        console.add(listener);
        scheduleConsole();
        return () -> unsubscribeConsole(listener);
    }

    private long replayCursor() {
        int count = 0;
        int chars = 0;
        for (var lines = output.descendingIterator(); lines.hasNext() && count < REPLAY_LINES;) {
            chars += lines.next().text().length();
            if (chars > REPLAY_CHARS) break;
            count++;
        }
        return consoleSequence - count;
    }

    private synchronized void unsubscribeConsole(ConsoleListener listener) {
        listener.active = false;
        console.remove(listener);
        if (console.isEmpty()) trimReplay();
    }

    private void trimReplay() {
        while (output.size() > REPLAY_LINES || consoleChars > REPLAY_CHARS) consoleChars -= output.removeFirst().text().length();
    }

    private synchronized void onLog(String text) {
        if (closed || text == null || text.isEmpty()) return;
        if (text.length() > MAX_CONSOLE_LINE) {
            int end = Character.isHighSurrogate(text.charAt(MAX_CONSOLE_LINE - 1)) ? MAX_CONSOLE_LINE - 1 : MAX_CONSOLE_LINE;
            text = text.substring(0, end);
        }
        String line = text.endsWith("\n") ? text : text + "\r\n";
        if (history != null) history.output(line);
        if (output.size() >= MAX_CONSOLE_LINES) consoleChars -= output.removeFirst().text().length();
        consoleChars += line.length();
        output.addLast(new ConsoleLine(++consoleSequence, line));
        if (console.isEmpty()) trimReplay();
        else scheduleConsole();
    }

    private void scheduleConsole() {
        if (closed || delivering || output.isEmpty() || console.stream().noneMatch(listener -> listener.after < consoleSequence)) return;
        delivering = true;
        try { scheduler.execute(this::drainConsole); }
        catch (RuntimeException stopped) { delivering = false; }
    }

    private void drainConsole() {
        List<ConsoleListener> listeners;
        List<ConsoleLine> lines;
        synchronized (this) {
            if (closed || console.isEmpty() || output.isEmpty()) { delivering = false; return; }
            listeners = List.copyOf(console);
            long oldest = listeners.stream().mapToLong(listener -> listener.after).min().orElse(consoleSequence);
            lines = output.stream().filter(line -> line.sequence() > oldest).toList();
        }
        try {
            for (ConsoleListener listener : listeners) {
                try {
                    current();
                    if (listener.active && !lines.isEmpty() && listener.after < lines.getFirst().sequence() - 1) {
                        listener.output.accept("[Some Terminal Output Was Skipped]\r\n");
                    }
                    for (ConsoleLine line : lines) {
                        if (!listener.active) break;
                        if (line.sequence() > listener.after) listener.output.accept(line.text());
                    }
                } catch (RuntimeException unavailable) {
                    unsubscribeConsole(listener);
                    try { listener.failure.accept(unavailable); }
                    catch (RuntimeException ignored) { }
                }
            }
        } finally {
            synchronized (this) {
                if (!lines.isEmpty()) for (ConsoleListener listener : listeners) listener.after = lines.getLast().sequence();
                delivering = false;
                scheduleConsole();
            }
        }
    }

    private void releaseConsole() {
        AutoCloseable tap = consoleTap;
        consoleTap = null;
        output.clear();
        consoleChars = 0;
        if (tap != null) try { tap.close(); }
        catch (Exception ignored) { }
    }

    private <T> Async<T> onServer(ExecutionAdmission admission, Supplier<T> action) {
        Async<T> result = Async.pending();
        try {
            if (admission != null) admission.check();
            synchronized (this) {
                current();
                queued.add(result);
            }
            host.execute(() -> {
                synchronized (this) {
                    if (!queued.remove(result) || result.isDone()) return;
                }
                try {
                    current();
                    if (admission != null) admission.check();
                    T value = action.get();
                    if (admission != null) admission.check();
                    deliver(result, value, null);
                } catch (RuntimeException failure) { deliver(result, null, failure); }
            });
        } catch (RuntimeException stopped) {
            synchronized (this) { queued.remove(result); }
            result.fail(stopped);
        }
        return result;
    }

    private <T> void deliver(Async<T> result, T value, RuntimeException failure) {
        try { scheduler.execute(() -> { if (failure == null) result.complete(value); else result.fail(failure); }); }
        catch (RuntimeException stopped) { result.fail(stopped); }
    }

    Async<Void> prepare() {
        return onServer(null, () -> {
            if (host.worlds().isEmpty()) throw new IllegalStateException("Minecraft Worlds Are Still Loading");
            return null;
        });
    }

    void current() {
        if (closed || !active.getAsBoolean()) throw new SecurityException("RemotelyLink Hosting Has Ended");
    }

    @Override public void close() {
        List<Async<?>> cancelled;
        synchronized (this) {
            closed = true;
            cancelled = List.copyOf(queued);
            queued.clear();
            if (rosterPoll != null) rosterPoll.cancel();
            roster.clear();
            console.forEach(listener -> listener.active = false);
            console.clear();
            releaseConsole();
        }
        cancelled.forEach(Async::cancel);
    }

    void finishHistory() {
        ManagedPlayerHistory.Embedded captured = history;
        if (captured != null) captured.close();
    }
}
