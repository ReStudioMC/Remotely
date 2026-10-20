package redxax.oxy.remotely.ui.settings.controllers;

import restudio.rebase.api.unified.InstanceApi;
import restudio.rebase.backend.RemoteFileSystemProvider;
import restudio.rebase.backend.ServerBackend;
import restudio.rebase.instance.Instance;
import restudio.rebase.instance.InstanceState;
import restudio.rebase.instance.InstanceOperation;
import restudio.rebase.msmp.AsyncMSMPClient;
import restudio.rebase.msmp.dto.GameRule;
import restudio.rebase.msmp.dto.LiveServerSetting;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.platform.websocket.WebSocketOptions;
import restudio.rescreen.platform.websocket.WebSocketTransport;

import java.io.StringReader;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

public final class DesktopMsmpLiveSettingsProvider implements ServerLiveSettingsProvider {
    private static final int CONFIG_LIMIT = 64 * 1024;
    private static final int ROW_LIMIT = 4096;
    private final Instance instance;
    private final WebSocketTransport transport;
    private final TaskScheduler scheduler;
    private final List<Consumer<String>> listeners = new ArrayList<>();
    private final Set<Async<?>> pending = new HashSet<>();
    private final Consumer<InstanceState> stateListener = ignored -> refresh();
    private final Runnable backendListener = this::refresh;
    private volatile long generation;
    private volatile boolean watching;
    private volatile OwnedLease resident;
    private volatile Binding observed;
    private volatile RecoveryKey recoveryKey;
    private long recoveryRevision;
    private volatile Status phase = Status.UNAVAILABLE;
    private volatile String reason = "MSMP Has Not Been Requested";
    private TaskScheduler.ScheduledTask poll;
    private TaskScheduler.ScheduledTask deadline;
    private CompletableFuture<RemoteFileSystemProvider.BoundedText> configRead;
    private long watchEpoch;
    private boolean terminal;
    private long retryAt;

    public DesktopMsmpLiveSettingsProvider(Instance instance, WebSocketTransport transport, TaskScheduler scheduler) {
        this.instance = Objects.requireNonNull(instance);
        this.transport = Objects.requireNonNull(transport);
        this.scheduler = Objects.requireNonNull(scheduler);
    }

    @Override public Object recoveryKey() { return recoveryKey; }
    @Override public String status() { return reason; }
    @Override public boolean connected() { OwnedLease owner = resident; return owner != null && owner.current(); }
    @Override public Lease lease() { OwnedLease owner = resident; return owner != null && owner.current() ? owner : Lease.NONE; }

    @Override
    public Availability availability(Capability capability) {
        if (phase == Status.LOADING) return new Availability(Status.LOADING, reason);
        OwnedLease owner = resident;
        if (owner == null || !owner.current()) return new Availability(Status.UNAVAILABLE, reason);
        Availability value = capability == Capability.GAME_RULES ? owner.rulesAvailability : owner.settingsAvailability;
        return value;
    }

    @Override public Subscription listenState(Runnable listener) { return listenStatus(ignored -> listener.run()); }

    @Override
    public Subscription listenStatus(Consumer<String> listener) {
        Objects.requireNonNull(listener);
        boolean first;
        long activation;
        synchronized (this) {
            first = listeners.isEmpty();
            listeners.add(listener);
            if (first) {
                watching = true;
                terminal = false;
                retryAt = 0;
                observed = binding();
                recoveryKey = new RecoveryKey(observed, recoveryRevision);
                generation++;
                watchEpoch++;
                instance.addStateListener(stateListener);
                instance.addBackendListener(backendListener);
            }
            activation = watchEpoch;
        }
        if (first) {
            try {
                TaskScheduler.ScheduledTask task = scheduler.scheduleAtFixedRate(this::refresh, Duration.ofSeconds(1), Duration.ofSeconds(1));
                boolean retained;
                synchronized (this) {
                    retained = watching && watchEpoch == activation;
                    if (retained) poll = task;
                }
                if (!retained) task.cancel();
            } catch (RuntimeException failure) {
                synchronized (this) {
                    if (watching && watchEpoch == activation) { terminal = true; reason = "MSMP Scheduling Is Unavailable"; }
                }
            }
        }
        try { listener.accept(status()); }
        catch (RuntimeException ignored) { }
        boolean[] closed = {false};
        return () -> {
            Retirement retired = null;
            TaskScheduler.ScheduledTask task = null;
            synchronized (this) {
                if (closed[0]) return;
                closed[0] = true;
                listeners.remove(listener);
                if (listeners.isEmpty()) {
                    watching = false;
                    watchEpoch++;
                    instance.removeStateListener(stateListener);
                    instance.removeBackendListener(backendListener);
                    retired = retireLocked("MSMP Is Not Active");
                    task = poll;
                    poll = null;
                }
            }
            if (task != null) task.cancel();
            if (retired != null) retire(retired);
        };
    }

