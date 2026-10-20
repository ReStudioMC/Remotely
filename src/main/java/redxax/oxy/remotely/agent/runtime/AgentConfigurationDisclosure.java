package redxax.oxy.remotely.agent.runtime;

import redxax.oxy.remotely.network.ConfigurationFormat;
import redxax.oxy.remotely.network.config.NetworkConfigurationAdapter;
import redxax.oxy.remotely.network.config.NetworkConfigurationAdapters;
import redxax.oxy.remotely.settings.server.BrowserSafeYaml;
import redxax.oxy.remotely.settings.server.BrowserSafeYamlServerSettingsMetadataParser;
import redxax.oxy.remotely.settings.server.BundledServerSettingsRegistry;
import redxax.oxy.remotely.settings.server.ServerSettingsDocument;
import redxax.oxy.remotely.settings.server.ServerSettingsField;
import redxax.oxy.remotely.settings.server.ServerSettingsFieldType;
import redxax.oxy.remotely.settings.server.ServerSettingsFormat;
import redxax.oxy.remotely.settings.server.ServerSettingsPack;
import redxax.oxy.remotely.settings.server.ServerSettingsRegistry;
import restudio.rebase.agent.files.AgentFileDisclosure;

import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

public final class AgentConfigurationDisclosure {
    private static final Set<String> PATHS = Set.of("server.properties", "spigot.yml", "bukkit.yml", "purpur.yml", "config/paper-global.yml", "config/paper-world-defaults.yml");
    private static final String LABEL = "# Partial Redacted Configuration View\n# Only Reviewed Boolean, Numeric And Choice Settings Are Included\n";
    private static AgentFileDisclosure resident;

    private AgentConfigurationDisclosure() {
    }

    public static synchronized AgentFileDisclosure prepare() {
        if (resident == null) resident = build();
        return resident;
    }

    private static AgentFileDisclosure build() {
        Map<String, Map<String, Field>> documents = new LinkedHashMap<>();
        Map<String, ServerSettingsFormat> formats = new LinkedHashMap<>();
        try (ServerSettingsRegistry registry = ServerSettingsRegistry.empty()) {
            BundledServerSettingsRegistry.loadInto(registry, new BrowserSafeYamlServerSettingsMetadataParser());
            for (ServerSettingsPack pack : registry.snapshot().packs()) {
                for (ServerSettingsDocument document : pack.documents()) {
                    if (!PATHS.contains(document.path())) continue;
                    formats.putIfAbsent(document.path(), document.format());
                    Map<String, Field> fields = documents.computeIfAbsent(document.path(), ignored -> new LinkedHashMap<>());
                    for (ServerSettingsField field : document.fields()) {
                        ServerSettingsFieldType type = field.type();
                        if (field.key().contains("*") || !(type == ServerSettingsFieldType.BOOLEAN || type.booleanUnion()
                                || type.numeric() || type == ServerSettingsFieldType.SELECT)) continue;
                        fields.putIfAbsent(field.key(), new Field(field, List.of(field.key().split("\\."))));
                    }
                }
            }
        }
        if (!documents.keySet().containsAll(PATHS) || documents.values().stream().anyMatch(Map::isEmpty)) {
            throw new IllegalStateException("Bundled Server Configuration Metadata Is Unavailable");
        }
        Map<String, AgentFileDisclosure.ConfigurationView> views = new LinkedHashMap<>();
        NetworkConfigurationAdapters adapters = new NetworkConfigurationAdapters(BrowserSafeYaml::parse);
        documents.forEach((path, fields) -> {
            ServerSettingsFormat format = formats.get(path);
            NetworkConfigurationAdapter adapter = adapters.get(format == ServerSettingsFormat.PROPERTIES ? ConfigurationFormat.PROPERTIES : ConfigurationFormat.YAML);
            views.put(path, new Settings(fields.values().stream().sorted(Comparator.comparing(field -> field.schema().key())).toList(), format, adapter));
        });
        return new AgentFileDisclosure("bundled-server-settings-safe-scalars-2", Map.of(), views);
    }

    private static String scalar(ServerSettingsField field, Object value) {
        ServerSettingsFieldType type = field.type();
        if ((type == ServerSettingsFieldType.BOOLEAN || type.booleanUnion()) && value instanceof Boolean flag) return flag.toString();
        if (type == ServerSettingsFieldType.SELECT && (value instanceof String || value instanceof Boolean || value instanceof Number)) {
            String choice = value.toString();
            if (field.options().contains(choice)) return choice;
        }
        if (type.numeric() && value instanceof Number number) {
            BigDecimal decimal;
            try {
                decimal = new BigDecimal(number.toString());
            } catch (NumberFormatException failure) {
                return null;
            }
            if (decimal.precision() > 32 || decimal.scale() < -32 || decimal.scale() > 32) return null;
            if ((type == ServerSettingsFieldType.INTEGER || type.integerUnion()) && decimal.stripTrailingZeros().scale() > 0) return null;
            if (field.disabledValue() != null && decimal.toString().equals(field.disabledValue())) return decimal.toString();
            if (field.min() != null && decimal.compareTo(field.min()) < 0 || field.max() != null && decimal.compareTo(field.max()) > 0) return null;
            return decimal.toString();
        }
        if (value instanceof String sentinel) {
            if ((type == ServerSettingsFieldType.BOOLEAN_OR_DEFAULT || type == ServerSettingsFieldType.INTEGER_OR_DEFAULT
                    || type == ServerSettingsFieldType.DECIMAL_OR_DEFAULT) && sentinel.equals("default")) return sentinel;
            if (type.sentinel() && field.disabledValue() != null && sentinel.equals(field.disabledValue())) return sentinel;
        }
        return null;
    }

