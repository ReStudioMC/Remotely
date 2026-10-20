package redxax.oxy.remotely.ui.settings.controllers;

import restudio.rescreen.platform.Async;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;

public class ServerLiveSettingsAuthority implements ServerLiveSettingsProvider {
    private final ServerLiveSettingsProvider primary;
    private final ServerLiveSettingsProvider fallback;
    private final View rules = new View(Capability.GAME_RULES);
    private final View settings = new View(Capability.LIVE_SETTINGS);
    private final List<Observer> observers = new ArrayList<>();
    private Subscription primarySubscription;
    private Subscription fallbackSubscription;
    private long generation;
    private boolean reconciling;
    private boolean dirty;
    private boolean notifyPending;
    private boolean reconnectPending;

    public ServerLiveSettingsAuthority(ServerLiveSettingsProvider primary, ServerLiveSettingsProvider fallback) {
        this.primary = Objects.requireNonNull(primary);
        this.fallback = Objects.requireNonNull(fallback);
    }

    @Override public ServerLiveSettingsProvider scope(Capability capability) { return view(Objects.requireNonNull(capability)); }
    @Override public String status() { return status(Capability.GAME_RULES) + ". " + status(Capability.LIVE_SETTINGS); }
    @Override public boolean connected() { return availability(Capability.GAME_RULES).available() || availability(Capability.LIVE_SETTINGS).available(); }
    @Override public synchronized Availability availability(Capability capability) { return selected(capability).availability; }
    @Override public void connect() {
        synchronized (this) {
            if (observers.isEmpty()) return;
            reconnectPending = true;
        }
        primary.connect();
        reconcile(false);
    }
    @Override public Subscription listenState(Runnable listener) { return observe(null, ignored -> listener.run()); }
    @Override public Subscription listenStatus(Consumer<String> listener) { return observe(null, listener); }
    @Override public Async<List<GameRuleValue>> gameRules() { return gameRules(view(Capability.GAME_RULES).lease()); }
    @Override public Async<List<GameRuleValue>> gameRules(Lease expected) { return request(Capability.GAME_RULES, expected, route -> route.source.gameRules(route.sourceLease)); }
    @Override public Async<Void> setGameRule(String name, String value) { return setGameRule(name, value, rules.lease()); }
    @Override public Async<Void> setGameRule(String name, String value, Lease expected) {
        return request(Capability.GAME_RULES, expected, route -> route.source.setGameRule(name, value, route.sourceLease));
    }
    @Override public Async<List<LiveSettingValue>> liveSettings() { return liveSettings(settings.lease()); }
    @Override public Async<List<LiveSettingValue>> liveSettings(Lease expected) {
        return request(Capability.LIVE_SETTINGS, expected, route -> route.source.liveSettings(route.sourceLease).thenApply(values -> values.stream()
                .map(value -> new LiveSettingValue(new SettingKey(route, value.key()), value.id(), value.name(), value.description(), value.value(), value.type(), value.schema())).toList()));
    }
    @Override public Async<Void> setLiveSetting(LiveSettingValue setting, String value) { return setLiveSetting(setting, value, settings.lease()); }
    @Override public Async<Void> setLiveSetting(LiveSettingValue setting, String value, Lease expected) {
        if (setting == null || !(setting.key() instanceof SettingKey key) || key.route != expected) return unavailable();
        return request(Capability.LIVE_SETTINGS, expected, route -> route.source.setLiveSetting(
                new LiveSettingValue(key.key, setting.id(), setting.name(), setting.description(), setting.value(), setting.type(), setting.schema()), value, route.sourceLease));
    }

    private View view(Capability capability) { return capability == Capability.GAME_RULES ? rules : settings; }
    private synchronized String status(Capability capability) { return selected(capability).availability.reason(); }

    private Selection selected(Capability capability) {
        Availability advertised = primary.availability(capability);
        if (advertised.status() != Status.UNAVAILABLE) return new Selection(primary, advertised);
        Availability alternative = fallback.availability(capability);
        return new Selection(fallback, alternative);
    }

    private Route route(Capability capability) {
        View view = view(capability);
        Selection selection = selected(capability);
        boolean active = observers.stream().anyMatch(observer -> observer.capability == null || observer.capability == capability);
        Lease sourceLease = selection.availability.available() && active ? selection.source.lease() : Lease.NONE;
        if (!sourceLease.current()) sourceLease = Lease.NONE;
        if (view.route != null && (sourceLease == Lease.NONE || view.route.source != selection.source || view.route.sourceLease != sourceLease)) {
            view.route.valid = false;
            view.route = null;
        }
        if (view.route == null && sourceLease != Lease.NONE) view.route = new Route(capability, selection.source, sourceLease);
        return view.route;
    }