    @Override
    public void connect() {
        OwnedLease current = resident;
        if (current != null && current.current()) {
            boolean rules;
            boolean settings;
            synchronized (this) {
                long now = System.currentTimeMillis();
                rules = current.rulesAvailability.status() == Status.UNAVAILABLE && now >= current.rulesRetryAt;
                settings = current.settingsAvailability.status() == Status.UNAVAILABLE && now >= current.settingsRetryAt;
                if (rules) current.rulesAvailability = new Availability(Status.LOADING, "Loading MSMP Game Rules");
                if (settings) current.settingsAvailability = new Availability(Status.LOADING, "Loading MSMP Live Settings");
            }
            probe(current, rules, settings);
            return;
        }
        Binding selected;
        long attempt;
        Retirement previous;
        synchronized (this) {
            if (!watching || listeners.isEmpty() || phase == Status.LOADING || connected() || terminal || System.currentTimeMillis() < retryAt) return;
            selected = binding();
            if (selected.backend == null || selected.state != InstanceState.RUNNING || selected.path == null || selected.path.isBlank()) return;
            previous = retireLocked("Reading MSMP Configuration");
            observed = selected;
            attempt = generation;
            phase = Status.LOADING;
        }
        retire(previous);
        try {
            TaskScheduler.ScheduledTask task = scheduler.schedule(() -> fail(attempt, "MSMP Connection Timed Out", false), Duration.ofSeconds(20));
            boolean retained;
            synchronized (this) {
                retained = active(attempt, selected);
                if (retained) deadline = task;
            }
            if (!retained) task.cancel();
            scheduler.execute(() -> configure(attempt, selected));
        } catch (RuntimeException failure) {
            fail(attempt, "MSMP Scheduling Is Unavailable", true);
        }
    }

    private void configure(long attempt, Binding selected) {
        if (!active(attempt, selected)) return;
        try {
            InstanceApi.FilesApi files = InstanceApi.of(instance).files();
            if (!active(attempt, selected)) return;
            String type = files.getMetadata("type");
            if (!("LOCAL".equalsIgnoreCase(type) || "SSH".equalsIgnoreCase(type))) {
                fail(attempt, "This Backend Does Not Expose A Direct MSMP Endpoint. Use ReSync", true);
                return;
            }
            if (!files.supportsBoundedRead()) {
                fail(attempt, "Bounded MSMP Configuration Reading Is Unavailable", true);
                return;
            }
            String backendHost = files.getMetadata("host");
            CompletableFuture<RemoteFileSystemProvider.BoundedText> read = files.readBounded(Path.of(selected.path, "server.properties"), CONFIG_LIMIT);
            boolean retained;
            synchronized (this) {
                retained = active(attempt, selected);
                if (retained) configRead = read;
            }
            if (!retained) { read.cancel(true); return; }
            read.whenComplete((text, failure) -> {
                if (!active(attempt, selected)) return;
                synchronized (this) { if (configRead == read) configRead = null; }
                if (failure != null || text == null || text.truncated()) {
                    fail(attempt, "MSMP Configuration Could Not Be Read", false);
                    return;
                }
                try { open(attempt, selected, configuration(text.text(), type, backendHost)); }
                catch (IllegalArgumentException invalid) { fail(attempt, invalid.getMessage(), true); }
                catch (Exception invalid) { fail(attempt, "MSMP Configuration Is Invalid", true); }
            });
        } catch (RuntimeException failure) {
            fail(attempt, "MSMP Configuration Is Unavailable", false);
        }
    }

