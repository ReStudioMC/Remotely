package redxax.oxy.remotely.ui.settings.controllers;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import redxax.oxy.remotely.data.flow.FlowManager;
import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import redxax.oxy.remotely.flow.data.FlowJson;
import redxax.oxy.remotely.util.TaskSchedulers;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.TaskScheduler;

import java.time.Duration;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.Predicate;

public class ReSyncServerLiveSettingsProvider implements ServerLiveSettingsProvider {
    private final FlowManager flowManager;
    private final Supplier<String> server;
    private final Predicate<FlowManager.ServerConnectionToken> admission;
    private final List<Consumer<String>> listeners = new ArrayList<>();
    private TaskScheduler.ScheduledTask poll;
    private FlowManager.ServerConnectionToken observed;
    private JsonObject capabilities;
    private String observedStatus;
    private OwnedLease residentLease;
    private ReSyncFlowClient watchSource;
    private AutoCloseable watch;

    public ReSyncServerLiveSettingsProvider(FlowManager flowManager, String serverId) {
        this(flowManager, () -> serverId);
    }

    public ReSyncServerLiveSettingsProvider(FlowManager flowManager, Supplier<String> server) {
        this(flowManager, server, ignored -> true);
    }

    public ReSyncServerLiveSettingsProvider(FlowManager flowManager, Supplier<String> server, Predicate<FlowManager.ServerConnectionToken> admission) {
        this.flowManager = flowManager;
        this.server = Objects.requireNonNull(server);
        this.admission = Objects.requireNonNull(admission);
    }

    private String serverId() { return server.get(); }

    @Override
    public String status() {
        Availability rules = availability(Capability.GAME_RULES);
        Availability settings = availability(Capability.LIVE_SETTINGS);
        return rules.available() || settings.available() ? "ReSync Is Connected" : rules.reason();
    }

    @Override
    public Availability availability(Capability capability) {
        Lease current = lease();
        if (!(current instanceof OwnedLease owned)) return new Availability(Status.UNAVAILABLE, "ReSync Is Not Connected");
        JsonObject advertised = owned.owner.source().getPlayerControlCapabilities();
        if (!owned.current()) return new Availability(Status.UNAVAILABLE, "ReSync Connection Changed");
        if (advertised == null) {
            boolean loading = System.nanoTime() - owned.createdAt < Duration.ofSeconds(5).toNanos();
            return new Availability(loading ? Status.LOADING : Status.UNAVAILABLE,
                    loading ? "ReSync Capabilities Are Loading" : "ReSync Capabilities Are Unavailable");
        }
        boolean available = supports(advertised, capability == Capability.GAME_RULES ? "gameRules" : "liveSettings");
        return new Availability(available ? Status.AVAILABLE : Status.UNAVAILABLE,
                available ? "ReSync Is Connected" : capability == Capability.GAME_RULES ? "Game Rules Are Unavailable Through ReSync" : "Live Settings Are Unavailable Through ReSync");
    }

    @Override public boolean connected() { return flowManager != null && serverId() != null && !serverId().isBlank() && admission.test(flowManager.currentServerConnectionToken(serverId())) && flowManager.isFlowClientConnected(serverId()); }

    @Override
    public void connect() {
        if (flowManager == null || serverId() == null || serverId().isBlank()) return;
        ReSyncFlowClient client = flowManager.ensureFlowClient(serverId());
        synchronized (this) {
            syncWatch(client);
            if (listeners.isEmpty() && client != null && client.isConnectedState()) client.requestPlayerControlCapabilities();
        }
    }

    @Override
    public Lease lease() {
        if (!connected()) return Lease.NONE;
        FlowManager.ServerConnectionToken owner = flowManager.captureServerConnectionToken(serverId());
        synchronized (this) {
            if (!flowManager.isCurrentServerConnection(owner)) return Lease.NONE;
            if (residentLease == null || !Objects.equals(residentLease.owner, owner)) residentLease = new OwnedLease(this, owner);
            return residentLease;
        }
    }

    @Override public Subscription listenState(Runnable listener) { return listenStatus(ignored -> listener.run()); }

    @Override
    public Subscription listenStatus(Consumer<String> listener) {
        boolean start = false;
        synchronized (this) {
            listeners.add(listener);
            if (poll == null && flowManager != null) {
                String selected = serverId();
                observed = selected == null || selected.isBlank() ? null : flowManager.currentServerConnectionToken(selected);
                capabilities = observed == null ? null : flowManager.getPlayerControlCapabilities(selected);
                observedStatus = status();
                poll = TaskSchedulers.current().scheduleAtFixedRate(this::refresh, Duration.ofSeconds(1), Duration.ofSeconds(1));
                start = true;
            }
        }
        if (start) connect();
        listener.accept(status());
        return () -> {
            synchronized (this) {
                listeners.remove(listener);
                if (listeners.isEmpty() && poll != null) {
                    poll.cancel();
                    poll = null;
                }
                if (listeners.isEmpty()) syncWatch(null);
            }
        };
    }

