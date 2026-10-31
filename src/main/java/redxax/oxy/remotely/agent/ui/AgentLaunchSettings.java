package redxax.oxy.remotely.agent.ui;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import redxax.oxy.remotely.agent.AgentProfile;
import redxax.oxy.remotely.agent.AgentSession;
import redxax.oxy.remotely.agent.AgentToggles;
import redxax.oxy.remotely.agent.catalog.AgentDirectory;
import redxax.oxy.remotely.agent.catalog.AgentIntegration;
import redxax.oxy.remotely.agent.catalog.AgentLaunch;
import redxax.oxy.remotely.agent.transport.AgentControls;
import redxax.oxy.remotely.config.RemotelyConfigStore;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.platform.Sha256;

import java.nio.charset.StandardCharsets;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.TreeMap;
import java.util.function.Consumer;

public final class AgentLaunchSettings implements AgentDirectory.Store {
    private static final Set<String> SENSITIVE_WORDS = Set.of("key", "keys", "keymaterial", "accesskey", "signingkey", "encryptionkey", "apikey",
            "privatekey", "publickey", "sessionkey", "secret", "secrets", "password", "passwords", "passphrase", "token", "tokens",
            "credential", "credentials", "auth", "oauth", "authorization", "authentication", "authenticate", "bearer", "signing", "encryption");

    private static final String LEGACY_KEY = "remotely.agent.launch.v1";
    private static final String KEY = "remotely.agent.profiles.v2";
    private final RemotelyConfigStore config;
    private final Consumer<Runnable> worker;
    private final Object workLock = new Object();
    private Async<AgentDirectory.Stored> loading;
    private AgentDirectory.Stored resident;
    private record Published(AgentDirectory.Stored stored, Map<String, SavedChoices> choices, Map<String, SavedControls> controls,
                             AgentSession.SendMode mode) { }
    private volatile Published published;
    private String encoded;
    private JsonObject original = new JsonObject();
    private final Map<String, JsonObject> originals = new LinkedHashMap<>();
    private final List<JsonElement> rejected = new ArrayList<>();
    private final Map<String, Map<String, AgentDirectory.Preference>> preferences = new LinkedHashMap<>();
    private record SavedChoices(AgentProfile profile, Map<String, AgentDirectory.Preference> values) { }
    private record SavedControls(AgentProfile profile, AgentControls.View view) { }
    private final Map<String, AgentControls.View> metadata = new LinkedHashMap<>();
    private AgentSession.SendMode sendMode = AgentSession.SendMode.STEER;
    private volatile AgentDirectory directory;
    private record CommandView(AgentProfile profile, Command command) { }
    private volatile CommandView commandView;

    public AgentLaunchSettings(RemotelyConfigStore config) {
        this(config, Runnable::run);
    }

    public AgentLaunchSettings(RemotelyConfigStore config, TaskScheduler scheduler) {
        this(config, scheduler::execute);
    }

    private AgentLaunchSettings(RemotelyConfigStore config, Consumer<Runnable> worker) {
        this.config = Objects.requireNonNull(config, "config");
        this.worker = Objects.requireNonNull(worker, "worker");
    }

    public synchronized void bind(AgentDirectory value) {
        if (directory != null && directory != value) throw new IllegalStateException("Agent Profile Store Already Has An Owner");
        directory = Objects.requireNonNull(value, "directory");
    }

    @Override public Async<AgentDirectory.Stored> load() {
        Async<AgentDirectory.Stored> result = Async.pending();
        synchronized (this) {
            if (loading != null && !loading.isDone()) return loading;
            Published snapshot = published;
            if (snapshot != null) return Async.completed(snapshot.stored());
            if (loading != null) return loading;
            loading = result;
        }
        try {
            worker.accept(() -> {
                try {
                    AgentDirectory.Stored value;
                    synchronized (workLock) {
                        value = read();
                        resident = value;
                        publishChoices();
                    }
                    result.complete(value);
                } catch (RuntimeException failure) { result.fail(failure); }
            });
        } catch (RuntimeException failure) { result.fail(failure); }
        return result;
    }

    @Override public Async<AgentDirectory.Stored> save(String expectedRevision, AgentDirectory.Stored next) {
        Async<AgentDirectory.Stored> result = Async.pending();
        try {
            worker.accept(() -> {
                try {
                    synchronized (workLock) {
                        if (resident == null || !resident.revision().equals(expectedRevision)) throw new IllegalStateException("Agent Profiles Changed Before Saving");
                        String current = config.get(KEY, null);
                        if (!Objects.equals(current, encoded)) throw new IllegalStateException("Agent Settings Changed Outside This Workspace. Reopen Agents Before Saving");
                        JsonObject document = encode(next);
                        String body = document.toString();
                        if (body.length() > 1048576) throw new IllegalArgumentException("Saved Agent Profiles Exceed Their Limit");
                        config.commit(KEY, current, body);
                        original = document;
                        rejected.clear();
                        encoded = body;
                        preferences.keySet().removeIf(id -> next.profiles().stream().noneMatch(profile -> profile.id().equals(id)
                                && resident.profiles().stream().anyMatch(previous -> same(previous, profile))));
                        metadata.keySet().removeIf(id -> next.profiles().stream().noneMatch(profile -> profile.id().equals(id)
                                && resident.profiles().stream().anyMatch(previous -> same(previous, profile))));
                        resident = next;
                        publishChoices();
                    }
                    result.complete(next);
                } catch (RuntimeException failure) { result.fail(failure); }
            });
        } catch (RuntimeException failure) { result.fail(failure); }
        return result;
    }