    private void open(long attempt, Binding selected, Configuration config) {
        if (!active(attempt, selected)) return;
        OwnedLease owner = new OwnedLease(this, attempt, selected);
        AsyncMSMPClient client = new AsyncMSMPClient(transport, scheduler,
                token -> WebSocketOptions.headers(Map.of("Authorization", "Bearer " + token)), () -> sessionCurrent(owner));
        owner.client = client;
        client.setContextId(instance.getInstanceId());
        synchronized (this) {
            if (!active(attempt, selected)) return;
            resident = owner;
            reason = "Connecting To MSMP";
        }
        publish();
        Async<Boolean> connection = client.connect(config.endpoint, config.port, config.token);
        connection.whenComplete((connected, failure) -> {
            if (!sessionCurrent(owner)) return;
            if (failure != null || !Boolean.TRUE.equals(connected)) { fail(attempt, "MSMP Could Not Connect. Check Its Configuration", false); return; }
            synchronized (this) {
                if (!sessionCurrent(owner)) return;
                phase = Status.AVAILABLE;
                reason = "MSMP Is Connected";
            }
            probe(owner, true, true);
            cancelDeadline(attempt);
        });
    }

    private void probe(OwnedLease owner, boolean rules, boolean settings) {
        if (!owner.current() || !rules && !settings) return;
        publish();
        if (rules) {
            request(owner, owner.client::getGameRules, values -> admitRules(owner, values), Capability.GAME_RULES).whenComplete((result, failure) -> {
                if (settings && owner.current()) request(owner, owner.client::getLiveServerSettings, values -> admitSettings(owner, values), Capability.LIVE_SETTINGS);
            });
        } else request(owner, owner.client::getLiveServerSettings, values -> admitSettings(owner, values), Capability.LIVE_SETTINGS);
    }

    private boolean active(long attempt, Binding selected) {
        return watching && generation == attempt && selected.current(instance);
    }

    private boolean sessionCurrent(OwnedLease owner) {
        return watching && generation == owner.generation && resident == owner && owner.binding.current(instance);
    }

    private Binding binding() {
        Instance.Binding catalog = instance.catalogBinding();
        return new Binding(catalog == null ? null : catalog.backend(), catalog == null ? "" : catalog.generation(),
                instance.getPath(), instance.getState(), operation(instance));
    }

    private void refresh() {
        Retirement retired = null;
        synchronized (this) {
            if (!watching) return;
            if (observed != null && !observed.current(instance)) {
                terminal = false;
                retryAt = 0;
                retired = retireLocked("Server Connection Changed. Reconnect Live Settings");
            } else if (resident != null && phase != Status.LOADING && !resident.client.isConnected()) {
                recoveryRevision++;
                retired = retireLocked("MSMP Connection Was Lost");
            }
        }
        if (retired != null) retire(retired);
    }

    private void fail(long attempt, String safeReason, boolean terminal) {
        Retirement retired;
        synchronized (this) {
            if (!watching || generation != attempt) return;
            this.terminal = terminal;
            retryAt = System.currentTimeMillis() + 5000;
            retired = retireLocked(safeReason);
        }
        retire(retired);
    }

    private Retirement retireLocked(String safeReason) {
        generation++;
        Retirement retired = new Retirement(resident, configRead, deadline, List.copyOf(pending));
        resident = null;
        configRead = null;
        deadline = null;
        pending.clear();
        Binding current = binding();
        if (!Objects.equals(observed, current)) recoveryRevision++;
        observed = current;
        recoveryKey = new RecoveryKey(current, recoveryRevision);
        phase = Status.UNAVAILABLE;
        reason = safeReason;
        return retired;
    }

    private void retire(Retirement retired) {
        if (retired.timer != null) retired.timer.cancel();
        if (retired.read != null) retired.read.cancel(true);
        for (Async<?> request : retired.requests) request.cancel();
        if (retired.owner != null) retired.owner.client.close();
        publish();
    }

    private void cancelDeadline(long attempt) {
        TaskScheduler.ScheduledTask timer;
        synchronized (this) {
            if (generation != attempt) return;
            timer = deadline;
            deadline = null;
        }
        if (timer != null) timer.cancel();
    }

    private void publish() {
        List<Consumer<String>> notify;
        synchronized (this) { notify = List.copyOf(listeners); }
        for (Consumer<String> listener : notify) {
            try { listener.accept(status()); }
            catch (RuntimeException ignored) { }
        }
    }

    @Override public Async<List<GameRuleValue>> gameRules() { return gameRules(lease()); }
    @Override public Async<List<LiveSettingValue>> liveSettings() { return liveSettings(lease()); }

