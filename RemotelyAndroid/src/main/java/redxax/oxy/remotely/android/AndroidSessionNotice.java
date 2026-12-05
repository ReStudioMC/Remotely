package redxax.oxy.remotely.android;

import android.app.Notification;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.collaboration.CollaborationComposition;
import redxax.oxy.remotely.collaboration.CollaborationGuestTarget;
import redxax.oxy.remotely.session.TerminalObservation;
import redxax.oxy.remotely.session.TerminalObservation.Status;
import redxax.oxy.remotely.session.TerminalSession;
import redxax.oxy.remotely.session.TerminalSessionManager.TargetStamp;
import redxax.oxy.remotely.session.TerminalSessionManager.ViewLease;
import redxax.oxy.remotely.ui.server.ServerScreenHost.ServerMetrics;
import redxax.oxy.remotely.ui.server.ServerScreenHost.ServerState;
import redxax.oxy.remotely.ui.server.ServerUiCapabilityProvider;
import redxax.oxy.remotely.ui.server.ServerUiCapabilityProvider.ObservationKey;
import redxax.oxy.remotely.ui.widgets.ServerPlayerEvents;
import redxax.oxy.remotely.ui.widgets.management.PlayerManagerController;
import redxax.oxy.remotely.ui.widgets.management.PlayerManagerController.PlayerObservation;
import restudio.rebase.restudio.api.models.ServerModels.ClientServerView;
import restudio.rebase.collaboration.ServerCollaborationModels.Session;
import restudio.rebase.collaboration.ServerCollaborationRuntime;
import restudio.rescreen.logging.LogSource;
import restudio.rescreen.logging.LogTypes;
import restudio.rescreen.logging.ReLog;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.Presentation;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.theme.Accent;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.core.ScreenManager;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

public final class AndroidSessionNotice implements AutoCloseable {
    private record Key(Object account, TargetStamp stamp, ObservationKey provider) { }
    private record Moment(String text, String chip, ServerPlayerEvents.Event player, long started, long order) { }

    private static final long EVENT_MS = 4_200;
    private static final long COUNT_MS = 2_000;
    private static final long COLLABORATION_REFRESH_MS = 1_000;

    private final Context context;
    private final PowerManager power;
    private final AndroidHost host;
    private final RemotelyClient client;
    private final AndroidConfig config;
    private final TaskScheduler scheduler;
    private final Consumer<Runnable> dispatch;
    private final Consumer<AndroidConnectionService.Notice> changed;
    private final boolean debug;
    private final Map<Key, Entry> entries = new LinkedHashMap<>();
    private final Map<CollaborationGuestTarget, Object> joining = new IdentityHashMap<>();
    private final AtomicBoolean queued = new AtomicBoolean();
    private final AtomicBoolean publishQueued = new AtomicBoolean();
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicLong generation = new AtomicLong();
    private final ServerPlayerEvents players;
    private final Runnable presentationChanged = this::request;
    private BroadcastReceiver screenReceiver;
    private TaskScheduler.ScheduledTask timer;
    private volatile Object account;
    private Object selected;
    private long sequence;
    private long momentSequence;
    private volatile boolean closed;
    private AndroidConnectionService.Notice shown;
    private ServerCollaborationRuntime runtime;
    private long refreshedAt;
    private final Consumer<ServerCollaborationRuntime.Snapshot> collaborationChanged = ignored -> {
        if (SystemClock.elapsedRealtime() - refreshedAt >= COLLABORATION_REFRESH_MS) request();
    };

    public AndroidSessionNotice(AndroidHost host, RemotelyClient client, AndroidConfig config, TaskScheduler scheduler,
                                Consumer<Runnable> dispatch, Consumer<AndroidConnectionService.Notice> changed) {
        this(null, host, client, config, scheduler, dispatch, changed, false);
    }

    public AndroidSessionNotice(AndroidHost host, RemotelyClient client, AndroidConfig config, TaskScheduler scheduler,
                                Consumer<Runnable> dispatch, Consumer<AndroidConnectionService.Notice> changed, boolean debug) {
        this(null, host, client, config, scheduler, dispatch, changed, debug);
    }

