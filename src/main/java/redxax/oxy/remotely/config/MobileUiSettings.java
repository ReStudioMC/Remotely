package redxax.oxy.remotely.config;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import restudio.rescreen.config.Config;
import restudio.rescreen.config.ConfigStore;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.http.HttpRequest;
import restudio.rescreen.platform.http.HttpResponse;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.settings.SettingsScreen;
import restudio.rescreen.util.JsonTreeParser;

import java.net.URI;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;

public final class MobileUiSettings<S> {
    public static final int DEFAULT_SCALE = 4;
    private static final String PREFIX = "remotely.mobile.";
    private final ConfigStore config;
    private final Supplier<S> current;
    private final Function<S, String> scope;
    private final BiFunction<S, String, Async<HttpResponse<String>>> send;
    private final Map<String, String> values = new HashMap<>();
    private final Map<String, String> pending = new HashMap<>();
    private S owner;
    private String cacheKey;
    private boolean closed;
    private boolean queued;
    private boolean refresh;
    private Async<HttpResponse<String>> request;

    public MobileUiSettings(ConfigStore config, Supplier<S> current, Function<S, String> scope, BiFunction<S, String, Async<HttpResponse<String>>> send) {
        this.config = config;
        this.current = current;
        this.scope = scope;
        this.send = send;
    }

