package redxax.oxy.remotely.agent.catalog.registry;

import com.google.gson.Gson;
import com.google.gson.JsonPrimitive;
import com.google.gson.internal.LazilyParsedNumber;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import redxax.oxy.remotely.agent.catalog.AgentLaunch;
import redxax.oxy.remotely.agent.catalog.registry.RegistryEntry.Binary;
import redxax.oxy.remotely.agent.catalog.registry.RegistryEntry.Npm;
import redxax.oxy.remotely.agent.catalog.registry.RegistryEntry.Plan;
import redxax.oxy.remotely.agent.catalog.registry.RegistryEntry.Uvx;
import redxax.oxy.remotely.agent.catalog.registry.RegistryEntry.Unsupported;

import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class AcpRegistryParser {
    public static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final Gson JSON = new Gson();
    private static final Set<String> ENTRY_FIELDS = Set.of("id", "name", "version", "description", "repository", "website", "authors", "license", "license_url", "icon");

    private static final Pattern NPM = Pattern.compile("^((?:@[a-z0-9_.-]+/)?[a-z0-9_.-]+)@([0-9]+\\.[0-9]+\\.[0-9]+(?:-[A-Za-z0-9.-]+)?(?:\\+[A-Za-z0-9.-]+)?)$");
    private static final Pattern PYPI = Pattern.compile("^([A-Za-z0-9][A-Za-z0-9_.-]*)(?:==|@)([0-9]+(?:\\.[0-9]+)*(?:(?:a|b|rc)[0-9]+)?(?:\\.post[0-9]+)?(?:\\.dev[0-9]+)?)$");

    public record Result(Map<String, RegistryEntry> entries, List<String> diagnostics) {
        public Result { entries = Map.copyOf(entries); diagnostics = List.copyOf(diagnostics); }
    }

    public Map<String, RegistryEntry> parse(byte[] bytes) { return parseResult(bytes).entries(); }

    public Result parseResult(byte[] bytes) {
        if (bytes.length == 0 || bytes.length > MAX_BYTES) throw invalid("Registry Response Exceeds Its Byte Limit");
        String text = new String(bytes, StandardCharsets.UTF_8);
        if (!Arrays.equals(bytes, text.getBytes(StandardCharsets.UTF_8))) throw invalid("Registry Must Be Valid UTF-8");
        try (JsonReader reader = new JsonReader(new StringReader(text))) {
            reader.setLenient(false);
            Map<String, Object> root = object(read(reader, 0, new int[1]));
            if (reader.peek() != JsonToken.END_DOCUMENT) throw invalid("Registry Contains Trailing Data");
            if (!string(root, "version", 32, true).equals("1.0.0")) throw invalid("Registry Schema Version Is Unsupported");
            List<?> agents = array(root.get("agents"), 512);
            Map<String, RegistryEntry> entries = new LinkedHashMap<>();
            List<String> diagnostics = new ArrayList<>();
            Set<String> duplicated = new HashSet<>();
            for (int index = 0; index < agents.size(); index++) {
                try {
                    RegistryEntry entry = entry(object(agents.get(index)));
                    if (duplicated.contains(entry.id()) || entries.containsKey(entry.id())) {
                        entries.remove(entry.id());
                        duplicated.add(entry.id());
                        diagnostics.add("Entry " + (index + 1) + ". Duplicate Agent ID " + entry.id());
                    } else entries.put(entry.id(), entry);
                } catch (IllegalArgumentException rejected) {
                    diagnostics.add("Entry " + (index + 1) + ". " + rejected.getMessage());
                }
            }
            return new Result(entries, diagnostics);
        } catch (IOException failure) {
            throw new IllegalArgumentException("Registry JSON Is Invalid", failure);
        }
    }

    private RegistryEntry entry(Map<String, Object> value) {
        String id = string(value, "id", 128, true);
        if (!id.matches("[a-z][a-z0-9-]*")) throw invalid("Registry Agent ID Is Invalid");
        String version = string(value, "version", 64, true);
        if (!version.matches("[0-9]+\\.[0-9]+\\.[0-9]+")) throw invalid("Stable Registry Version Is Invalid");
        for (String field : ENTRY_FIELDS) {
            if (value.containsKey(field) && !field.equals("authors")) string(value, field, 4096, false);
        }
        String licenseUrl = url(string(value, "license_url", 4096, !id.equals("dimcode")));
        List<String> authors = strings(value.getOrDefault("authors", List.of()), 32, 128);
        List<Plan> plans = new ArrayList<>();
        Map<String, Object> distributions = object(value.get("distribution"));
        if (distributions.isEmpty()) throw invalid("Registry Agent Needs A Distribution");
        if (distributions.size() > 8) throw invalid("Registry Distribution Count Exceeds Its Limit");
        for (Map.Entry<String, Object> distribution : distributions.entrySet()) {
            String kind = distribution.getKey();
            if (kind.equals("binary")) {
                try {
                    Map<String, Object> binary = object(distribution.getValue());
                    if (binary.isEmpty() || binary.size() > 16) throw invalid("Binary Platform Count Is Invalid");
                    for (Map.Entry<String, Object> target : binary.entrySet()) {
                        String planId = "binary-" + target.getKey();
                        try {
                            if (!RegistryEntry.PLATFORMS.contains(target.getKey())) throw invalid("Binary Platform Is Unsupported");
                            Map<String, Object> spec = object(target.getValue());
                            keys(spec, Set.of("archive", "sha256", "cmd", "args", "env"));
                            String digest = string(spec, "sha256", 64, false);
                            if (!digest.isEmpty() && !digest.matches("[a-fA-F0-9]{64}")) throw invalid("Archive SHA-256 Is Invalid");
                            String archive = url(string(spec, "archive", 4096, true));
                            String path = URI.create(archive).getPath().toLowerCase(Locale.ROOT);
                            if (path.matches(".*\\.(dmg|pkg|deb|rpm|msi|appimage)$")) throw invalid("Installer Archives Are Unsupported");
                            plans.add(checked(new Binary(planId, target.getKey(), archive, digest.toLowerCase(Locale.ROOT),
                                    command(string(spec, "cmd", 1024, true)), arguments(spec), environment(spec))));
                        } catch (IllegalArgumentException rejected) { plans.add(unsupported(planId, target.getValue(), rejected)); }
                    }
                } catch (IllegalArgumentException rejected) { plans.add(unsupported(kind, distribution.getValue(), rejected)); }
            } else if (kind.equals("npx") || kind.equals("uvx")) {
                try {
                    Map<String, Object> spec = packageSpec(distribution.getValue());
                    String name = string(spec, "package", 512, true);
                    Matcher pinned = (kind.equals("npx") ? NPM : PYPI).matcher(name);
                    boolean exact = pinned.matches();
                    if (!exact && !(kind.equals("npx") ? name.matches("(?:@[a-z0-9_.-]+/)?[a-z0-9_.-]+") : name.matches("[A-Za-z0-9][A-Za-z0-9_.-]*"))) {
                        throw invalid("Package Tags, Ranges And Custom Sources Are Unsupported");
                    }
                    if (kind.equals("npx")) plans.add(checked(new Npm(kind, name, exact ? pinned.group(2) : "", arguments(spec), environment(spec))));
                    else plans.add(checked(new Uvx(kind, name, exact ? pinned.group(2) : "", arguments(spec), environment(spec))));
                } catch (IllegalArgumentException rejected) { plans.add(unsupported(kind, distribution.getValue(), rejected)); }
            } else plans.add(unsupported(kind, distribution.getValue(), invalid("Distribution Type Is Unsupported")));
        }
        if (plans.size() > 16) throw invalid("Registry Distribution Count Exceeds Its Limit");
        String name = string(value, "name", 128, true);
        if (name.chars().anyMatch(Character::isISOControl)) throw invalid("Registry Agent Name Contains Control Characters");
        return new RegistryEntry(id, name, version, string(value, "description", 4096, true),
                url(string(value, "repository", 4096, false)), url(string(value, "website", 4096, false)), authors,
                string(value, "license", 128, false), licenseUrl, url(string(value, "icon", 4096, false)), plans);
    }

    private static Plan checked(Plan plan) {
        plan.distribution();
        return plan;
    }

    private static Unsupported unsupported(String id, Object recipe, IllegalArgumentException failure) {
        return new Unsupported(id, JSON.toJson(recipe), failure.getMessage());
    }

    private static Map<String, Object> packageSpec(Object value) {
        Map<String, Object> result = object(value);
        keys(result, Set.of("package", "args", "env"));
        return result;
    }

    private static List<String> arguments(Map<String, Object> spec) {
        List<String> result = strings(spec.getOrDefault("args", List.of()), 64, 4096);
        if (AgentLaunch.argumentsJson(result).length() > 16384) throw invalid("Registry Arguments Exceed Their Limit");
        return result;
    }

    private static Map<String, String> environment(Map<String, Object> spec) {
        Map<String, Object> values = object(spec.getOrDefault("env", Map.of()));
        if (values.size() > 32) throw invalid("Registry Environment Exceeds Its Limit");
        Map<String, String> result = new LinkedHashMap<>();
        int total = 0;
        for (String key : values.keySet()) {
            if (!key.matches("[A-Za-z_][A-Za-z0-9_]{0,127}")) throw invalid("Registry Environment Name Is Invalid");
            String value = string(values, key, 4096, false);
            total += key.length() + value.length();
            if (total > 16384) throw invalid("Registry Environment Exceeds Its Limit");
            result.put(key, value);
        }
        return Map.copyOf(result);
    }

    private static String command(String value) {
        String path = value.startsWith("./") ? value.substring(2) : value;
        if (path.isEmpty() || path.startsWith("/") || path.contains("\\") || path.contains(":") || path.indexOf('%') >= 0) {
            throw invalid("Archive Command Must Be A Confined Relative Path");
        }
        for (String segment : path.split("/", -1)) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..") || !segment.matches("[A-Za-z0-9._+@-]+")) {
                throw invalid("Archive Command Must Be A Confined Relative Path");
            }
        }
        return value;
    }

    static String url(String value) {
        if (value.isEmpty()) return value;
        URI uri;
        try { uri = URI.create(value); }
        catch (IllegalArgumentException failure) { throw invalid("Registry URL Is Invalid"); }
        if (!"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getHost().isBlank() || uri.getRawUserInfo() != null
                || uri.getFragment() != null || uri.getPort() != -1 && uri.getPort() != 443 || value.contains("\\")) {
            throw invalid("Registry URLs Must Use HTTPS Without Credentials Or Fragments");
        }
        return value;
    }

    private static Object read(JsonReader reader, int depth, int[] count) throws IOException {
        if (depth > 12 || ++count[0] > 65536) throw invalid("Registry Structure Exceeds Its Limit");
        return switch (reader.peek()) {
            case BEGIN_OBJECT -> {
                Map<String, Object> result = new LinkedHashMap<>();
                reader.beginObject();
                while (reader.hasNext()) {
                    if (result.size() >= 512) throw invalid("Registry Object Exceeds Its Limit");
                    String name = reader.nextName();
                    if (name.length() > 128 || result.containsKey(name)) throw invalid("Registry Field Is Invalid Or Duplicated");
                    result.put(name, read(reader, depth + 1, count));
                }
                reader.endObject();
                yield result;
            }
            case BEGIN_ARRAY -> {
                List<Object> result = new ArrayList<>();
                reader.beginArray();
                while (reader.hasNext()) {
                    if (result.size() >= 512) throw invalid("Registry Array Exceeds Its Limit");
                    result.add(read(reader, depth + 1, count));
                }
                reader.endArray();
                yield result;
            }
            case STRING -> {
                String result = reader.nextString();
                if (result.length() > 4096) throw invalid("Registry Text Exceeds Its Limit");
                yield result;
            }
            case BOOLEAN -> reader.nextBoolean();
            case NULL -> { reader.nextNull(); yield null; }
            case NUMBER -> {
                String number = reader.nextString();
                if (number.length() > 128) throw invalid("Registry Number Exceeds Its Limit");
                yield new JsonPrimitive(new LazilyParsedNumber(number));
            }
            default -> throw invalid("Registry Contains An Unsupported JSON Value");
        };
    }

    private static void validateText(String text, int maximum) {
        if (text.length() > maximum) throw invalid("Registry Text Exceeds Its Limit");
        for (int index = 0; index < text.length(); index++) {
            char value = text.charAt(index);
            if (Character.isISOControl(value) && value != '\n' && value != '\r' && value != '\t') throw invalid("Registry Text Contains Control Characters");
            if (Character.isHighSurrogate(value)) {
                if (++index >= text.length() || !Character.isLowSurrogate(text.charAt(index))) throw invalid("Registry Text Contains Invalid Unicode");
            } else if (Character.isLowSurrogate(value)) throw invalid("Registry Text Contains Invalid Unicode");
        }
    }

    private static String string(Map<String, Object> value, String key, int maximum, boolean required) {
        if (!value.containsKey(key) && !required) return "";
        if (!(value.get(key) instanceof String result)) throw invalid("Registry Field " + key + " Must Be Text");
        validateText(result, maximum);
        if (required && result.isBlank()) throw invalid("Registry Field " + key + " Is Required");
        return result;
    }

    private static List<String> strings(Object value, int maximum, int textMaximum) {
        List<String> result = new ArrayList<>();
        for (Object item : array(value, maximum)) {
            if (!(item instanceof String text)) throw invalid("Registry List Must Contain Text");
            validateText(text, textMaximum);
            result.add(text);
        }
        return List.copyOf(result);
    }

    private static List<?> array(Object value, int maximum) {
        if (!(value instanceof List<?> result) || result.size() > maximum) throw invalid("Registry List Is Invalid Or Too Large");
        return result;
    }

    private static Map<String, Object> object(Object value) {
        if (!(value instanceof Map<?, ?> source)) throw invalid("Registry Object Is Required");
        Map<String, Object> result = new LinkedHashMap<>();
        source.forEach((key, item) -> {
            if (!(key instanceof String name)) throw invalid("Registry Field Name Is Invalid");
            result.put(name, item);
        });
        return result;
    }

    private static void keys(Map<String, Object> value, Set<String> allowed) {
        if (!allowed.containsAll(value.keySet())) throw invalid("Registry Distribution Contains Unsupported Fields");
    }

    private static IllegalArgumentException invalid(String message) { return new IllegalArgumentException(message); }
}