    private record Field(ServerSettingsField schema, List<String> path) {
        private Object value(Map<?, ?> document) {
            Object value = document;
            for (String segment : path) {
                if (!(value instanceof Map<?, ?> map)) return null;
                value = map.get(segment);
            }
            return value;
        }
    }

    private static final class Settings implements AgentFileDisclosure.ConfigurationView {
        private final List<Field> fields;
        private final ServerSettingsFormat format;
        private final NetworkConfigurationAdapter adapter;

        private Settings(List<Field> fields, ServerSettingsFormat format, NetworkConfigurationAdapter adapter) {
            this.fields = List.copyOf(fields);
            this.format = format;
            this.adapter = adapter;
        }

        @Override
        public String text(String content) {
            return text(document(content));
        }

        private Map<?, ?> document(String content) {
            Map<?, ?> document;
            if (format == ServerSettingsFormat.PROPERTIES) {
                Properties values = new Properties();
                try (StringReader reader = new StringReader(content)) {
                    values.load(reader);
                } catch (IOException | IllegalArgumentException failure) {
                    throw new IllegalArgumentException("Server Properties Cannot Be Safely Projected");
                }
                document = values;
            } else {
                Object parsed = BrowserSafeYaml.parse(content);
                if (parsed == null) return Map.of();
                if (!(parsed instanceof Map<?, ?> values)) throw new IllegalArgumentException("Configuration Must Be A YAML Map");
                document = values;
            }
            return document;
        }

        private Object value(Map<?, ?> document, Field field) {
            return format == ServerSettingsFormat.PROPERTIES ? document.get(field.schema().key()) : field.value(document);
        }

        private String text(Map<?, ?> document) {
            StringBuilder text = new StringBuilder(LABEL);
            for (Field field : fields) {
                Object raw = value(document, field);
                String value = scalar(field.schema(), format == ServerSettingsFormat.PROPERTIES && raw instanceof String string ? decode(string) : raw);
                if (value != null) text.append(field.schema().key()).append('=').append(value).append('\n');
            }
            return text.toString();
        }

        @Override
        public boolean patchable() {
            return true;
        }

        @Override
        public String patch(String content, String expectedView, String replacementView) {
            Map<?, ?> document = document(content);
            if (!text(document).equals(expectedView)) throw new IllegalArgumentException("Configuration View Changed");
            Map<String, String> before = values(expectedView);
            Map<String, String> after = values(replacementView);
            if (!before.keySet().equals(after.keySet())) throw new IllegalArgumentException("Configuration Edits Must Preserve The Reviewed Setting Names");
            String replacement = content;
            for (Field field : fields) {
                String key = field.schema().key();
                String value = after.get(key);
                if (value == null || value.equals(before.get(key))) continue;
                Object decoded = decode(value);
                if (format == ServerSettingsFormat.YAML && field.schema().type() == ServerSettingsFieldType.SELECT) {
                    Object original = value(document, field);
                    if (original instanceof String) decoded = value;
                    else if (!(original instanceof Number && decoded instanceof Number || original instanceof Boolean && decoded instanceof Boolean)) {
                        throw new IllegalArgumentException("Configuration Choice Must Preserve Its Scalar Type");
                    }
                }
                if (!value.equals(scalar(field.schema(), decoded))) throw new IllegalArgumentException("Configuration Setting Is Outside Its Reviewed Values");
                String encoded = format == ServerSettingsFormat.YAML && decoded instanceof String ? "'" + value.replace("'", "''") + "'" : value;
                replacement = adapter.apply(replacement, key, encoded);
            }
            if (!text(replacement).equals(replacementView)) throw new IllegalArgumentException("Configuration Edits Cannot Be Safely Applied");
            return replacement;
        }

        private static Object decode(String value) {
            if (value.isEmpty() || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0 || value.chars().anyMatch(Character::isISOControl)) return null;
            Object parsed = BrowserSafeYaml.parse("value: " + value);
            return parsed instanceof Map<?, ?> map && map.size() == 1 ? map.get("value") : null;
        }

        private Map<String, String> values(String view) {
            if (!view.startsWith(LABEL)) throw new IllegalArgumentException("Configuration View Header Must Be Preserved");
            Map<String, String> values = new LinkedHashMap<>();
            for (String line : view.substring(LABEL.length()).split("\n")) {
                if (line.isEmpty()) continue;
                int separator = line.indexOf('=');
                if (separator < 1 || values.putIfAbsent(line.substring(0, separator), line.substring(separator + 1)) != null) {
                    throw new IllegalArgumentException("Configuration View Must Contain Unique Setting Values");
                }
            }
            return values;
        }
    }
}