    @Override
    public Async<List<GameRuleValue>> gameRules(Lease expected) {
        OwnedLease owner = owned(expected);
        if (owner == null) return unavailable();
        return request(owner, owner.client::getGameRules, values -> admitRules(owner, values), Capability.GAME_RULES);
    }

    @Override
    public Async<List<LiveSettingValue>> liveSettings(Lease expected) {
        OwnedLease owner = owned(expected);
        if (owner == null) return unavailable();
        return request(owner, owner.client::getLiveServerSettings, values -> admitSettings(owner, values), Capability.LIVE_SETTINGS);
    }

    @Override public Async<Void> setGameRule(String name, String value) { return setGameRule(name, value, lease()); }
    @Override public Async<Void> setLiveSetting(LiveSettingValue setting, String value) { return setLiveSetting(setting, value, lease()); }

    @Override
    public Async<Void> setGameRule(String name, String value, Lease expected) {
        OwnedLease owner = owned(expected);
        if (owner == null || !owner.rulesAvailability.available() || owner.rules.stream().noneMatch(rule -> rule.name().equals(name)) || !validValue(value)) return unavailable();
        return request(owner, () -> owner.client.setGameRule(name, value), ignored -> null, Capability.GAME_RULES);
    }

    @Override
    public Async<Void> setLiveSetting(LiveSettingValue setting, String value, Lease expected) {
        OwnedLease owner = owned(expected);
        if (owner == null || !owner.settingsAvailability.available() || setting == null || !(setting.key() instanceof SettingKey key) || key.owner != owner || !validValue(value)) return unavailable();
        SettingDescriptor target = owner.bindings.get(key.name);
        if (target == null) return unavailable();
        return request(owner, () -> owner.client.setLiveServerSetting(target.copy(), value), ignored -> null, Capability.LIVE_SETTINGS);
    }

    private OwnedLease owned(Lease expected) {
        return expected instanceof OwnedLease owner && owner.provider == this && owner.current() ? owner : null;
    }

    private <T, R> Async<R> request(OwnedLease owner, Supplier<Async<T>> operation, Function<T, R> admit, Capability capability) {
        Async<R> result = Async.pending();
        boolean probing;
        synchronized (this) {
            if (!owner.current() || pending.size() >= 32) return unavailable();
            probing = (capability == Capability.GAME_RULES ? owner.rulesAvailability : owner.settingsAvailability).status() == Status.LOADING;
            pending.add(result);
        }
        Async<T> source;
        try { source = operation.get(); }
        catch (RuntimeException failure) { source = Async.failed(failure); }
        Async<T> admittedSource = source;
        result.onCancel(admittedSource::cancel);
        admittedSource.whenComplete((value, failure) -> {
            synchronized (this) { pending.remove(result); }
            if (!owner.current()) { result.fail(new IllegalStateException("MSMP Connection Changed. Refresh Before Another Action")); return; }
            if (failure != null) {
                if (probing) markUnavailable(owner, capability, "MSMP Request Could Not Be Confirmed. Refresh Before Another Action");
                result.fail(new IllegalStateException("MSMP Request Could Not Be Confirmed. Refresh Before Another Action"));
                return;
            }
            try {
                R admitted = admit.apply(value);
                if (!owner.current()) result.fail(new IllegalStateException("MSMP Connection Changed. Refresh Before Another Action"));
                else result.complete(admitted);
            } catch (RuntimeException invalid) {
                if (probing) markUnavailable(owner, capability, "MSMP Returned Unavailable Settings");
                result.fail(new IllegalStateException("MSMP Returned Unavailable Settings"));
            }
        });
        return result;
    }

    private void markUnavailable(OwnedLease owner, Capability capability, String safeReason) {
        synchronized (this) {
            if (!sessionCurrent(owner) || (capability == Capability.GAME_RULES ? owner.rulesAvailability : owner.settingsAvailability).status() != Status.LOADING) return;
            Availability unavailable = new Availability(Status.UNAVAILABLE, safeReason);
            if (capability == Capability.GAME_RULES) {
                owner.rulesAvailability = unavailable;
                owner.rulesRetryAt = System.currentTimeMillis() + 5000;
            } else {
                owner.settingsAvailability = unavailable;
                owner.settingsRetryAt = System.currentTimeMillis() + 5000;
            }
        }
        publish();
    }