    public AndroidSessionNotice(Context context, AndroidHost host, RemotelyClient client, AndroidConfig config, TaskScheduler scheduler,
                                Consumer<Runnable> dispatch, Consumer<AndroidConnectionService.Notice> changed, boolean debug) {
        this.context = context == null ? null : context.getApplicationContext();
        this.power = this.context == null ? null : this.context.getSystemService(PowerManager.class);
        this.host = Objects.requireNonNull(host);
        this.client = Objects.requireNonNull(client);
        this.config = Objects.requireNonNull(config);
        this.scheduler = Objects.requireNonNull(scheduler);
        this.dispatch = Objects.requireNonNull(dispatch);
        this.changed = Objects.requireNonNull(changed);
        this.debug = debug;
        players = new ServerPlayerEvents(target -> target, target -> false, (target, values) -> {
            for (Entry entry : entries.values()) if (entry.scope.equals(target) && entry.current()) entry.playerCount = values.size();
            requestPublish();
        }, event -> {
            for (Entry entry : entries.values()) if (entry.scope.equals(event.scope()) && entry.current()) {
                entry.remember(event.name() + (event.joined() ? " Joined" : " Left"), (event.joined() ? "+ " : "- ") + event.name(), event, SystemClock.elapsedRealtime());
                if (debug) {
                    if (event.joined()) entry.joins = Math.min(Integer.MAX_VALUE, entry.joins + 1L);
                    else entry.leaves = Math.min(Integer.MAX_VALUE, entry.leaves + 1L);
                }
            }
            requestPublish();
        });
    }