    private <T> Async<T> request(Capability capability, Lease expected, Function<Route, Async<T>> dispatch) {
        Async<T> response;
        Route admitted;
        synchronized (this) {
            if (!(expected instanceof Route route) || route.authority != this || route.capability != capability || route(capability) != route) return unavailable();
            admitted = route;
        }
        try { response = dispatch.apply(admitted); }
        catch (RuntimeException failure) { return Async.failed(failure); }
        return response.thenCompose(value -> admitted.current() ? Async.completed(value) : unavailable());
    }

    private static <T> Async<T> unavailable() { return Async.failed(new IllegalStateException("Live Settings Source Changed Or Is Unavailable")); }

    private Subscription observe(Capability capability, Consumer<String> listener) {
        Observer observer = new Observer(capability, Objects.requireNonNull(listener));
        synchronized (this) {
            if (observers.isEmpty()) generation++;
            observers.add(observer);
        }
        reconcile(true);
        return () -> {
            Subscription closePrimary = null;
            Subscription closeFallback = null;
            synchronized (this) {
                if (!observers.remove(observer)) return;
                if (observers.isEmpty()) {
                    generation++;
                    invalidate(rules);
                    invalidate(settings);
                    closePrimary = primarySubscription;
                    closeFallback = fallbackSubscription;
                    primarySubscription = null;
                    fallbackSubscription = null;
                }
            }
            close(closeFallback);
            close(closePrimary);
            reconcile(false);
        };
    }

    private void invalidate(View view) {
        if (view.route != null) view.route.valid = false;
        view.route = null;
    }

    private boolean needsFallback() {
        for (Observer observer : observers) {
            if ((observer.capability == null || observer.capability == Capability.GAME_RULES) && primary.availability(Capability.GAME_RULES).status() == Status.UNAVAILABLE) return true;
            if ((observer.capability == null || observer.capability == Capability.LIVE_SETTINGS) && primary.availability(Capability.LIVE_SETTINGS).status() == Status.UNAVAILABLE) return true;
        }
        return false;
    }

    private boolean canReconnectFallback() {
        if (fallbackSubscription == null || !needsFallback()) return false;
        for (Observer observer : observers) {
            if ((observer.capability == null || observer.capability == Capability.GAME_RULES)
                    && primary.availability(Capability.GAME_RULES).status() == Status.UNAVAILABLE
                    && fallback.availability(Capability.GAME_RULES).status() == Status.LOADING) return false;
            if ((observer.capability == null || observer.capability == Capability.LIVE_SETTINGS)
                    && primary.availability(Capability.LIVE_SETTINGS).status() == Status.UNAVAILABLE
                    && fallback.availability(Capability.LIVE_SETTINGS).status() == Status.LOADING) return false;
        }
        return true;
    }

    private void reconcile(boolean notify) {
        synchronized (this) {
            dirty = true;
            notifyPending |= notify;
            if (reconciling) return;
            reconciling = true;
        }
        boolean attemptedFallback = false;
        Object attemptedRecoveryKey = null;
        try {
            while (true) {
                ServerLiveSettingsProvider subscribe = null;
                Subscription retire = null;
                boolean reconnect = false;
                Object reconnectKey = null;
                long owner;
                List<Observer> publish = List.of();
                synchronized (this) {
                    dirty = false;
                    owner = generation;
                    route(Capability.GAME_RULES);
                    route(Capability.LIVE_SETTINGS);
                    if (!observers.isEmpty() && primarySubscription == null) subscribe = primary;
                    else if (!observers.isEmpty() && needsFallback() && fallbackSubscription == null) subscribe = fallback;
                    else if (fallbackSubscription != null && !needsFallback()) {
                        retire = fallbackSubscription;
                        fallbackSubscription = null;
                    } else if (reconnectPending) {
                        reconnectPending = false;
                        Object currentKey = fallback.recoveryKey();
                        if (canReconnectFallback() && (!attemptedFallback || !Objects.equals(attemptedRecoveryKey, currentKey))) {
                            reconnect = true;
                            reconnectKey = currentKey;
                        }
                    } else if (notifyPending) {
                        notifyPending = false;
                        publish = List.copyOf(observers);
                    }
                }
                close(retire);
                if (subscribe != null) {
                    ServerLiveSettingsProvider source = subscribe;
                    Subscription subscription = source.listenStatus(ignored -> sourceChanged(owner));
                    boolean admitted;
                    synchronized (this) {
                        admitted = generation == owner && !observers.isEmpty() && (source == primary || needsFallback());
                        if (admitted) {
                            if (source == primary) primarySubscription = subscription;
                            else fallbackSubscription = subscription;
                        }
                        dirty = true;
                    }
                    if (!admitted) close(subscription);
                    else {
                        if (source == fallback) {
                            attemptedRecoveryKey = source.recoveryKey();
                            attemptedFallback = true;
                        }
                        source.connect();
                    }
                }
                if (reconnect) {
                    boolean admitted;
                    synchronized (this) {
                        admitted = generation == owner && canReconnectFallback();
                        if (admitted && !Objects.equals(reconnectKey, fallback.recoveryKey())) {
                            admitted = false;
                            reconnectPending = true;
                        }
                    }
                    if (admitted) {
                        attemptedRecoveryKey = reconnectKey;
                        attemptedFallback = true;
                        fallback.connect();
                    }
                }
                for (Observer observer : publish) {
                    String text;
                    synchronized (this) {
                        if (!observers.contains(observer)) continue;
                        text = observer.capability == null ? status() : status(observer.capability);
                    }
                    try { observer.listener.accept(text); }
                    catch (RuntimeException ignored) { }
                }
                synchronized (this) {
                    if (subscribe == null && retire == null && !reconnect && !dirty && !notifyPending && !reconnectPending) {
                        reconciling = false;
                        return;
                    }
                }
            }
        } catch (RuntimeException failure) {
            synchronized (this) { reconciling = false; }
            throw failure;
        }
    }