    private List<GameRuleValue> admitRules(OwnedLease owner, List<GameRule> values) {
        if (values == null || values.size() > ROW_LIMIT) throw new IllegalArgumentException();
        List<GameRuleValue> rows = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (GameRule value : values) {
            String name = text(value.name, 256);
            if (name.isBlank() || !names.add(name)) throw new IllegalArgumentException();
            rows.add(new GameRuleValue(name, text(value.value, 8192), text(value.type, 64)));
        }
        List<GameRuleValue> result = List.copyOf(rows);
        boolean changed;
        synchronized (this) {
            if (!owner.current()) throw new IllegalArgumentException();
            changed = owner.rulesAvailability.status() != Status.AVAILABLE;
            owner.rules = result;
            owner.rulesAvailability = new Availability(Status.AVAILABLE, "");
        }
        if (changed) publish();
        return result;
    }

    private List<LiveSettingValue> admitSettings(OwnedLease owner, List<LiveServerSetting> values) {
        if (values == null || values.size() > ROW_LIMIT) throw new IllegalArgumentException();
        List<LiveSettingValue> rows = new ArrayList<>();
        Map<String, SettingDescriptor> bindings = new HashMap<>();
        for (LiveServerSetting value : values) {
            String name = text(value.name, 256);
            String sensitive = name.toLowerCase(Locale.ROOT);
            if (sensitive.contains("secret") || sensitive.contains("token") || sensitive.contains("password")) continue;
            SettingDescriptor descriptor = new SettingDescriptor(name, text(value.description, 4096), text(value.value, 8192), text(value.type, 64),
                    text(value.getterMethod, 256), text(value.setterMethod, 256), text(value.setterParamName, 256));
            if (name.isBlank() || bindings.put(name, descriptor) != null) throw new IllegalArgumentException();
            List<Choice> choices = value.choices == null ? List.of() : value.choices.stream().map(choice -> new Choice(ServerLiveSettingsProvider.label(choice), choice)).toList();
            ValueSchema schema = new ValueSchema(choices.isEmpty() ? ValueSchema.of(descriptor.type).kind() : Kind.CHOICE, choices,
                    choices.isEmpty() ? value.minimum : null, choices.isEmpty() ? value.maximum : null);
            rows.add(new LiveSettingValue(new SettingKey(owner, name), name, ServerLiveSettingsProvider.label(name), descriptor.description, descriptor.value, descriptor.type, schema));
        }
        List<LiveSettingValue> result = List.copyOf(rows);
        boolean changed;
        synchronized (this) {
            if (!owner.current()) throw new IllegalArgumentException();
            changed = owner.settingsAvailability.status() != Status.AVAILABLE;
            owner.bindings = Map.copyOf(bindings);
            owner.settings = result;
            owner.settingsAvailability = new Availability(Status.AVAILABLE, "");
        }
        if (changed) publish();
        return result;
    }

    private static <T> Async<T> unavailable() { return Async.failed(new IllegalStateException("MSMP Live Settings Are Unavailable")); }
    private static boolean validValue(String value) { return value != null && value.length() <= 8192; }
    private static String text(String value, int limit) {
        String result = value == null ? "" : value;
        if (result.length() > limit) throw new IllegalArgumentException();
        return result;
    }