    private void syncWatch(ReSyncFlowClient source) {
        if (listeners.isEmpty()) source = null;
        if (source == watchSource) return;
        if (watch != null) {
            try { watch.close(); } catch (Exception ignored) { }
        }
        watchSource = source;
        watch = source == null ? null : source.watchServerSettings();
    }

    private void refresh() {
        String selected = serverId();
        FlowManager.ServerConnectionToken current = selected == null || selected.isBlank() ? null : flowManager.currentServerConnectionToken(selected);
        synchronized (this) {
            syncWatch(current == null || !connected() ? null : current.source());
        }
        JsonObject currentCapabilities = current == null ? null : flowManager.getPlayerControlCapabilities(selected);
        String currentStatus = status();
        List<Consumer<String>> notify;
        boolean changed;
        synchronized (this) {
            if (listeners.isEmpty()) return;
            changed = !Objects.equals(observed, current);
            if (!changed && capabilities == currentCapabilities && Objects.equals(observedStatus, currentStatus)) return;
            observed = current;
            capabilities = currentCapabilities;
            observedStatus = currentStatus;
            notify = List.copyOf(listeners);
        }
        if (changed && connected()) connect();
        for (Consumer<String> listener : notify) {
            try { listener.accept(currentStatus); }
            catch (RuntimeException ignored) { }
        }
    }

    @Override
    public Async<List<GameRuleValue>> gameRules() { return gameRules(lease()); }

    @Override
    public Async<List<GameRuleValue>> gameRules(Lease expected) {
        return request("gameRulesList", "gameRules", Map.of(), expected).thenApply(response -> objects(response, "rules").stream()
                .map(rule -> {
                    String key = FlowJson.string(rule, "key", "");
                    String type = FlowJson.string(rule, "type", "");
                    if (ValueSchema.of(type).kind() == Kind.TEXT) {
                        if (BOOLEAN_RULES.contains(key)) type = "boolean";
                        else if (INTEGER_RULES.contains(key)) type = "integer";
                    }
                    return new GameRuleValue(key, FlowJson.string(rule, "value", ""), type, schema(rule, type));
                }).toList());
    }

    @Override
    public Async<Void> setGameRule(String name, String value) {
        return setGameRule(name, value, lease());
    }

    @Override
    public Async<Void> setGameRule(String name, String value, Lease expected) {
        return request("gameRuleSet", "gameRules", Map.of("key", name, "value", value), expected).thenApply(ignored -> null);
    }

    @Override
    public Async<List<LiveSettingValue>> liveSettings() { return liveSettings(lease()); }

    @Override
    public Async<List<LiveSettingValue>> liveSettings(Lease expected) {
        return request("liveSettingsList", "liveSettings", Map.of(), expected).thenApply(response -> objects(response, "settings").stream().map(setting -> {
            String key = FlowJson.string(setting, "key", "");
            String value = FlowJson.string(setting, "value", "");
            String type = FlowJson.string(setting, "type", "");
            String name = FlowJson.string(setting, "name", "");
            String description = FlowJson.string(setting, "description", "");
            ValueSchema schema = schema(setting, type);
            if (name.isBlank()) name = switch (key) {
                case "difficulty" -> "World Difficulty";
                case "time" -> "World Time";
                case "storm" -> "Rain";
                case "thundering" -> "Thunder";
                default -> ServerLiveSettingsProvider.label(key);
            };
            if (description.isBlank()) description = switch (key) {
                case "difficulty" -> "Controls Mob Strength, Damage, And Hunger In The Default World.";
                case "time" -> "Sets The Default World's Time In Ticks. 1000 Is Morning And 13000 Is Night.";
                case "storm" -> "Starts Or Stops Rain In The Default World.";
                case "thundering" -> "Enables Or Disables Thunder In The Default World.";
                default -> "";
            };
            if (key.equals("difficulty") && schema.kind() == Kind.TEXT) schema = new ValueSchema(Kind.CHOICE, List.of(
                    new Choice("Peaceful", "peaceful"), new Choice("Easy", "easy"), new Choice("Normal", "normal"), new Choice("Hard", "hard")), null, null);
            return new LiveSettingValue(key, key, name, description, value, type, schema);
        }).toList());
    }

    @Override
    public Async<Void> setLiveSetting(LiveSettingValue setting, String value) {
        return setLiveSetting(setting, value, lease());
    }

    @Override
    public Async<Void> setLiveSetting(LiveSettingValue setting, String value, Lease expected) {
        if (setting == null || !(setting.key() instanceof String key)) return Async.failed(new IllegalArgumentException("Live Setting Is Unavailable"));
        return request("liveSettingSet", "liveSettings", Map.of("key", key, "value", value), expected).thenApply(ignored -> null);
    }

