package redxax.oxy.remotely.packcontent;

import redxax.restudio.Remodel.minecraft.MinecraftFont;

import java.util.Map;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class NexoPackText implements PackSources.Text {
    private static final Pattern SHIFT = Pattern.compile("<shift:([-+]?\\d+)>");
    private static final Pattern PLACEHOLDER = Pattern.compile("%nexo_([A-Za-z0-9_./:+-]+)%");
    private final NexoGlyphCatalog catalog = new NexoGlyphCatalog();
    private final String defaultFont;
    private final List<PackContentDiagnostic> diagnostics;

    NexoPackText(Map<String, GlyphDefinition> glyphs, String defaultFont) { this(glyphs, defaultFont, List.of()); }

    NexoPackText(Map<String, GlyphDefinition> glyphs, String defaultFont, List<PackContentDiagnostic> diagnostics) {
        catalog.replace(glyphs);
        this.defaultFont = defaultFont;
        this.diagnostics = List.copyOf(diagnostics);
    }

    @Override public List<PackContentDiagnostic> diagnostics() { return diagnostics; }

    @Override public String resolve(String value, MinecraftFont font) {
        if (value.contains("%nexo_")) {
            Matcher placeholders = PLACEHOLDER.matcher(value);
            StringBuilder replaced = new StringBuilder();
            while (placeholders.find()) {
                String id = placeholders.group(1);
                String replacement = id.startsWith("shift_") && id.substring(6).matches("[-+]?\\d+") ? "<shift:" + id.substring(6) + ">"
                    : catalog.get(id) != null ? "<glyph:" + id + ">" : placeholders.group();
                placeholders.appendReplacement(replaced, Matcher.quoteReplacement(replacement));
            }
            placeholders.appendTail(replaced);
            value = replaced.toString();
        }
        if (!value.contains("<glyph:") && !value.contains("<g:") && !value.contains("<shift:")) return value;
        StringBuilder result = new StringBuilder();
        int cursor = 0;
        for (GlyphTagMatch match : catalog.parse(value)) {
            if (value.charAt(match.start()) != '<') continue;
            if (escaped(value, match.start())) continue;
            GlyphDefinition glyph = catalog.materialized(match.glyphId());
            if (glyph == null) continue;
            GlyphDefinition target = catalog.resolved(catalog.get(match.glyphId()));
            int[] points = NexoGlyphText.charRows(NexoGlyphText.characters(target)).stream().flatMapToInt(String::codePoints).toArray();
            int first = match.indexStart() == null ? 0 : match.indexStart();
            int last = match.indexEnd() == null ? first : match.indexEnd();
            if (first < 0 || last >= points.length) throw new IllegalArgumentException("Glyph Index Is Unavailable: " + glyph.id());
            result.append(value, cursor, match.start());
            String[] options = value.substring(match.start() + 1, match.end() - 1).split(":");
            int optionStart = options.length > 2 && options[1].equalsIgnoreCase("nexo") ? 3 : 2;
            boolean colorable = Arrays.stream(options).skip(optionStart).anyMatch(option -> option.equalsIgnoreCase("colorable") || option.equalsIgnoreCase("c"));
            Object configured = glyph.raw().getOrDefault("color", "white");
            String color = colorable ? null : configured instanceof Number number ? "#" + Integer.toHexString(0x1000000 | number.intValue() & 0xFFFFFF).substring(1) : configured.toString();
            String shadow = null;
            for (int option = optionStart; option + 1 < options.length; option++) if (options[option].equalsIgnoreCase("shadow") || options[option].equalsIgnoreCase("s")) shadow = options[option + 1];
            if (color != null) result.append("<color:").append(color).append('>');
            if (shadow != null) result.append("<shadow:").append(shadow).append('>');
            for (int index = first; index <= last; index++) {
                String name = glyph.font();
                if (name == null || name.isBlank()) name = defaultFont;
                if (name == null || name.isBlank()) name = font.findFont(points[index]);
                if (name == null) throw new IllegalArgumentException("Glyph Font Is Unavailable: " + glyph.id());
                if (!name.contains(":")) name = "minecraft:" + name;
                result.append("<font:").append(name).append('>').appendCodePoint(points[index]).append("</font>");
            }
            if (shadow != null) result.append("</shadow>");
            if (color != null) result.append("</color>");
            cursor = match.end();
        }
        result.append(value, cursor, value.length());
        Matcher shifts = SHIFT.matcher(result);
        StringBuilder shifted = new StringBuilder();
        while (shifts.find()) {
            if (escaped(result, shifts.start())) continue;
            String replacement = "<font:nexo:shift>" + font.shift("nexo:shift", Integer.parseInt(shifts.group(1))) + "</font>";
            shifts.appendReplacement(shifted, Matcher.quoteReplacement(replacement));
        }
        shifts.appendTail(shifted);
        return shifted.toString();
    }

    private static boolean escaped(CharSequence value, int offset) {
        int count = 0;
        while (offset > 0 && value.charAt(--offset) == '\\') count++;
        return count % 2 != 0;
    }
}