    private static Configuration configuration(String content, String type, String backendHost) throws Exception {
        Properties properties = new Properties();
        properties.load(new StringReader(content));
        if (!Boolean.parseBoolean(property(properties, "management-server-enabled", "management.server.enabled", "false"))) throw new IllegalArgumentException("MSMP Is Disabled In Server Properties");
        String token = property(properties, "management-server-secret", "management.server.secret", "");
        if (token.isBlank()) token = property(properties, "management-server-token", "management.server.token", "");
        if (token.isBlank() || token.length() > 512 || token.chars().anyMatch(Character::isISOControl)) throw new IllegalArgumentException("A Persistent MSMP Secret Is Required In Server Properties");
        String host = property(properties, "management-server-host", "management.server.host", "localhost").strip();
        boolean remote = "SSH".equalsIgnoreCase(type);
        boolean wildcard = host.isEmpty() || host.equals("0.0.0.0") || host.equals("::") || host.equals("[::]");
        if (remote && !wildcard && loopback(host)) throw new IllegalArgumentException("Remote MSMP Is Bound To Loopback. A Reachable TLS Endpoint Is Required");
        if (wildcard) host = remote ? backendHost : "127.0.0.1";
        if (host == null || host.isBlank() || host.length() > 253 || host.chars().anyMatch(character -> Character.isWhitespace(character) || Character.isISOControl(character))) throw new IllegalArgumentException("MSMP Host Is Unavailable");
        boolean tls = Boolean.parseBoolean(property(properties, "management-server-tls-enabled", "management.server.tls.enabled", "false"));
        if ((remote || !loopback(host)) && !tls) throw new IllegalArgumentException("Remote MSMP Requires TLS");
        int port;
        try { port = Integer.parseInt(property(properties, "management-server-port", "management.server.port", "25585")); }
        catch (NumberFormatException invalid) { throw new IllegalArgumentException("MSMP Port Is Invalid"); }
        if (port < 1 || port > 65535) throw new IllegalArgumentException("MSMP Port Is Invalid");
        String endpointHost = host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host;
        URI endpoint = new URI((tls ? "wss://" : "ws://") + endpointHost);
        if (endpoint.getHost() == null || endpoint.getUserInfo() != null || endpoint.getPort() >= 0 || !endpoint.getPath().isEmpty()
                || endpoint.getRawQuery() != null || endpoint.getRawFragment() != null) throw new IllegalArgumentException("MSMP Host Is Invalid");
        return new Configuration(endpoint.toString(), port, token);
    }

    private static String property(Properties properties, String primary, String alias, String fallback) {
        String value = properties.getProperty(primary);
        return value == null || value.isBlank() ? properties.getProperty(alias, fallback) : value;
    }

    private static boolean loopback(String host) {
        String value = host.toLowerCase(Locale.ROOT);
        if (value.equals("localhost") || value.equals("::1") || value.equals("[::1]") || value.equals("0:0:0:0:0:0:0:1") || value.equals("[0:0:0:0:0:0:0:1]")) return true;
        if (!value.matches("127(?:\\.[0-9]{1,3}){3}")) return false;
        for (String part : value.split("\\.")) if (Integer.parseInt(part) > 255) return false;
        return true;
    }

    private record RecoveryKey(Binding binding, long revision) {}

    private record Retirement(OwnedLease owner, CompletableFuture<?> read, TaskScheduler.ScheduledTask timer, List<Async<?>> requests) {}

    private static String operation(Instance instance) {
        InstanceOperation value = instance.getOperation();
        return value == null ? "" : value.id();
    }

    private record Binding(ServerBackend backend, String stamp, String path, InstanceState state, String operation) {
        private boolean current(Instance instance) {
            Instance.Binding catalog = instance.catalogBinding();
            return catalog != null && backend == catalog.backend() && stamp.equals(catalog.generation())
                    && Objects.equals(path, instance.getPath()) && state == instance.getState() && operation.equals(DesktopMsmpLiveSettingsProvider.operation(instance));
        }
    }

    private static final class Configuration {
        private final String endpoint;
        private final int port;
        private final String token;
        private Configuration(String endpoint, int port, String token) { this.endpoint = endpoint; this.port = port; this.token = token; }
    }

    private record SettingKey(OwnedLease owner, String name) {}

    private record SettingDescriptor(String name, String description, String value, String type, String getter, String setter, String parameter) {
        private LiveServerSetting copy() {
            LiveServerSetting result = new LiveServerSetting();
            result.name = name;
            result.description = description;
            result.value = value;
            result.type = type;
            result.getterMethod = getter;
            result.setterMethod = setter;
            result.setterParamName = parameter;
            return result;
        }
    }

    private static final class OwnedLease implements Lease {
        private final DesktopMsmpLiveSettingsProvider provider;
        private final long generation;
        private final Binding binding;
        private AsyncMSMPClient client;
        private volatile List<GameRuleValue> rules = List.of();
        private volatile List<LiveSettingValue> settings = List.of();
        private volatile Map<String, SettingDescriptor> bindings = Map.of();
        private long rulesRetryAt;
        private long settingsRetryAt;
        private volatile Availability rulesAvailability = new Availability(Status.LOADING, "Loading MSMP Game Rules");
        private volatile Availability settingsAvailability = new Availability(Status.LOADING, "Loading MSMP Live Settings");
        private OwnedLease(DesktopMsmpLiveSettingsProvider provider, long generation, Binding binding) { this.provider = provider; this.generation = generation; this.binding = binding; }
        @Override public boolean current() { return provider.sessionCurrent(this) && client != null && client.isConnected(); }
    }
}