    private Async<JsonObject> request(String action, String capability, Map<String, Object> payload, Lease expected) {
        if (!(expected instanceof OwnedLease lease) || lease.provider != this) return Async.failed(new IllegalStateException("Live Settings Connection Is Unavailable"));
        FlowManager.ServerConnectionToken owner = lease.owner;
        List<Async<JsonObject>> admitted = new ArrayList<>(1);
        boolean current = flowManager.runIfCurrentServerConnection(owner, () -> {
            JsonObject advertised = owner.source().getPlayerControlCapabilities();
            if (advertised == null) admitted.add(Async.failed(new IllegalStateException("ReSync Capabilities Are Loading")));
            else if (!supports(advertised, capability)) admitted.add(Async.failed(new IllegalStateException(capability.equals("gameRules") ? "Game Rules Are Unavailable Through ReSync" : "Live Settings Are Unavailable Through ReSync")));
            else admitted.add(owner.source().requestPlayerControl(action, null, payload));
        });
        if (!current || admitted.isEmpty()) return Async.failed(new IllegalStateException("ReSync Connection Changed Before The Request"));
        return admitted.getFirst().thenCompose(response -> {
            if (!flowManager.isCurrentServerConnection(owner)) return Async.failed(new IllegalStateException("ReSync Connection Changed During The Request"));
            if (FlowJson.bool(response, "success", false)) return Async.completed(response);
            String reason = FlowJson.string(response, "reason", "");
            return Async.failed(new IllegalStateException(reason.isBlank() ? "ReSync Live Settings Request Failed" : reason));
        });
    }

    private static final class OwnedLease implements Lease {
        private final ReSyncServerLiveSettingsProvider provider;
        private final FlowManager.ServerConnectionToken owner;
        private final long createdAt = System.nanoTime();

        private OwnedLease(ReSyncServerLiveSettingsProvider provider, FlowManager.ServerConnectionToken owner) {
            this.provider = provider;
            this.owner = owner;
        }

        public boolean current() { return provider.admission.test(owner) && provider.flowManager.isCurrentServerConnection(owner); }
    }

    private static final Set<String> BOOLEAN_RULES = Set.of(
            "announceAdvancements", "commandBlockOutput", "disableElytraMovementCheck", "disableRaids", "doDaylightCycle", "doEntityDrops",
            "doFireTick", "doImmediateRespawn", "doInsomnia", "doLimitedCrafting", "doMobLoot", "doMobSpawning", "doPatrolSpawning",
            "doTileDrops", "doTraderSpawning", "doVinesSpread", "doWardenSpawning", "doWeatherCycle", "drowningDamage", "fallDamage",
            "fireDamage", "forgiveDeadPlayers", "freezeDamage", "globalSoundEvents", "keepInventory", "lavaSourceConversion", "logAdminCommands",
            "mobGriefing", "naturalRegeneration", "reducedDebugInfo", "sendCommandFeedback", "showDeathMessages", "spectatorsGenerateChunks",
            "universalAnger", "waterSourceConversion", "blockExplosionDropDecay", "mobExplosionDropDecay", "tntExplosionDropDecay");
    private static final Set<String> INTEGER_RULES = Set.of("randomTickSpeed", "spawnRadius", "maxEntityCramming", "maxCommandChainLength",
            "maxCommandForkCount", "playersSleepingPercentage", "snowAccumulationHeight", "commandModificationBlockLimit");

    private static ValueSchema schema(JsonObject setting, String type) {
        List<Choice> choices = new ArrayList<>();
        for (JsonElement option : FlowJson.array(setting, "options")) {
            if (choices.size() >= 128) throw new IllegalArgumentException("Setting Choices Exceed Their Limit");
            if (option.isJsonPrimitive()) choices.add(new Choice(ServerLiveSettingsProvider.label(option.getAsString()), option.getAsString()));
            else if (option.isJsonObject()) {
                String value = FlowJson.string(option.getAsJsonObject(), "value", "");
                choices.add(new Choice(FlowJson.string(option.getAsJsonObject(), "name", ServerLiveSettingsProvider.label(value)), value));
            } else throw new IllegalArgumentException("Setting Choice Is Invalid");
        }
        return new ValueSchema(choices.isEmpty() ? ValueSchema.of(type).kind() : Kind.CHOICE, choices,
                choices.isEmpty() ? bound(setting, "minimum") : null,
                choices.isEmpty() ? bound(setting, "maximum") : null);
    }

    private static BigDecimal bound(JsonObject setting, String name) {
        if (!setting.has(name)) return null;
        JsonElement value = setting.get(name);
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) throw new IllegalArgumentException("Setting Range Is Invalid");
        return ValueSchema.number(value.getAsString());
    }

    private static boolean supports(JsonObject capabilities, String operation) {
        for (JsonElement value : FlowJson.array(capabilities, "operations")) {
            if (value.isJsonPrimitive() && operation.equals(value.getAsString())) return true;
        }
        return false;
    }

    private static List<JsonObject> objects(JsonObject response, String key) {
        List<JsonObject> values = new ArrayList<>();
        for (JsonElement value : FlowJson.array(response, key)) {
            if (values.size() >= 4096) throw new IllegalStateException("Live Settings Exceed Their Limit");
            if (value.isJsonObject()) values.add(value.getAsJsonObject());
        }
        return List.copyOf(values);
    }
}
