package redxax.oxy.remotely.agent.ui;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public record AgentEmbed(String kind, String label, Map<String, String> attributes) {
    private static final Pattern DIRECTIVE = Pattern.compile("(?<![\\w:\\\\])(::?)([a-z][a-z0-9-]{0,31})\\[([^\\]\\n]{0,256})\\]\\{([^}\\n]{0,1024})\\}");
    private static final Pattern PARTIAL = Pattern.compile("(?<![\\w:\\\\])(::?[a-z][a-z0-9-]{0,31}(\\[[^\\]\\n]{0,256}(\\]\\{[^}\\n]{0,1024})?)?|::)$");
    private static final Pattern ATTRIBUTE = Pattern.compile("([a-zA-Z][a-zA-Z0-9_-]{0,31})=(\"([^\"]*)\"|'([^']*)'|(\\S+))");
    private static final List<String> LISTS = List.of("id", "name", "path", "uuid");

    sealed interface Part permits Text, Embed { }
    record Text(String markdown) implements Part { }
    record Embed(AgentEmbed embed) implements Part { }

    public AgentEmbed {
        attributes = Map.copyOf(attributes);
    }

    String attribute(String name) { return attributes.getOrDefault(name, ""); }
    String server() { return attribute("server"); }
    String key() { return kind + ":" + label + ":" + new TreeMap<>(attributes); }

    static boolean present(String text) { return text.indexOf(':') >= 0 && text.indexOf('[') >= 0; }

    static String copyText(String text) {
        if (!present(text)) return text;
        StringBuilder copied = new StringBuilder();
        String fence = "";
        String[] lines = text.split("\n", -1);
        for (int index = 0; index < lines.length; index++) {
            if (index > 0) copied.append('\n');
            String line = lines[index];
            String stripped = line.stripLeading();
            if (fence.isEmpty() && (stripped.startsWith("```") || stripped.startsWith("~~~"))) {
                fence = stripped.substring(0, 3);
                copied.append(line);
            } else if (!fence.isEmpty()) {
                if (stripped.startsWith(fence) && stripped.substring(fence.length()).isBlank()) fence = "";
                copied.append(line);
            } else {
                int cursor = 0;
                Matcher matcher = DIRECTIVE.matcher(line);
                while (matcher.find()) {
                    if (insideCode(line, matcher.start())) continue;
                    copied.append(line, cursor, matcher.start());
                    List<Part> references = new ArrayList<>();
                    expand(matcher, references);
                    for (int item = 0; item < references.size(); item++) {
                        if (item > 0) copied.append(", ");
                        AgentEmbed embed = ((Embed) references.get(item)).embed();
                        copied.append(embed.label().isBlank() ? embed.kind() : embed.label());
                    }
                    cursor = matcher.end();
                }
                copied.append(line, cursor, line.length());
            }
        }
        return copied.toString();
    }

    static List<Part> split(String text) {
        List<Part> parts = new ArrayList<>();
        StringBuilder pending = new StringBuilder();
        String fence = "";
        String[] lines = text.split("\n", -1);
        for (int index = 0; index < lines.length; index++) {
            String line = lines[index];
            boolean last = index == lines.length - 1;
            String stripped = line.stripLeading();
            if (fence.isEmpty() && (stripped.startsWith("```") || stripped.startsWith("~~~"))) {
                fence = stripped.substring(0, 3);
                pending.append(line);
            } else if (!fence.isEmpty()) {
                if (stripped.startsWith(fence) && stripped.substring(fence.length()).isBlank()) fence = "";
                pending.append(line);
            } else {
                if (last) {
                    Matcher partial = PARTIAL.matcher(line);
                    if (partial.find() && !insideCode(line, partial.start())) line = line.substring(0, partial.start());
                }
                int cursor = 0;
                Matcher matcher = DIRECTIVE.matcher(line);
                boolean embedded = false;
                while (matcher.find()) {
                    if (insideCode(line, matcher.start())) continue;
                    pending.append(line, cursor, matcher.start());
                    flush(parts, pending);
                    expand(matcher, parts);
                    cursor = matcher.end();
                    embedded = true;
                }
                String rest = line.substring(cursor);
                if (embedded && rest.isBlank()) {
                    if (!last) continue;
                } else pending.append(rest);
            }
            if (!last) pending.append('\n');
        }
        flush(parts, pending);
        return List.copyOf(parts);
    }

    private static void flush(List<Part> parts, StringBuilder pending) {
        String value = pending.toString();
        pending.setLength(0);
        if (value.isBlank()) return;
        parts.add(new Text(value.replaceAll("^\\n+|\\n+$", "")));
    }

    private static void expand(Matcher matcher, List<Part> parts) {
        String kind = matcher.group(2);
        String label = matcher.group(3).strip();
        Map<String, String> attributes = new LinkedHashMap<>();
        Matcher attribute = ATTRIBUTE.matcher(matcher.group(4));
        while (attribute.find()) {
            String value = attribute.group(3) != null ? attribute.group(3) : attribute.group(4) != null ? attribute.group(4) : attribute.group(5);
            attributes.put(attribute.group(1), value.strip());
        }
        String list = LISTS.stream().filter(name -> attributes.getOrDefault(name, "").contains(",")).findFirst().orElse("");
        List<String> labels = label.contains(",") ? List.of(label.split(",")) : List.of();
        if (list.isEmpty() && labels.size() > 1 && LISTS.stream().noneMatch(attributes::containsKey)) {
            for (String value : labels) {
                if (value.isBlank()) continue;
                Map<String, String> single = new LinkedHashMap<>(attributes);
                single.put("name", value.strip());
                parts.add(new Embed(new AgentEmbed(kind, value.strip(), single)));
            }
            return;
        }
        if (list.isEmpty()) {
            parts.add(new Embed(new AgentEmbed(kind, label, attributes)));
            return;
        }
        String[] values = attributes.get(list).split(",");
        for (int index = 0; index < values.length; index++) {
            String value = values[index].strip();
            if (value.isEmpty()) continue;
            Map<String, String> single = new LinkedHashMap<>(attributes);
            single.put(list, value);
            String itemLabel = labels.size() == values.length ? labels.get(index).strip() : value;
            parts.add(new Embed(new AgentEmbed(kind, itemLabel, single)));
        }
    }

    private static boolean insideCode(String line, int position) {
        int ticks = 0;
        for (int index = 0; index < position; index++) if (line.charAt(index) == '`') ticks++;
        return ticks % 2 == 1;
    }
}