    public void start() {
        if (closed || !started.compareAndSet(false, true)) return;
        config.notificationListener(this::request);
        ScreenManager.getInstance().addPresentationListener(presentationChanged);
        if (context != null) {
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_SCREEN_ON);
            filter.addAction(Intent.ACTION_SCREEN_OFF);
            screenReceiver = new BroadcastReceiver() {
                @Override public void onReceive(Context receiverContext, Intent intent) {
                    request();
                }
            };
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                context.registerReceiver(screenReceiver, filter);
            }
        }
        request();
    }

    private boolean screenInteractive() {
        return power == null || power.isInteractive();
    }

    void activity(Object target) {
        Object captured = host.noticeAuthority();
        dispatch.accept(() -> {
            if (closed || !host.noticeCurrent(captured)) return;
            refresh();
            selected = target;
            publish();
        });
    }

    void metrics(Object target, ServerMetrics metrics) {
        Object captured = host.noticeAuthority();
        dispatch.accept(() -> {
            if (closed || !host.noticeCurrent(captured)) return;
            refresh(false);
            long now = SystemClock.elapsedRealtime();
            for (Entry entry : entries.values()) {
                if (entry.matches(target) && entry.current()) {
                    entry.metrics = metrics;
                    entry.lastUiMetrics = now;
                    entry.lastMetrics = now;
                    entry.metricsRevision++;
                }
            }
            publish();
        });
    }

    void authorityChanged() {
        Object authority = host.noticeAuthority();
        if (Objects.equals(account, authority) && host.noticeCurrent(authority)) return;
        generation.incrementAndGet();
        dispatch.accept(() -> {
            if (closed) return;
            reset();
            request();
        });
    }

    private void request() {
        if (closed || !started.get() || !queued.compareAndSet(false, true)) return;
        try {
            dispatch.accept(() -> {
                queued.set(false);
                if (!closed) refresh();
            });
        } catch (RuntimeException failure) {
            queued.set(false);
            throw failure;
        }
    }

    private void refresh() {
        refresh(true);
    }

    private void requestPublish() {
        if (closed || !publishQueued.compareAndSet(false, true)) return;
        try {
            dispatch.accept(() -> {
                if (publishQueued.compareAndSet(true, false)) publish();
            });
        } catch (RuntimeException failure) {
            publishQueued.set(false);
            throw failure;
        }
    }

    private void refresh(boolean pollMetrics) {
        if (closed || !started.get()) return;
        refreshedAt = SystemClock.elapsedRealtime();
        Object authority = host.noticeAuthority();
        if (!Objects.equals(account, authority)) {
            reset();
            account = authority;
        }
        AndroidConfig.NotificationOptions options = config.notificationOptions();
        if (!options.keepAlive() || !host.noticeCurrent(account)) {
            reset();
            schedule(Duration.ofSeconds(60));
            return;
        }
        Set<Key> retained = new HashSet<>();
        for (Entry entry : entries.values()) entry.leases.clear();
        for (TerminalSession session : client.getSessionManager().sessions()) {
            if (!session.current() || session.getInstance() == null) continue;
            try {
                Object target = session.getInstance();
                ClientServerView view = host.serverView(target);
                if (view == null) continue;
                ServerUiCapabilityProvider provider = host.capabilities(view).owner(target);
                Key key = new Key(account, session.lease().observation().stamp(), provider.observationKey(target));
                Entry entry = entry(key, target, provider, null, null);
                entry.leases.add(session.lease());
                retained.add(key);
            } catch (RuntimeException unavailable) { }
        }
        CollaborationComposition collaboration = client.collaboration();
        ServerCollaborationRuntime currentRuntime = collaboration == null ? null : collaboration.runtime();
        if (currentRuntime != runtime) {
            if (runtime != null) runtime.removeListener(collaborationChanged);
            runtime = currentRuntime;
            if (runtime != null) runtime.addListener(collaborationChanged);
        }
        if (collaboration != null) for (ClientServerView view : collaboration.views()) {
            CollaborationGuestTarget guest = collaboration.guest(view);
            if (guest == null || !guest.active()) continue;
            Entry resident = entries.values().stream().filter(entry -> entry.guest == guest && entry.current()).findFirst().orElse(null);
            if (resident != null) retained.add(resident.key);
            else admit(guest);
        }
        for (Entry entry : List.copyOf(entries.values())) {
            if (!retained.contains(entry.key) || !entry.current()) retire(entry);
        }
        long now = SystemClock.elapsedRealtime();
        boolean foreground = Presentation.active();
        boolean interactive = foreground || screenInteractive();
        long metricsInterval = 15_000L;
        long statusInterval = !interactive ? (options.serverState() ? 60_000L : 120_000L) : foreground ? 10_000L : 15_000L;
        for (Entry entry : List.copyOf(entries.values())) {
            entry.observePlayers(options.playerEvents() || options.playerCount());
            if (pollMetrics && interactive && options.resourceUsage() && now - entry.lastUiMetrics >= metricsInterval && now - entry.lastMetrics >= metricsInterval) {
                entry.refreshMetrics(now);
            }
            entry.refreshStatus(now, statusInterval);
        }
        players.tick(now);
        publish();
        boolean animated = entries.values().stream().anyMatch(entry -> !entry.moments.isEmpty());
        long delaySeconds;
        if (entries.isEmpty() && joined().isEmpty()) delaySeconds = 60L;
        else if (!interactive) delaySeconds = 60L;
        else if (animated && (options.playerEvents() || options.playerCount() || options.serverState())) delaySeconds = 2L;
        else if (!foreground) delaySeconds = 15L;
        else delaySeconds = 10L;
        schedule(Duration.ofSeconds(delaySeconds));
    }

    private Entry entry(Key key, Object target, ServerUiCapabilityProvider provider, CollaborationGuestTarget guest, TerminalObservation.Admission admission) {
        Entry resident = entries.get(key);
        if (resident != null) {
            if (guest != null) { resident.guest = guest; resident.admission = admission; }
            return resident;
        }
        Entry created = new Entry(key, target, provider, guest, admission, "server-" + ++sequence);
        entries.put(key, created);
        provider.addCapabilityListener(created.invalidated);
        return created;
    }

    private void admit(CollaborationGuestTarget guest) {
        if (joining.containsKey(guest)) return;
        Object attempt = new Object();
        Object captured = account;
        long expected = generation.get();
        joining.put(guest, attempt);
        host.terminalAdmission(guest).whenComplete((admission, failure) -> dispatch.accept(() -> {
            if (joining.get(guest) != attempt) return;
            joining.remove(guest);
            if (closed || expected != generation.get() || !Objects.equals(captured, account) || !host.noticeCurrent(captured)
                    || !config.notificationOptions().keepAlive() || failure != null || admission == null || !admission.available() || !guest.active()) return;
            try {
                ServerUiCapabilityProvider provider = guest.capabilities().owner(guest);
                entry(new Key(captured, admission.stamp(), provider.observationKey(guest)), guest, provider, guest, admission);
                request();
            } catch (RuntimeException unavailable) { }
        }));
    }

    private void schedule(Duration delay) {
        if (timer != null) timer.cancel();
        if (!closed) timer = scheduler.schedule(this::request, delay);
    }

    private void publish() {
        publishQueued.set(false);
        if (closed) return;
        AndroidConfig.NotificationOptions options = config.notificationOptions();
        List<Entry> admitted = options.keepAlive() && host.noticeCurrent(account)
                ? entries.values().stream().filter(Entry::current).toList() : List.of();
        for (Entry entry : admitted) entry.logPlayers();
        Entry preferred = admitted.stream().filter(entry -> entry.matches(selected)).findFirst().orElse(admitted.isEmpty() ? null : admitted.getFirst());
        Entry active = preferred;
        long now = SystemClock.elapsedRealtime();
        long latest = 0;
        for (Entry entry : admitted) {
            if (entry.presenting(options, now) && entry.moments.getLast().order() > latest) {
                active = entry;
                latest = entry.moments.getLast().order();
            }
        }
        List<Session> joined = options.keepAlive() && host.noticeCurrent(account) ? joined() : List.of();
        AndroidConnectionService.Notice value = null;
        if (active != null) {
            String title = active.name();
            String status = active.summary(options);
            Moment moment = active.moments.isEmpty() ? null : active.moments.getLast();
            boolean event = active.presenting(options, now) && active.showEvent(options, moment) && now - moment.started() < EVENT_MS;
            String chip = event ? moment.chip() : active.presenting(options, now) && options.playerCount() && active.countKnown()
                    ? playerChip(active.count(), active.metrics == null ? 0 : active.metrics.maxPlayers()) : title;
            if (event && moment.player() != null) status = moment.text() + " · " + status;
            List<String> detail = new ArrayList<>();
            detail.add(status);
            for (Entry entry : admitted) if (entry != active && entry.state == ServerState.CRASHED) detail.add(entry.line(options));
            String usage = active.usage(options);
            if (usage != null) detail.add(usage);
            for (Entry entry : admitted) if (entry != active && entry.state != ServerState.CRASHED) detail.add(entry.line(options));
            List<ServerPlayerEvents.Event> recent = active.moments.stream()
                    .filter(item -> item.player() != null && options.playerEvents() && now - item.started() < EVENT_MS).map(Moment::player).toList();
            CollaborationGuestTarget guest = host.collaborationGuest(preferred.target);
            String key = guest == null ? "reactor-" + host.identity(preferred.target).id() : "collaboration-" + guest.sessionId();
            if (active.artwork == null) active.artwork = new AndroidNoticeArtwork(host.noticeImages(), host.iconProvider(), scheduler, dispatch,
                    active::current, this::requestPublish);
            ServerPlayerEvents.Event player = event ? moment.player() : null;
            int joinColor = accent("nice");
            int leaveColor = accent("copper");
            AndroidNoticeArtwork.Artwork artwork = active.artwork.image(host.serverView(active.target), recent, player, joinColor, leaveColor);
            int color = player == null ? stateColor(active.state) : player.joined() ? joinColor : leaveColor;
            if (artwork.chipIcon() != null) chip = player.name();
            value = new AndroidConnectionService.Notice(key, title, status, String.join("\n", detail), chip, options.liveUpdates(),
                    options.lockScreenDetails(), artwork.image(), artwork.chipIcon(), color,
                    admitted.size() > 1 ? admitted.size() + " Servers" : null, active.meter(options));
        } else if (!joined.isEmpty()) {
            value = reconnecting(joined.getFirst(), options);
        }
        if (!host.noticeCurrent(account)) value = null;
        else if (active != null && !active.current()) {
            List<Session> recovering = joined();
            value = recovering.isEmpty() ? null : reconnecting(recovering.getFirst(), options);
            request();
        }
        if (!Objects.equals(shown, value)) {
            shown = value;
            changed.accept(value);
        }
    }

    private List<Session> joined() {
        if (runtime == null || !host.noticeCollaborationCurrent(runtime.snapshotAuthority())) return List.of();
        String subject = host.noticeSubject();
        return runtime.snapshot().sessions().stream().filter(session -> "ACTIVE".equals(session.state()) && !session.guestParticipantId().isBlank()
                && session.participants().stream().anyMatch(participant -> participant.id().equals(session.guestParticipantId())
                && participant.userId().equals(subject) && "ACCEPTED".equals(participant.state()))).toList();
    }

    private static AndroidConnectionService.Notice reconnecting(Session session, AndroidConfig.NotificationOptions options) {
        int calm = accent("calm");
        return new AndroidConnectionService.Notice("collaboration-" + session.id(), "Remotely", "Reconnecting",
                "Reconnecting\nKeeping Your Shared Server Connection Active", "Retry", options.liveUpdates(), options.lockScreenDetails(),
                null, null, calm, null, new AndroidConnectionService.Meter(0, true, calm, calm, calm));
    }

    private static int accent(String name) {
        if (!ThemeManager.isInitialized()) return Notification.COLOR_DEFAULT;
        Accent accent = ThemeManager.getRegisteredAccents().get(name);
        if (accent == null) accent = ThemeManager.getDefaultAccent();
        return accent == null ? Notification.COLOR_DEFAULT : accent.getAccentColor();
    }

    private static int stateColor(ServerState state) {
        return switch (state) {
            case RUNNING -> accent("nice");
            case STARTING, STOPPING, INSTALLING -> accent("calm");
            case CRASHED -> accent("danger");
            default -> Notification.COLOR_DEFAULT;
        };
    }

    private static String playerCount(int players, int limit) {
        if (players <= 0) return "No Players";
        if (limit > 0) return players + " of " + limit + " Players";
        return players == 1 ? "1 Player" : players + " Players";
    }

    private static String playerChip(int players, int limit) {
        String count = players > 999 ? "999+" : Integer.toString(Math.max(0, players));
        String fraction = count + "/" + limit;
        return limit > 0 && fraction.length() <= 7 ? fraction : count;
    }

    private static String stateName(ServerState state) {
        String name = state.name();
        return name.substring(0, 1) + name.substring(1).toLowerCase(Locale.ROOT);
    }

    private static String stateChip(ServerState state) {
        return switch (state) {
            case STARTING -> "Start";
            case STOPPING -> "Stop";
            case INSTALLING -> "Install";
            default -> stateName(state);
        };
    }

    private static boolean highlight(ServerState state) {
        return state == ServerState.STARTING || state == ServerState.STOPPING || state == ServerState.CRASHED;
    }

    private void retire(Entry entry) {
        entries.remove(entry.key, entry);
        entry.provider.removeCapabilityListener(entry.invalidated);
        entry.observePlayers(false);
        entry.pendingStatus = null;
        entry.statusObservation = null;
        if (entry.pendingMetrics != null) entry.pendingMetrics.cancel();
        if (entry.artwork != null) entry.artwork.close();
    }

    private void reset() {
        generation.incrementAndGet();
        for (Entry entry : List.copyOf(entries.values())) retire(entry);
        joining.clear();
        players.clear();
        selected = null;
        account = null;
        if (shown != null) { shown = null; changed.accept(null); }
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        generation.incrementAndGet();
        config.notificationListener(null);
        ScreenManager.getInstance().removePresentationListener(presentationChanged);
        if (context != null && screenReceiver != null) {
            try { context.unregisterReceiver(screenReceiver); }
            catch (IllegalArgumentException ignored) { }
            screenReceiver = null;
        }
        if (timer != null) timer.cancel();
        dispatch.accept(() -> {
            if (runtime != null) runtime.removeListener(collaborationChanged);
            runtime = null;
            reset();
        });
    }

    private final class Entry {
        private final Key key;
        private final Object target;
        private final ServerUiCapabilityProvider provider;
        private final String scope;
        private final long epoch = generation.get();
        private final List<ViewLease> leases = new ArrayList<>();
        private final List<Moment> moments = new ArrayList<>(2);
        private final Runnable invalidated = AndroidSessionNotice.this::request;
        private CollaborationGuestTarget guest;
        private TerminalObservation.Admission admission;
        private PlayerObservation observation;
        private Async<PlayerManagerController> opening;
        private Async<ServerMetrics> pendingMetrics;
        private Async<Status> pendingStatus;
        private TerminalObservation statusObservation;
        private long statusGeneration;
        private long statusStarted;
        private long nextStatus;
        private AndroidNoticeArtwork artwork;
        private ServerMetrics metrics;
        private ServerState state = ServerState.UNKNOWN;
        private int playerCount;
        private long lastUiMetrics;
        private long lastMetrics;
        private long metricsRevision;
        private long playerGeneration;
        private long joins;
        private long leaves;

        private Entry(Key key, Object target, ServerUiCapabilityProvider provider, CollaborationGuestTarget guest,
                      TerminalObservation.Admission admission, String scope) {
            this.key = key;
            this.target = target;
            this.provider = provider;
            this.guest = guest;
            this.admission = admission;
            this.scope = scope;
        }

        private boolean current() {
            try {
                return !closed && epoch == generation.get() && entries.get(key) == this && host.noticeCurrent(key.account())
                        && key.provider().equals(provider.observationKey(target))
                        && (leases.stream().anyMatch(ViewLease::current) || guest != null && guest.active() && admission != null && admission.available());
            } catch (RuntimeException unavailable) { return false; }
        }

        private boolean matches(Object candidate) {
            if (candidate == null) return false;
            try {
                return candidate == target || host.serverView(candidate) == host.serverView(target);
            } catch (RuntimeException unavailable) { return false; }
        }

        private String name() {
            String name = host.identity(target).name();
            if (name == null || name.isBlank()) name = host.identity(target).id();
            return name == null || name.isBlank() ? "Remotely" : name;
        }

        private void remember(String text, String chip, ServerPlayerEvents.Event player, long now) {
            while (moments.size() >= 2) moments.removeFirst();
            moments.add(new Moment(text, chip, player, now, ++momentSequence));
        }

        private boolean showEvent(AndroidConfig.NotificationOptions options, Moment moment) {
            return moment.player() == null ? options.serverState() : options.playerEvents();
        }

        private boolean presenting(AndroidConfig.NotificationOptions options, long now) {
            if (moments.isEmpty()) return false;
            Moment moment = moments.getLast();
            long elapsed = now - moment.started();
            long eventDuration = showEvent(options, moment) ? EVENT_MS : 0;
            return elapsed < eventDuration || options.playerCount() && countKnown() && elapsed < eventDuration + COUNT_MS;
        }

        private boolean countKnown() {
            return players.hasPresence(scope) || metrics != null && (metrics.maxPlayers() > 0 || metrics.players() > 0);
        }

        private int count() {
            return players.hasPresence(scope) ? playerCount : metrics == null ? 0 : metrics.players();
        }

        private String summary(AndroidConfig.NotificationOptions options) {
            List<String> status = new ArrayList<>();
            if (options.serverState()) status.add(stateName(state));
            if (options.playerCount() && countKnown()) status.add(playerCount(count(), metrics == null ? 0 : metrics.maxPlayers()));
            return status.isEmpty() ? "Connected" : String.join(" · ", status);
        }

        private String line(AndroidConfig.NotificationOptions options) {
            return name() + " · " + summary(options);
        }

        private boolean usageKnown(AndroidConfig.NotificationOptions options) {
            return options.resourceUsage() && metrics != null && (metrics.uptimeMs() > 0 || metrics.memoryBytes() > 0 || metrics.memoryLimitBytes() > 0);
        }

        private int memoryPercent() {
            return (int) Math.max(0L, Math.min(100L, Math.round(metrics.memoryBytes() * 100d / metrics.memoryLimitBytes())));
        }

        private String usage(AndroidConfig.NotificationOptions options) {
            if (!usageKnown(options)) return null;
            String memory = metrics.memoryLimitBytes() > 0 ? memoryPercent() + "%" : Math.max(0, metrics.memoryBytes() / (1024 * 1024)) + " MB";
            return "Memory " + memory + " · CPU " + Math.max(0, Math.round(metrics.cpuPercent())) + "%";
        }

        private AndroidConnectionService.Meter meter(AndroidConfig.NotificationOptions options) {
            if (state == ServerState.STARTING || state == ServerState.STOPPING || state == ServerState.INSTALLING) {
                if (!options.serverState()) return null;
                int calm = accent("calm");
                return new AndroidConnectionService.Meter(0, true, calm, calm, calm);
            }
            if (state == ServerState.STOPPED || state == ServerState.CRASHED || !usageKnown(options) || metrics.memoryLimitBytes() <= 0) return null;
            return new AndroidConnectionService.Meter(memoryPercent(), false, accent("nice"), accent("default"), accent("danger"));
        }

        private String logId() {
            String id = Objects.toString(host.identity(target).id(), "");
            return id.substring(0, Math.min(128, id.length()));
        }

        private void logState(ServerState next) {
            if (!debug) return;
            ReLog.logger(LogTypes.APPLICATION).source(LogSource.application("Remotely"))
                    .component(AndroidSessionNotice.class).with("scope", scope).with("target", logId())
                    .with("kind", "State").with("from", state.name()).with("to", next.name())
                    .with("players", countKnown() ? count() : "Unknown").debug("Android Server State Changed");
        }

        private void logPlayers() {
            if (!debug || joins == 0 && leaves == 0) return;
            long joined = joins;
            long left = leaves;
            joins = 0;
            leaves = 0;
            if (joined > 0) logPlayers("Joined", joined);
            if (left > 0) logPlayers("Left", left);
        }

        private void logPlayers(String kind, long count) {
            ReLog.logger(LogTypes.APPLICATION).source(LogSource.application("Remotely"))
                    .component(AndroidSessionNotice.class).with("scope", scope).with("target", logId())
                    .with("kind", kind).with("events", count).with("players", countKnown() ? count() : "Unknown")
                    .debug("Android Player Events Emitted");
        }

        private void observePlayers(boolean demand) {
            if (!demand) {
                playerGeneration++;
                if (observation != null) observation.close();
                observation = null;
                if (opening != null) opening.cancel();
                opening = null;
                players.forget(scope);
                playerCount = 0;
                joins = 0;
                leaves = 0;
                moments.removeIf(moment -> moment.player() != null);
                return;
            }
            if (observation != null || opening != null || !current()) return;
            Async<PlayerManagerController> request = PlayerManagerController.getOrCreateAsync(target, provider, key.stamp(), this::current);
            long expected = ++playerGeneration;
            opening = request;
            request.whenComplete((controller, failure) -> dispatch.accept(() -> {
                if (opening != request) return;
                opening = null;
                AndroidConfig.NotificationOptions options = config.notificationOptions();
                if (failure != null || controller == null || !current() || !options.keepAlive() || !options.playerEvents() && !options.playerCount()) return;
                try {
                    observation = controller.observePresence(snapshot -> dispatch.accept(() -> {
                        AndroidConfig.NotificationOptions selected = config.notificationOptions();
                        if (current() && playerGeneration == expected && selected.keepAlive() && (selected.playerCount() || selected.playerEvents())) {
                            players.accept(scope, snapshot, SystemClock.elapsedRealtime());
                        }
                    }));
                } catch (RuntimeException unavailable) { }
            }));
        }

        private void refreshMetrics(long now) {
            if (pendingMetrics != null || !current()) return;
            lastMetrics = now;
            long expected = metricsRevision;
            Async<ServerMetrics> request;
            try { request = host.metrics(client.getApiClient(), target); }
            catch (RuntimeException unavailable) { return; }
            pendingMetrics = request;
            request.whenComplete((value, failure) -> dispatch.accept(() -> {
                if (pendingMetrics != request) return;
                pendingMetrics = null;
                if (failure == null && value != null && current() && metricsRevision == expected) {
                    metrics = value;
                    publish();
                }
            }));
        }

        private void refreshStatus(long now, long intervalMillis) {
            if (!current()) return;
            CollaborationGuestTarget shared = sharedTarget();
            if (shared != null) {
                if (pendingStatus != null) pendingStatus.cancel();
                pendingStatus = null;
                statusObservation = null;
                nextStatus = 0;
                updateState(shared.active() ? shared.state() : ServerState.UNKNOWN, now);
                return;
            }
            if (pendingStatus != null && statusObservation != null
                    && (!statusObservation.current() || statusObservation.generation() != statusGeneration
                    || leases.stream().noneMatch(lease -> lease.current() && lease.observation() == statusObservation))) {
                pendingStatus = null;
                statusObservation = null;
                nextStatus = 0;
                updateState(ServerState.UNKNOWN, now);
            }
            if (pendingStatus != null) {
                if (!pendingStatus.isDone()) {
                    if (now - statusStarted >= 5_000) updateState(ServerState.UNKNOWN, now);
                    return;
                }
                Status value = pendingStatus.failure() == null ? pendingStatus.value() : null;
                pendingStatus = null;
                statusObservation = null;
                updateState(value == null ? ServerState.UNKNOWN : value.suspended() ? ServerState.STOPPED
                        : value.installing() ? ServerState.INSTALLING : ServerState.parse(value.currentState()), now);
            }
            if (now < nextStatus && nextStatus - now <= intervalMillis) return;
            TerminalObservation source = leases.stream().filter(ViewLease::current).map(ViewLease::observation).findFirst().orElse(null);
            statusObservation = source;
            statusGeneration = source == null ? 0 : source.generation();
            statusStarted = now;
            nextStatus = now + intervalMillis;
            try {
                if (source != null) pendingStatus = Async.supplyAsync(source::status).thenCompose(value -> value);
                else {
                    ClientServerView server = host.serverView(target);
                    var api = client.getApiClient();
                    TerminalObservation.Admission captured = admission;
                    pendingStatus = Async.supplyAsync(() -> {
                        if (epoch != generation.get() || !host.noticeCurrent(key.account()) || captured == null
                                || !key.stamp().equals(captured.stamp()) || !captured.available()) {
                            throw new SecurityException("Server Target Authority Changed");
                        }
                        return host.serverStatus(api, server);
                    }).thenCompose(value -> value).thenApply(value -> value == null ? null : new Status(value.currentState, value.suspended, value.installing));
                }
            } catch (RuntimeException unavailable) {
                pendingStatus = null;
                statusObservation = null;
                updateState(ServerState.UNKNOWN, now);
            }
        }

        private CollaborationGuestTarget sharedTarget() {
            if (guest != null) return guest;
            try { return host.collaborationGuest(target); }
            catch (RuntimeException unavailable) { return null; }
        }

        private void updateState(ServerState next, long now) {
            if (state == next) return;
            moments.removeIf(moment -> moment.player() == null);
            if (config.notificationOptions().serverState() && highlight(next)) remember(stateName(next), stateChip(next), null, now);
            if (state != ServerState.UNKNOWN && next != ServerState.UNKNOWN) logState(next);
            state = next;
        }
    }
}
