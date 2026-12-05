package redxax.oxy.remotely.servercontroller;

import restudio.rebase.settings.MinecraftPropertySettings;

import java.io.IOException;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class MinecraftPropertyDocument {
    private static final Pattern ENDING = Pattern.compile("\\r\\n|\\r|\\n");
    private record Entry(int start, int end) {}
    private final String text;
    private final Charset encoding;
    private final Map<String, String> values;
    private final String levelName;

    private MinecraftPropertyDocument(String text, Charset encoding, Properties parsed) {
        this.text = text;
        this.encoding = encoding;
        this.levelName = parsed.getProperty("level-name");
        Map<String, String> defaults = MinecraftPropertySettings.defaults();
        Map<String, String> visible = new LinkedHashMap<>();
        for (String key : MinecraftPropertySettings.keys()) {
            String value = parsed.getProperty(key, defaults.get(key));
            if (value != null) visible.put(key, value);
        }
        values = Map.copyOf(visible);
    }

    static MinecraftPropertyDocument parse(byte[] bytes) {
        Charset encoding = StandardCharsets.UTF_8;
        String text;
        try { text = encoding.newDecoder().decode(ByteBuffer.wrap(bytes)).toString(); }
        catch (CharacterCodingException legacy) {
            encoding = StandardCharsets.ISO_8859_1;
            text = new String(bytes, encoding);
        }
        return new MinecraftPropertyDocument(text, encoding, load(text));
    }

    Map<String, String> values() { return values; }
    String levelName() { return levelName; }

    byte[] bytes() { return text.getBytes(encoding); }

    MinecraftPropertyDocument edit(Map<String, String> changes) {
        Map<String, Entry> entries = new HashMap<>();
        Matcher ending = ENDING.matcher(text);
        String newline = null;
        int start = 0;
        while (start < text.length()) {
            int end = ending.find() ? ending.start() : text.length();
            int after = end == text.length() ? end : ending.end();
            if (newline == null && after > end) newline = text.substring(end, after);
            int first = start;
            while (first < end && " \t\f".indexOf(text.charAt(first)) >= 0) first++;
            if (first < end && text.charAt(first) != '#' && text.charAt(first) != '!') {
                int line = start;
                while (after < text.length() && continues(text, line, end)) {
                    line = after;
                    end = ending.find() ? ending.start() : text.length();
                    after = end == text.length() ? end : ending.end();
                }
                Properties entry = load(text.substring(start, after));
                for (String key : entry.stringPropertyNames()) {
                    if (changes.containsKey(key)) entries.put(key, new Entry(start, end));
                }
            }
            start = after;
        }
        StringBuilder edited = new StringBuilder(text);
        entries.entrySet().stream().sorted((a, b) -> Integer.compare(b.getValue().start(), a.getValue().start())).forEach(entry -> {
            String key = entry.getKey();
            edited.replace(entry.getValue().start(), entry.getValue().end(), key + "=" + escape(changes.get(key)));
        });
        StringBuilder added = new StringBuilder();
        for (var entry : changes.entrySet()) {
            if (!entries.containsKey(entry.getKey())) added.append(entry.getKey()).append('=').append(escape(entry.getValue())).append(newline == null ? "\n" : newline);
        }
        String result = added.append(edited).toString();
        Properties actual = load(result);
        Properties expected = load(text);
        expected.putAll(changes);
        if (!expected.equals(actual)) throw new IllegalArgumentException("Server Properties Formatting Could Not Be Preserved");
        return new MinecraftPropertyDocument(result, encoding, actual);
    }

    private static boolean continues(String text, int start, int end) {
        int slash = end;
        while (slash > start && text.charAt(slash - 1) == '\\') slash--;
        return (end - slash) % 2 == 1;
    }

    private static String escape(String value) {
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\' || c == ' ' && i == 0) result.append('\\').append(c);
            else if (c < 32 || c > 126) result.append("\\u").append(HexFormat.of().toHexDigits(c));
            else result.append(c);
        }
        return result.toString();
    }

    private static Properties load(String source) {
        Properties parsed = new Properties();
        try { parsed.load(new StringReader(source)); }
        catch (IOException failure) { throw new UncheckedIOException(failure); }
        return parsed;
    }
}