    @Override public Map<String, AgentDirectory.Preference> preferences(AgentProfile captured) {
        Published snapshot = published;
        SavedChoices choices = snapshot == null ? null : snapshot.choices().get(captured.id());
        return choices != null && same(choices.profile(), captured) ? choices.values() : Map.of();
    }

    private void publishChoices() {
        Map<String, SavedChoices> next = new LinkedHashMap<>();
        if (resident != null) resident.profiles().forEach(profile -> next.put(profile.id(), new SavedChoices(profile, preferences.getOrDefault(profile.id(), Map.of()))));
        Map<String, SavedControls> controls = new LinkedHashMap<>();
        if (resident != null) resident.profiles().forEach(profile -> {
            AgentControls.View view = metadata.get(profile.id());
            if (view != null) controls.put(profile.id(), new SavedControls(profile, selectedControls(view, preferences.getOrDefault(profile.id(), Map.of()))));
        });
        published = new Published(resident, Map.copyOf(next), Map.copyOf(controls), sendMode);
    }

    @Override public AgentControls.View cachedControls(AgentProfile captured) {
        Published snapshot = published;
        SavedControls saved = snapshot == null ? null : snapshot.controls().get(captured.id());
        return saved != null && same(saved.profile(), captured) ? saved.view() : null;
    }

    @Override public Async<Void> rememberControls(AgentProfile captured, AgentControls.View controls) {
        AgentControls.View admitted;
        try { admitted = metadata(controls); }
        catch (RuntimeException failure) { return Async.failed(failure); }
        if (admitted == null || !controls.connected()) return Async.completed(null);
        Async<Void> result = Async.pending();
        try {
            worker.accept(() -> {
                try {
                    synchronized (workLock) {
                        if (!current(captured)) throw new IllegalStateException("The Saved Agent Profile Changed");
                        if (!admitted.equals(metadata.get(captured.id()))) {
                            String current = config.get(KEY, null);
                            if (!Objects.equals(current, encoded)) throw new IllegalStateException("Agent Settings Changed Before Saving Controls");
                            JsonObject document = encode(resident);
                            for (JsonElement entry : document.getAsJsonArray("profiles")) {
                                JsonObject profile = entry.getAsJsonObject();
                                if (captured.id().equals(string(profile, "id", ""))) {
                                    profile.add("controls", controlsJson(admitted));
                                    profile.addProperty("controlsStamp", metadataStamp(captured));
                                }
                            }
                            String body = document.toString();
                            if (body.length() > 1048576) throw new IllegalArgumentException("Saved Agent Profiles Exceed Their Limit");
                            config.commit(KEY, current, body);
                            original = document;
                            encoded = body;
                            metadata.put(captured.id(), admitted);
                            publishChoices();
                        }
                    }
                    result.complete(null);
                } catch (RuntimeException failure) { result.fail(failure); }
            });
        } catch (RuntimeException failure) { result.fail(failure); }
        return result;
    }

    private static String metadataStamp(AgentProfile profile) {
        AgentLaunch launch = profile.launch();
        String value = new GsonBuilder().create().toJson(List.of(profile.id(), profile.agentId(), launch.executable(), launch.arguments(), launch.directory(),
                launch.allowDraft(), new TreeMap<>(launch.environment()), profile.integrations().stream().map(integration -> List.of(integration.id(), integration.title(),
                        integration.transport().name(), integration.endpoint(), integration.arguments(), integration.enabled())).toList()));
        return Sha256.hex(value.getBytes(StandardCharsets.UTF_8));
    }

    private static AgentControls.View selectedControls(AgentControls.View view, Map<String, AgentDirectory.Preference> choices) {
        AgentControls.Selector models = selected(view, "model", "model", "select", "Model", view.models(), choices);
        AgentControls.Selector modes = selected(view, "mode", "mode", "select", "Mode", view.modes(), choices);
        List<AgentControls.Config> configs = view.configs().stream().map(config -> {
            AgentControls.Selector value = selected(view, "config:" + config.id(), config.category(), config.type(), config.name(),
                    new AgentControls.Selector(config.type().equals("boolean") ? Boolean.toString(config.currentBoolean()) : config.currentValue(), config.options(), false, ""), choices);
            return new AgentControls.Config(config.id(), config.name(), config.description(), config.category(), config.type(),
                    config.type().equals("boolean") ? config.currentValue() : value.current(), config.type().equals("boolean") ? Boolean.parseBoolean(value.current()) : config.currentBoolean(), config.options(), false, config.detail());
        }).toList();
        return new AgentControls.View(0, view.identity(), view.authentication(), List.of(), models, modes, configs, view.commands(), List.of(), false, view.detail());
    }