    public static HttpRequest.Builder request(String endpoint, String body) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(endpoint + "/user/data"))
                .timeout(Duration.ofSeconds(10)).header("Accept", "application/json");
        return body == null ? builder.GET() : builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
    }

    public static float scale(ConfigStore store) {
        float fallback = store.getDefaultGuiScale();
        float value = store.decimal("ui.guiScale", fallback);
        return Float.isFinite(value) ? Math.clamp(Math.round(value), 1, 4) : fallback;
    }

    public String get(String key) {
        return values.get(key);
    }

    public boolean set(String key, String value) {
        if (owner == null || !key.startsWith("ui.")) return false;
        boolean localTheme = localTheme(key, value);
        if (!localTheme && !valid(key, value)) return false;
        if (!owner.equals(current.get()) || Objects.equals(values.put(key, value), value)) return true;
        if (localTheme) pending.remove(key);
        else pending.put(key, value);
        save();
        if (!pending.isEmpty()) queue();
        return true;
    }

    public void accountChanged() {
        if (closed) return;
        S next = current.get();
        if (Objects.equals(owner, next)) return;
        Map<String, String> previous = Map.copyOf(values);
        detach();
        owner = next;
        if (owner != null) {
            cacheKey = PREFIX + "cache." + scope.apply(owner);
            JsonObject cache = parse(config.get(cacheKey, ""));
            read(cache, "values", values);
            read(cache, "pending", pending);
            refresh();
        }
        if (!previous.equals(values)) apply();
    }

    public void refresh() {
        if (closed) return;
        if (!Objects.equals(owner, current.get())) {
            accountChanged();
            return;
        }
        if (owner == null) return;
        refresh = true;
        queue();
    }

    public void close() {
        closed = true;
        detach();
    }

    private void detach() {
        owner = null;
        refresh = false;
        if (request != null) request.cancel();
        request = null;
        values.clear();
        pending.clear();
    }

    private void queue() {
        if (queued || request != null) return;
        queued = true;
        ScreenManager.getInstance().execute(() -> {
            queued = false;
            if (owner == null || !owner.equals(current.get()) || request != null || pending.isEmpty() && !refresh) return;
            S session = owner;
            Map<String, String> changes = Map.copyOf(pending);
            if (changes.isEmpty()) refresh = false;
            Async<HttpResponse<String>> call;
            try {
                call = send.apply(session, changes.isEmpty() ? null : encode(changes, PREFIX).toString());
            } catch (RuntimeException unavailable) {
                return;
            }
            request = call;
            call.whenComplete((response, failure) -> ScreenManager.getInstance().execute(() -> {
                if (request != call || !session.equals(owner)) return;
                request = null;
                if (!session.equals(current.get())) return;
                if (failure == null && response.statusCode() == 200) {
                    if (changes.isEmpty()) merge(parse(response.body()));
                    else {
                        changes.forEach((key, value) -> pending.remove(key, value));
                        save();
                    }
                } else if (!changes.isEmpty()) return;
                if (refresh || !pending.isEmpty()) queue();
            }));
        });
    }

    private void merge(JsonObject remote) {
        boolean changed = false;
        for (var entry : remote.entrySet()) {
            if (!entry.getKey().startsWith(PREFIX)) continue;
            String key = entry.getKey().substring(PREFIX.length());
            if (pending.containsKey(key) || localTheme(key, values.get(key)) || !entry.getValue().isJsonPrimitive()) continue;
            String value = entry.getValue().getAsString();
            if (valid(key, value) && !value.equals(values.put(key, value))) changed = true;
        }
        if (changed) {
            save();
            apply();
        }
    }

    private void apply() {
        if (Config.configManager != config) return;
        config.apply();
        ThemeManager.setCurrentTheme(config.getCurrentTheme());
        float scale = config.getGuiScale();
        Config.globalScaleFactor = Config.targetScaleFactor = Config.animScaleFactor = scale;
        Config.lastRounding = false;
        ScreenManager manager = ScreenManager.getInstance();
        if (manager.getGuiScale() != scale) manager.setGuiScale(scale, false);
        if (manager.getCurrentScreen() instanceof SettingsScreen settings && "global-settings".equals(settings.getDesktopAppId())) {
            settings.refreshCategory("Appearance");
            settings.refreshCategory("Theme");
        }
        FrameSchedule.request();
    }

    private void save() {
        JsonObject cache = new JsonObject();
        cache.add("values", encode(values, ""));
        cache.add("pending", encode(pending, ""));
        config.set(cacheKey, cache.toString());
        config.save();
    }

    private static JsonObject encode(Map<String, String> values, String prefix) {
        JsonObject json = new JsonObject();
        values.forEach((key, value) -> json.addProperty(prefix + key, value));
        return json;
    }

    private static JsonObject parse(String value) {
        if (value != null && !value.isBlank()) {
            try {
                JsonElement json = JsonTreeParser.parseStrict(value);
                if (json.isJsonObject()) return json.getAsJsonObject();
            } catch (RuntimeException ignored) {
            }
        }
        return new JsonObject();
    }

    private static void read(JsonObject cache, String name, Map<String, String> target) {
        if (!cache.has(name) || !cache.get(name).isJsonObject()) return;
        cache.getAsJsonObject(name).entrySet().forEach(entry -> {
            if (!entry.getValue().isJsonPrimitive()) return;
            String value = entry.getValue().getAsString();
            if (valid(entry.getKey(), value) || name.equals("values") && localTheme(entry.getKey(), value)) target.put(entry.getKey(), value);
        });
    }

    private static boolean localTheme(String key, String value) {
        return "ui.theme".equals(key) && value != null && ThemeManager.getTheme(value) != null && !ThemeManager.getTheme(value).isBuiltIn();
    }

    private static boolean valid(String key, String value) {
        if (value == null || value.length() > 128) return false;
        return switch (key) {
            case "ui.theme" -> ThemeManager.getTheme(value) != null && ThemeManager.getTheme(value).isBuiltIn();
            case "ui.controlStyle" -> value.equals("THEME") || value.equals("RAISED") || value.equals("FLAT");
            case "ui.shadow", "ui.unifiedEntries", "ui.animationsEnabled" -> value.equals("true") || value.equals("false");
            case "ui.guiScale" -> range(value, 4, true);
            case "ui.globalExpandSpeed" -> range(value, 30, false);
            case "ui.animScaleFactor" -> range(value, 10, false);
            case "ui.globalMovementSpeed", "ui.scaleAnimationSpeed", "ui.globalScrollSpeed", "ui.consoleScrollSpeed" -> range(value, 60, false);
            default -> false;
        };
    }

    private static boolean range(String value, int max, boolean integer) {
        try {
            float number = Float.parseFloat(value);
            return number >= 1 && number <= max && (!integer || Math.round(number) == number);
        } catch (NumberFormatException ignored) {
            return false;
        }
    }
}