    private void sourceChanged(long owner) {
        synchronized (this) {
            if (generation != owner || observers.isEmpty()) return;
            reconnectPending = true;
        }
        reconcile(true);
    }

    private static void close(Subscription subscription) { if (subscription != null) subscription.close(); }

    private record Selection(ServerLiveSettingsProvider source, Availability availability) { }
    private static final class Observer {
        private final Capability capability;
        private final Consumer<String> listener;

        private Observer(Capability capability, Consumer<String> listener) {
            this.capability = capability;
            this.listener = listener;
        }
    }
    private record SettingKey(Route route, Object key) { }

    private final class Route implements Lease {
        private final ServerLiveSettingsAuthority authority = ServerLiveSettingsAuthority.this;
        private final Capability capability;
        private final ServerLiveSettingsProvider source;
        private final Lease sourceLease;
        private boolean valid = true;

        private Route(Capability capability, ServerLiveSettingsProvider source, Lease sourceLease) {
            this.capability = capability;
            this.source = source;
            this.sourceLease = sourceLease;
        }

        @Override public boolean current() {
            synchronized (authority) { return valid && route(capability) == this && sourceLease.current(); }
        }
    }

    private final class View implements ServerLiveSettingsProvider {
        private final Capability capability;
        private Route route;

        private View(Capability capability) { this.capability = capability; }
        @Override public String status() { return ServerLiveSettingsAuthority.this.status(capability); }
        @Override public boolean connected() { return availability(capability).available(); }
        @Override public Availability availability(Capability requested) {
            return requested == capability ? ServerLiveSettingsAuthority.this.availability(capability) : new Availability(Status.UNAVAILABLE, "This Settings Section Is Unavailable");
        }
        @Override public void connect() { ServerLiveSettingsAuthority.this.connect(); }
        @Override public Lease lease() {
            synchronized (ServerLiveSettingsAuthority.this) { Route current = route(capability); return current == null ? Lease.NONE : current; }
        }
        @Override public ServerLiveSettingsProvider scope(Capability requested) { return ServerLiveSettingsAuthority.this.scope(requested); }
        @Override public Subscription listenState(Runnable listener) { return observe(capability, ignored -> listener.run()); }
        @Override public Subscription listenStatus(Consumer<String> listener) { return observe(capability, listener); }
        @Override public Async<List<GameRuleValue>> gameRules() { return gameRules(lease()); }
        @Override public Async<List<GameRuleValue>> gameRules(Lease expected) { return capability == Capability.GAME_RULES ? ServerLiveSettingsAuthority.this.gameRules(expected) : unavailable(); }
        @Override public Async<Void> setGameRule(String name, String value) { return setGameRule(name, value, lease()); }
        @Override public Async<Void> setGameRule(String name, String value, Lease expected) { return capability == Capability.GAME_RULES ? ServerLiveSettingsAuthority.this.setGameRule(name, value, expected) : unavailable(); }
        @Override public Async<List<LiveSettingValue>> liveSettings() { return liveSettings(lease()); }
        @Override public Async<List<LiveSettingValue>> liveSettings(Lease expected) { return capability == Capability.LIVE_SETTINGS ? ServerLiveSettingsAuthority.this.liveSettings(expected) : unavailable(); }
        @Override public Async<Void> setLiveSetting(LiveSettingValue setting, String value) { return setLiveSetting(setting, value, lease()); }
        @Override public Async<Void> setLiveSetting(LiveSettingValue setting, String value, Lease expected) { return capability == Capability.LIVE_SETTINGS ? ServerLiveSettingsAuthority.this.setLiveSetting(setting, value, expected) : unavailable(); }
    }
}