    private static AgentControls.Selector selected(AgentControls.View view, String id, String category, String type, String name,
                                                   AgentControls.Selector selector, Map<String, AgentDirectory.Preference> choices) {
        AgentDirectory.Preference choice = choices.get(id);
        String schema = new GsonBuilder().create().toJson(List.of(view.identity().name(), view.identity().version(), id, category, type, name,
                selector.options().stream().map(option -> List.of(option.id(), option.name(), option.group())).toList()));
        return new AgentControls.Selector(choice != null && choice.schema().equals(schema) ? choice.value() : selector.current(), selector.options(), false, "Available After Startup");
    }

    private static JsonElement controlsJson(AgentControls.View view) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("identity", List.of(view.identity().name(), view.identity().title(), view.identity().version()));
        value.put("models", selectorJson(view.models()));
        value.put("modes", selectorJson(view.modes()));
        value.put("configs", view.configs().stream().map(config -> Map.of("id", config.id(), "name", config.name(), "category", config.category(),
                "type", config.type(), "value", config.currentValue(), "enabled", config.currentBoolean(), "options", selectorJson(new AgentControls.Selector(config.currentValue(), config.options(), false, "")))).toList());
        value.put("commands", view.commands().stream().map(AgentControls.Command::name).toList());
        return new GsonBuilder().create().toJsonTree(value);
    }

    private static Map<String, Object> selectorJson(AgentControls.Selector selector) {
        return Map.of("current", selector.current(), "options", selector.options().stream().map(option -> List.of(option.id(), option.name(), option.group())).toList());
    }

    private static AgentControls.View readMetadata(JsonObject value) {
        JsonArray identity = value.getAsJsonArray("identity");
        if (identity.size() != 3) throw new IllegalArgumentException("Saved Agent Identity Is Invalid");
        JsonArray configs = value.getAsJsonArray("configs");
        JsonArray commands = value.getAsJsonArray("commands");
        if (configs.size() > 128 || commands.size() > 128) throw new IllegalArgumentException("Saved Agent Controls Exceed Their Limit");
        List<AgentControls.Config> entries = new ArrayList<>();
        for (JsonElement entry : configs) {
            JsonObject config = entry.getAsJsonObject();
            entries.add(new AgentControls.Config(string(config, "id", ""), string(config, "name", ""), "", string(config, "category", ""),
                    string(config, "type", ""), string(config, "value", ""), bool(config, "enabled"), readSelector(config.getAsJsonObject("options")).options(), false, "Available After Startup"));
        }
        List<AgentControls.Command> actions = new ArrayList<>();
        for (JsonElement command : commands) actions.add(new AgentControls.Command(command.getAsString(), "", ""));
        return metadata(new AgentControls.View(0, new AgentControls.Identity(identity.get(0).getAsString(), identity.get(1).getAsString(), identity.get(2).getAsString()),
                AgentControls.Authentication.UNKNOWN, List.of(), readSelector(value.getAsJsonObject("models")), readSelector(value.getAsJsonObject("modes")), entries, actions, List.of(), false, "Saved Agent Controls. Starting Up"));
    }

    private static AgentControls.Selector readSelector(JsonObject value) {
        JsonArray options = value.getAsJsonArray("options");
        if (options.size() > 256) throw new IllegalArgumentException("Saved Agent Choices Exceed Their Limit");
        List<AgentControls.Choice> choices = new ArrayList<>();
        Set<String> ids = new LinkedHashSet<>();
        for (JsonElement entry : options) {
            JsonArray option = entry.getAsJsonArray();
            if (option.size() != 3 || !ids.add(option.get(0).getAsString())) throw new IllegalArgumentException("Saved Agent Choice Is Invalid");
            choices.add(new AgentControls.Choice(option.get(0).getAsString(), option.get(1).getAsString(), "", option.get(2).getAsString()));
        }
        return new AgentControls.Selector(string(value, "current", ""), choices, false, "Available After Startup");
    }

    private static AgentControls.View metadata(AgentControls.View view) {
        if (view == null || !safeMetadata(view.identity().name(), view.identity().title(), view.identity().version())) return null;
        if (view.configs().size() > 128 || view.commands().size() > 128) return null;
        List<AgentControls.Config> configs = new ArrayList<>();
        for (AgentControls.Config config : view.configs()) {
            if (!Set.of("select", "boolean").contains(config.type()) || !safeMetadata(config.id(), config.name(), config.category(), config.type(), config.currentValue())) continue;
            AgentControls.Selector options = metadata(new AgentControls.Selector(config.currentValue(), config.options(), false, ""));
            configs.add(new AgentControls.Config(config.id(), config.name(), "", config.category(), config.type(), options.current(),
                    config.currentBoolean(), options.options(), false, "Available After Startup"));
        }
        List<AgentControls.Command> commands = view.commands().stream().filter(command -> safeMetadata(command.name())).map(command -> new AgentControls.Command(command.name(), "", "")).toList();
        return new AgentControls.View(0, view.identity(), AgentControls.Authentication.UNKNOWN, List.of(), metadata(view.models()),
                metadata(view.modes()), configs, commands, List.of(), false, "Saved Agent Controls. Starting Up");
    }

    private static AgentControls.Selector metadata(AgentControls.Selector selector) {
        if (selector == null || selector.options().size() > 256 || !safeMetadata(selector.current())) return AgentControls.Selector.unavailable("Available After Startup");
        List<AgentControls.Choice> options = selector.options().stream().filter(option -> safeMetadata(option.id(), option.name(), option.group()))
                .map(option -> new AgentControls.Choice(option.id(), option.name(), "", option.group())).toList();
        String current = options.stream().anyMatch(option -> option.id().equals(selector.current())) ? selector.current() : "";
        return new AgentControls.Selector(current, options, false, "Available After Startup");
    }

    @Override public AgentSession.SendMode sendMode() {
        Published snapshot = published;
        return snapshot == null ? AgentSession.SendMode.STEER : snapshot.mode();
    }

    @Override public Async<Void> rememberSendMode(AgentSession.SendMode mode) {
        Objects.requireNonNull(mode, "mode");
        Async<Void> result = Async.pending();
        try {
            worker.accept(() -> {
                try {
                    synchronized (workLock) {
                        if (resident == null) throw new IllegalStateException("Agent Settings Are Still Loading");
                        if (sendMode != mode) {
                            String current = config.get(KEY, null);
                            if (!Objects.equals(current, encoded)) throw new IllegalStateException("Agent Settings Changed Before Saving Send Mode");
                            JsonObject document = encode(resident);
                            document.addProperty("sendMode", mode.name());
                            String body = document.toString();
                            if (body.length() > 1048576) throw new IllegalArgumentException("Saved Agent Profiles Exceed Their Limit");
                            config.commit(KEY, current, body);
                            original = document;
                            encoded = body;
                            sendMode = mode;
                            publishChoices();
                        }
                    }
                    result.complete(null);
                } catch (RuntimeException failure) { result.fail(failure); }
            });
        } catch (RuntimeException failure) { result.fail(failure); }
        return result;
    }

    @Override public Async<Void> remember(AgentProfile captured, AgentDirectory.Preference preference) {
        Async<Void> result = Async.pending();
        try {
            worker.accept(() -> {
                try {
                    synchronized (workLock) { rememberNow(captured, preference); }
                    result.complete(null);
                } catch (RuntimeException failure) { result.fail(failure); }
            });
        } catch (RuntimeException failure) { result.fail(failure); }
        return result;
    }

    private void rememberNow(AgentProfile captured, AgentDirectory.Preference preference) {
        if (!current(captured)) throw new IllegalStateException("The Saved Agent Profile Changed");
        AgentDirectory.Preference admitted = admitPreference(preference);
        if (admitted == null) throw new IllegalArgumentException("This Agent Choice Cannot Be Saved Safely");
        preference = admitted;
        Map<String, AgentDirectory.Preference> values = new LinkedHashMap<>(preferences.getOrDefault(captured.id(), Map.of()));
        if (preference.equals(values.get(preference.id()))) return;
        if (!values.containsKey(preference.id()) && values.size() >= 128) throw new IllegalArgumentException("Too Many Saved Agent Choices");
        String current = config.get(KEY, null);
        if (!Objects.equals(current, encoded)) throw new IllegalStateException("Agent Settings Changed Before Saving The Choice");
        values.put(preference.id(), preference);
        JsonObject document = encode(resident);
        for (JsonElement entry : document.getAsJsonArray("profiles")) {
            JsonObject profile = entry.getAsJsonObject();
            if (captured.id().equals(string(profile, "id", ""))) profile.add("choices", choices(values));
        }
        String body = document.toString();
        if (body.length() > 1048576) throw new IllegalArgumentException("Saved Agent Profiles Exceed Their Limit");
        config.commit(KEY, current, body);
        original = document;
        encoded = body;
        preferences.put(captured.id(), Map.copyOf(values));
        publishChoices();
    }

    private boolean current(AgentProfile captured) {
        return resident != null && resident.profiles().stream().anyMatch(profile -> same(profile, captured));
    }

    private static boolean same(AgentProfile first, AgentProfile second) {
        return first.id().equals(second.id()) && first.agentId().equals(second.agentId()) && first.launch().equals(second.launch())
                && first.integrations().equals(second.integrations());
    }

    private static JsonObject choices(Map<String, AgentDirectory.Preference> values) {
        JsonObject result = new JsonObject();
        values.forEach((id, value) -> {
            JsonObject item = new JsonObject();
            item.addProperty("schema", value.schema());
            item.addProperty("value", value.value());
            result.add(id, item);
        });
        return result;
    }

    private static AgentDirectory.Preference admitPreference(AgentDirectory.Preference preference) {
        JsonElement parsed = JsonParser.parseString(preference.schema());
        if (!parsed.isJsonArray() || parsed.getAsJsonArray().size() != 7) return null;
        JsonArray schema = parsed.getAsJsonArray();
        String[] fields = new String[6];
        JsonArray canonical = new JsonArray();
        for (int index = 0; index < fields.length; index++) {
            JsonElement field = schema.get(index);
            if (!field.isJsonPrimitive() || !field.getAsJsonPrimitive().isString()) return null;
            fields[index] = field.getAsString();
            canonical.add(fields[index]);
        }
        if (!preference.id().equals(fields[2]) || !safeMetadata(fields) || !Set.of("select", "boolean").contains(fields[4])) return null;
        if (!schema.get(6).isJsonArray() || schema.get(6).getAsJsonArray().size() > 256) return null;
        JsonArray options = new JsonArray();
        Set<String> ids = new LinkedHashSet<>();
        for (JsonElement option : schema.get(6).getAsJsonArray()) {
            JsonArray admitted = new JsonArray();
            String[] values = new String[3];
            if (option.isJsonObject()) {
                JsonObject legacy = option.getAsJsonObject();
                if (legacy.size() > 4 || !Set.of("id", "name", "description", "group").containsAll(legacy.keySet())) return null;
                values[0] = string(legacy, "id", "");
                values[1] = string(legacy, "name", "");
                values[2] = string(legacy, "group", "");
                if (legacy.has("description") && string(legacy, "description", "").length() > 4096) return null;
            } else if (option.isJsonArray() && option.getAsJsonArray().size() == 3) {
                for (int index = 0; index < values.length; index++) {
                    JsonElement field = option.getAsJsonArray().get(index);
                    if (!field.isJsonPrimitive() || !field.getAsJsonPrimitive().isString()) return null;
                    values[index] = field.getAsString();
                }
            } else return null;
            if (values[0].isBlank() || !ids.add(values[0]) || !safeMetadata(values)) return null;
            for (String value : values) admitted.add(value);
            options.add(admitted);
        }
        if (fields[4].equals("boolean") ? options.size() != 0 || !Set.of("true", "false").contains(preference.value()) : !ids.contains(preference.value())) return null;
        canonical.add(options);
        return new AgentDirectory.Preference(preference.id(), new GsonBuilder().create().toJson(canonical), preference.value());
    }

    static boolean safeMetadata(String... values) {
        for (String value : values) {
            if (value == null || value.length() > 4096) return false;
            String normalized = value.replaceAll("([A-Z]+)([A-Z][a-z])", "$1 $2").replaceAll("([a-z0-9])([A-Z])", "$1 $2")
                    .toLowerCase(Locale.ROOT);
            for (String word : normalized.split("[^a-z0-9]+")) {
                if (SENSITIVE_WORDS.contains(word) || word.endsWith("key") || word.contains("keymaterial") || word.contains("secret")
                        || word.contains("password") || word.contains("credential") || word.contains("token") || word.contains("auth")) return false;
            }
        }
        return true;
    }

    private void readChoices(AgentProfile profile, JsonObject entry) {
        Map<String, AgentDirectory.Preference> values = new LinkedHashMap<>();
        if (entry.has("choices") && entry.get("choices").isJsonObject()) {
            JsonObject choices = entry.getAsJsonObject("choices");
            if (choices.size() <= 128) choices.entrySet().forEach(item -> {
                try {
                    JsonObject value = item.getValue().getAsJsonObject();
                    AgentDirectory.Preference choice = new AgentDirectory.Preference(item.getKey(), string(value, "schema", ""), string(value, "value", ""));
                    AgentDirectory.Preference admitted = admitPreference(choice);
                    if (admitted != null) values.put(item.getKey(), admitted);
                } catch (RuntimeException ignored) { }
            });
        }
        preferences.put(profile.id(), Map.copyOf(values));
    }

    @Override public Async<AgentDirectory.Stored> reload() {
        Async<AgentDirectory.Stored> result = Async.pending();
        synchronized (this) {
            if (loading != null && !loading.isDone()) return loading;
            loading = result;
        }
        try {
            worker.accept(() -> {
                try {
                    AgentDirectory.Stored value;
                    synchronized (workLock) {
                        resident = null;
                        metadata.clear();
                        original = new JsonObject();
                        originals.clear();
                        rejected.clear();
                        preferences.clear();
                        sendMode = AgentSession.SendMode.STEER;
                        commandView = null;
                        value = read();
                        resident = value;
                        publishChoices();
                    }
                    result.complete(value);
                } catch (RuntimeException failure) { result.fail(failure); }
            });
        } catch (RuntimeException failure) { result.fail(failure); }
        return result;
    }

    public Command command() {
        AgentProfile profile;
        AgentDirectory owner = directory;
        if (owner != null) profile = owner.snapshot().selectedProfile();
        else {
            Published snapshot = published;
            if (snapshot == null) {
                load();
                snapshot = published;
            }
            if (snapshot == null) return Command.empty();
            AgentDirectory.Stored value = snapshot.stored();
            String selected = value.selectedProfileId();
            profile = value.profiles().stream().filter(item -> item.id().equals(selected)).findFirst().orElse(null);
        }
        CommandView current = commandView;
        if (current != null && Objects.equals(current.profile(), profile)) return current.command();
        Command result = profile == null ? Command.empty() : Command.from(profile.launch());
        commandView = new CommandView(profile, result);
        return result;
    }

    public Async<Void> save(Command command) {
        Objects.requireNonNull(command, "command");
        Async<Void> result = Async.pending();
        try {
            worker.accept(() -> {
                try {
                    saveCommand(command);
                    result.complete(null);
                } catch (RuntimeException failure) { result.fail(failure); }
            });
        } catch (RuntimeException failure) { result.fail(failure); }
        return result;
    }

    private void saveCommand(Command command) {
        synchronized (workLock) {
            if (directory != null) throw new IllegalStateException("Save The Agent Profile Through The Agents Workspace");
            if (resident == null) resident = read();
            String id = resident.selectedProfileId().isEmpty() ? "configured" : resident.selectedProfileId();
            String revision = UUID.randomUUID().toString();
            List<AgentProfile> profiles = new ArrayList<>(resident.profiles());
            AgentProfile profile = profiles.stream().filter(value -> value.id().equals(id)).findFirst()
                    .orElseGet(() -> new AgentProfile(id, "Configured Agent", "configured", AgentToggles.ready()));
            profiles.removeIf(value -> value.id().equals(id));
            profiles.add(profile.withLaunch(command.launch()).withRevision(revision));
            AgentDirectory.Stored next = new AgentDirectory.Stored(revision, id, profiles, resident.diagnostics());
            JsonObject document = encode(next);
            String body = document.toString();
            if (body.length() > 1048576) throw new IllegalArgumentException("Saved Agent Profiles Exceed Their Limit");
            config.commit(KEY, encoded, body);
            original = document;
            rejected.clear();
            encoded = body;
            preferences.remove(id);
            metadata.remove(id);
            resident = next;
            publishChoices();
            commandView = null;
        }
    }

    private AgentDirectory.Stored read() {
        encoded = config.get(KEY, null);
        String body = encoded == null ? "" : encoded;
        if (body.length() > 1048576) throw new IllegalArgumentException("Saved Agent Profiles Exceed Their Limit");
        if (body.isBlank()) {
            String legacy = config.get(LEGACY_KEY, "{}");
            if (legacy.length() > 32768) throw new IllegalArgumentException("Saved Agent Command Exceeds Its Limit");
            JsonObject command = JsonParser.parseString(legacy).getAsJsonObject().deepCopy();
            command.remove("environment");
            if (command.has("allowDraft") && (!command.get("allowDraft").isJsonPrimitive() || !command.get("allowDraft").getAsJsonPrimitive().isBoolean())) command.remove("allowDraft");
            AgentLaunch launch = launch(command);
            if (launch.equals(AgentLaunch.empty())) return new AgentDirectory.Stored("initial", "", List.of(), List.of());
            AgentProfile profile = new AgentProfile("configured", "Configured Agent", "configured", AgentToggles.ready(), launch, List.of(), "migrated-v1");
            return new AgentDirectory.Stored("migrated-v1", "configured", List.of(profile), List.of("Your Saved ACP Command Was Imported. The Original Setting Is Preserved"));
        }
        original = JsonParser.parseString(body).getAsJsonObject();
        String savedMode = string(original, "sendMode", "STEER");
        AgentSession.SendMode parsedMode = savedMode.equals("QUEUE") ? AgentSession.SendMode.QUEUE : AgentSession.SendMode.STEER;
        if (original.get("version").getAsInt() != 2) throw new IllegalArgumentException("Agent Profile Format Is Unsupported");
        String revision = string(original, "revision", "");
        JsonArray entries = original.getAsJsonArray("profiles");
        if (entries == null || entries.size() > 256) throw new IllegalArgumentException("Saved Agent Profiles Exceed Their Limit");
        List<AgentProfile> profiles = new ArrayList<>();
        List<String> diagnostics = new ArrayList<>();
        if (original.has("rejectedProfiles")) diagnostics.add("Invalid Profile Data Is Preserved Separately For Recovery");
        for (JsonElement entry : entries) {
            try {
                JsonObject value = entry.getAsJsonObject();
                AgentProfile profile = profile(value);
                if (originals.containsKey(profile.id()) || profiles.size() >= 64) throw new IllegalArgumentException("Profile Identity Is Duplicated");
                originals.put(profile.id(), value.deepCopy());
                profiles.add(profile);
                readChoices(profile, value);
                if (value.has("controls") && metadataStamp(profile).equals(string(value, "controlsStamp", ""))) {
                    try {
                        AgentControls.View cached = readMetadata(value.getAsJsonObject("controls"));
                        if (cached != null) metadata.put(profile.id(), cached);
                    } catch (RuntimeException ignored) { }
                }
            } catch (RuntimeException failure) {
                rejected.add(entry.deepCopy());
                diagnostics.add("An Invalid Saved Agent Profile Was Preserved For Recovery");
            }
        }
        String selected = string(original, "selected", "");
        if (!selected.isEmpty() && !profiles.stream().map(AgentProfile::id).toList().contains(selected)) {
            selected = "";
            diagnostics.add("Choose A Profile. The Previously Selected Profile Could Not Be Loaded");
        }
        boolean migrated = !original.has("regenAccessVersion") || original.get("regenAccessVersion").getAsInt() < 1;
        if (migrated) profiles = profiles.stream().map(profile -> profile.withToggles(profile.toggles().enableAll())).toList();
        AgentDirectory.Stored stored = new AgentDirectory.Stored(revision, selected, profiles, diagnostics);
        boolean migratedChoices = !original.has("choiceSchemaVersion") || original.get("choiceSchemaVersion").getAsInt() < 1;
        if (migrated || migratedChoices) {
            JsonObject document = encode(stored);
            document.addProperty("sendMode", parsedMode.name());
            String replacement = document.toString();
            if (replacement.length() > 1048576) throw new IllegalArgumentException("Saved Agent Profiles Exceed Their Limit");
            config.commit(KEY, encoded, replacement);
            encoded = replacement;
            original = document;
        }
        sendMode = parsedMode;
        return stored;
    }

    private AgentProfile profile(JsonObject value) {
        AgentToggles packs = value.has("packs") ? AgentToggles.read(value.getAsJsonObject("packs")) : AgentToggles.ready();
        List<AgentIntegration> integrations = new ArrayList<>();
        if (value.has("integrations")) {
            JsonArray entries = value.getAsJsonArray("integrations");
            if (entries.size() > 32) throw new IllegalArgumentException("Too Many Profile Integrations");
            for (JsonElement entry : entries) {
                JsonObject integration = entry.getAsJsonObject();
                integrations.add(new AgentIntegration(string(integration, "id", ""), string(integration, "title", ""),
                        AgentIntegration.Transport.valueOf(string(integration, "transport", "")), string(integration, "endpoint", ""),
                        parseArguments(integration.has("arguments") ? integration.get("arguments").toString() : "[]"), bool(integration, "enabled")));
            }
        }
        return new AgentProfile(string(value, "id", ""), string(value, "title", ""), string(value, "agentId", ""),
                packs, launch(value.getAsJsonObject("launch")), integrations, string(value, "revision", ""),
                AgentProfile.Access.valueOf(string(value, "access", "FULL_ACCESS")), string(value, "instructions", ""));
    }

    private static AgentLaunch launch(JsonObject value) {
        Map<String, String> environment = new LinkedHashMap<>();
        if (value.has("environment")) value.getAsJsonObject("environment").entrySet().forEach(entry -> environment.put(entry.getKey(), string(value.getAsJsonObject("environment"), entry.getKey(), "")));
        return new AgentLaunch(string(value, "executable", ""), parseArguments(value.has("arguments") ? value.get("arguments").toString() : "[]"),
                string(value, "directory", ""), bool(value, "allowDraft"), environment);
    }

    private JsonObject encode(AgentDirectory.Stored value) {
        JsonObject document = original.deepCopy();
        document.addProperty("version", 2);
        document.addProperty("regenAccessVersion", 1);
        document.addProperty("choiceSchemaVersion", 1);
        document.addProperty("sendMode", sendMode.name());
        document.addProperty("revision", value.revision());
        document.addProperty("selected", value.selectedProfileId());
        JsonArray entries = new JsonArray();
        for (AgentProfile profile : value.profiles()) {
            JsonObject entry = originals.containsKey(profile.id()) ? originals.get(profile.id()).deepCopy() : new JsonObject();
            AgentProfile savedProfile = resident == null ? null : resident.profiles().stream().filter(item -> item.id().equals(profile.id())).findFirst().orElse(null);
            if (savedProfile == null || same(savedProfile, profile)) entry.add("choices", choices(preferences.getOrDefault(profile.id(), Map.of())));
            else entry.remove("choices");
            if ((savedProfile == null || same(savedProfile, profile)) && metadata.containsKey(profile.id())) {
                entry.add("controls", controlsJson(metadata.get(profile.id())));
                entry.addProperty("controlsStamp", metadataStamp(profile));
            } else {
                entry.remove("controls");
                entry.remove("controlsStamp");
            }
            entry.addProperty("id", profile.id());
            entry.addProperty("title", profile.title());
            entry.addProperty("agentId", profile.agentId());
            entry.addProperty("revision", profile.revision());
            entry.addProperty("access", profile.access().name());
            entry.addProperty("instructions", profile.instructions());
            entry.add("packs", profile.toggles().json());
            JsonObject launch = entry.has("launch") && entry.get("launch").isJsonObject() ? entry.getAsJsonObject("launch").deepCopy() : new JsonObject();
            launch.addProperty("executable", profile.launch().executable());
            launch.add("arguments", JsonParser.parseString(argumentsJson(profile.launch().arguments())));
            launch.addProperty("directory", profile.launch().directory());
            launch.addProperty("allowDraft", profile.launch().allowDraft());
            JsonObject environment = new JsonObject();
            profile.launch().environment().forEach(environment::addProperty);
            launch.add("environment", environment);
            entry.add("launch", launch);
            Map<String, JsonObject> previousIntegrations = new LinkedHashMap<>();
            if (entry.has("integrations")) {
                for (JsonElement previous : entry.getAsJsonArray("integrations")) {
                    JsonObject item = previous.getAsJsonObject();
                    previousIntegrations.put(string(item, "id", ""), item);
                }
            }
            JsonArray integrations = new JsonArray();
            for (AgentIntegration integration : profile.integrations()) {
                JsonObject previous = previousIntegrations.get(integration.id());
                JsonObject encoded = previous == null ? new JsonObject() : previous.deepCopy();
                encoded.addProperty("id", integration.id());
                encoded.addProperty("title", integration.title());
                encoded.addProperty("transport", integration.transport().name());
                encoded.addProperty("endpoint", integration.endpoint());
                encoded.add("arguments", JsonParser.parseString(argumentsJson(integration.arguments())));
                encoded.addProperty("enabled", integration.enabled());
                integrations.add(encoded);
            }
            entry.add("integrations", integrations);
            entries.add(entry);
        }
        if (!rejected.isEmpty()) {
            JsonArray recovery = new JsonArray();
            if (document.has("rejectedProfiles")) {
                JsonElement previous = document.get("rejectedProfiles");
                if (previous.isJsonArray()) recovery = previous.getAsJsonArray().deepCopy();
                else recovery.add(previous.deepCopy());
            }
            for (JsonElement rejectedProfile : rejected) recovery.add(rejectedProfile.deepCopy());
            document.add("rejectedProfiles", recovery);
        }
        document.add("profiles", entries);
        return document;
    }

    private static String string(JsonObject value, String key, String fallback) {
        if (!value.has(key)) return fallback;
        JsonElement entry = value.get(key);
        if (!entry.isJsonPrimitive() || !entry.getAsJsonPrimitive().isString()) throw new IllegalArgumentException("Saved Agent Text Is Invalid");
        return entry.getAsString();
    }

    private static boolean bool(JsonObject value, String key) {
        if (!value.has(key)) return false;
        JsonElement entry = value.get(key);
        if (!entry.isJsonPrimitive() || !entry.getAsJsonPrimitive().isBoolean()) throw new IllegalArgumentException("Saved Agent Flag Is Invalid");
        return entry.getAsBoolean();
    }

    public static List<String> parseArguments(String text) {
        if (text == null || text.length() > 16384) throw new IllegalArgumentException("Arguments Must Be A JSON Array Of At Most 64 Strings");
        JsonElement parsed = JsonParser.parseString(text);
        if (!parsed.isJsonArray() || parsed.getAsJsonArray().size() > 64) throw new IllegalArgumentException("Arguments Must Be A JSON Array Of At Most 64 Strings");
        List<String> result = new ArrayList<>();
        for (JsonElement value : parsed.getAsJsonArray()) {
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) throw new IllegalArgumentException("Every Argument Must Be A String");
            result.add(value.getAsString());
        }
        return List.copyOf(result);
    }

    public static String argumentsJson(List<String> arguments) {
        return AgentLaunch.argumentsJson(arguments);
    }

    public record Command(String executable, List<String> arguments, String directory, boolean allowDraft) {
        public Command {
            AgentLaunch validated = new AgentLaunch(executable, arguments, directory, allowDraft);
            executable = validated.executable();
            arguments = validated.arguments();
            directory = validated.directory();
            if (argumentsJson(arguments).length() > 16384) throw new IllegalArgumentException("Agent Arguments Exceed Their Limit");
        }
        public static Command empty() { return new Command("", List.of(), "", false); }
        public static Command from(AgentLaunch value) { return new Command(value.executable(), value.arguments(), value.directory(), value.allowDraft()); }
        public AgentLaunch launch() { return new AgentLaunch(executable, arguments, directory, allowDraft); }
        public List<String> argv() { return launch().argv(); }
    }
}
