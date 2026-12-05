package redxax.oxy.remotely.sunscreen;

import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.MapChunk;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.MapGlyph;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.MapHover;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.MapMarker;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.MapSample;
import redxax.restudio.Remodel.graphics.RenderPending;
import redxax.restudio.Remodel.graphics.RenderUnavailable;
import redxax.restudio.Remodel.minecraft.MinecraftFont;
import redxax.restudio.Remodel.minecraft.MinecraftFont.Glyph;
import restudio.rescreen.lang.Translation;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.ITextRenderer;
import restudio.rescreen.platform.WorldHover;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.render.TextRenderer;
import restudio.rescreen.text.EmojiManager;
import restudio.rescreen.text.StyledText;
import restudio.rescreen.text.TextAdvances;
import restudio.rescreen.text.rich.RichCapabilities;
import restudio.rescreen.text.rich.RichFormat;
import restudio.rescreen.text.rich.RichStyle;
import restudio.rescreen.text.rich.RichText;
import restudio.rescreen.theme.ThemeManager;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class SunscreenText implements ITextRenderer, AutoCloseable {
    private static final String DEFAULT = "minecraft:default";
    private static final Pattern FORMAT = Pattern.compile("§(?:x(?:§[0-9a-f]){6}|#[0-9a-f]{6}|[0-9a-fik-or])", Pattern.CASE_INSENSITIVE);
    private final MinecraftFont fonts = new MinecraftFont(new SunscreenFonts());
    private final SunscreenAssets assets;
    private final Map<Key, Run> runs = new LinkedHashMap<>(128, 0.75f, true);
    private final Map<Measurement, TextAdvances> measurements = new LinkedHashMap<>(64, 0.75f, true);
    private long measuredRevision = Long.MIN_VALUE;
    private int measuredCharacters;
    private final Map<Choice, List<Glyph>> alternatives = new HashMap<>();
    private final Set<String> unavailable = new HashSet<>();
    private int characters;
    private Thread decoding;
    private volatile boolean closed;
    private IDrawContext context;
    private WorldHover mapSource;
    private List<MapChunk> mapChunks = List.of();
    private Set<Integer> mapCharacters = Set.of();

    private record Choice(String font, float width) {}
    private record Measurement(String source, String font, boolean translate) {}
    private record Key(String text, String font, boolean bold) {}
    private record Part(Glyph glyph, float x, RichStyle style, float advance) {}
    private record Run(List<Part> parts, int[] offsets) {
        int width() { return offsets[offsets.length - 1]; }
    }

    public SunscreenText(SunscreenAssets assets) { this.assets = assets; }
    public void context(IDrawContext context) { this.context = context; }

    MapHover mapHover(WorldHover hover, List<MapMarker> markers) {
        if (mapSource != hover) {
            Set<Integer> characters = new TreeSet<>();
            "0123456789- X:ZUnknownOpen Player DataBiome:Block:".codePoints().forEach(characters::add);
            hover.missing().codePoints().limit(64).forEach(characters::add);
            mapChunks = hover.chunks().stream().map(chunk -> {
                List<MapSample> samples = chunk.samples().stream().map(sample -> {
                    sample.block().codePoints().limit(64).forEach(characters::add);
                    sample.biome().codePoints().limit(64).forEach(characters::add);
                    return new MapSample(sample.block(), sample.biome());
                }).toList();
                return new MapChunk(chunk.x(), chunk.z(), samples, chunk::column);
            }).toList();
            mapCharacters = characters;
            mapSource = hover;
        }
        Set<Integer> characters = new TreeSet<>(mapCharacters);
        for (MapMarker marker : markers) {
            if (marker.name() != null) marker.name().codePoints().limit(64).forEach(characters::add);
        }
        Map<Integer, MapGlyph> glyphs = new LinkedHashMap<>();
        for (int point : characters) {
            Glyph glyph = glyph(DEFAULT, point);
            SunscreenAssets.Region region = assets.glyph(glyph);
            glyphs.put(point, new MapGlyph(region == null ? 0 : region.x(), region == null ? 0 : region.y(),
                    region == null ? 0 : region.width(), region == null ? 0 : region.height(), glyph.width(), glyph.height(),
                    glyph.top(), glyph.advance(), glyph.boldOffset()));
        }
        return new MapHover(hover.missing(), mapChunks, glyphs, ThemeManager.textShadow(true));
    }

    @Override public Object resolveFont(String font) { return font == null || font.isBlank() ? DEFAULT : font; }
    @Override public boolean supportsFont(Object font) {
        return font != null && switch (font.toString()) {
            case "minecraft:default", "minecraft:uniform", "minecraft:alt", "minecraft:illageralt", "restudio:mono", "remotely:mono" -> true;
            default -> false;
        };
    }
    @Override public RichCapabilities richCapabilities() { return RichCapabilities.STANDARD; }

    @Override public void draw(String text, int x, int y, int color, boolean shadow) { draw(context, text, x, y, color, shadow); }

    @Override public void drawRichText(String text, int x, int y, int color, boolean shadow) {
        if (context != null) RichText.cached(text).draw(context, x, y, color, shadow);
    }

    @Override public void draw(IDrawContext supplied, String text, int x, int y, int color, boolean shadow) {
        IDrawContext target = supplied == null ? context : supplied;
        if (target == null || text == null || text.isEmpty()) return;
        if (target instanceof SunscreenDrawContext draw) paint(draw, Translation.translatable(text), DEFAULT, x, y, color, shadow);
        else target.drawText(text, x, y, color, shadow);
    }

    @Override public void drawStyled(IDrawContext supplied, Object text, int x, int y, int color, boolean shadow) {
        IDrawContext target = supplied == null ? context : supplied;
        if (target == null || text == null) return;
        if (!(target instanceof SunscreenDrawContext draw)) target.drawStyledText(text, x, y, color, shadow);
        else if (text instanceof StyledText styled) paint(draw, styled.text, font(styled.font), x, y, styled.color, shadow);
        else draw(target, String.valueOf(text), x, y, color, shadow);
    }

    private void paint(SunscreenDrawContext draw, String text, String font, int x, int y, int color, boolean shadow) {
        if (text == null || text.isEmpty() || color >>> 24 == 0 && !draw.admitsTransparentPaint()) return;
        boolean shaded = ThemeManager.textShadow(shadow);
        Run run = run(EmojiManager.translate(text), font, false);
        for (Part part : run.parts) {
            Glyph glyph = part.glyph;
            RichStyle style = part.style;
            int tint = style.color() == null ? color : color & 0xFF000000 | style.color() & 0xFFFFFF;
            if (Boolean.TRUE.equals(style.obfuscated())) {
                List<Glyph> choices = obfuscated(font, glyph);
                if (!choices.isEmpty()) {
                    int seed = text.hashCode() * 31 + Float.floatToRawIntBits(part.x) + 17 * x + 47 * y;
                    float left = x + part.x;
                    if (shaded) obfuscated(draw, choices, style, left, y, part.advance, tint & 0xFF000000 | (tint & 0xFCFCFC) >> 2, seed, true);
                    obfuscated(draw, choices, style, left, y, part.advance, tint, seed, false);
                    continue;
                }
            }
            SunscreenAssets.Region region = assets.glyph(glyph);
            float left = x + part.x;
            if (shaded) {
                int shade = tint & 0xFF000000 | (tint & 0xFCFCFC) >> 2;
                paintGlyph(draw, region, glyph, style, left + glyph.boldOffset(), y + glyph.boldOffset(), part.advance, shade);
            }
            paintGlyph(draw, region, glyph, style, left, y, part.advance, tint);
        }
    }

    private static void obfuscated(SunscreenDrawContext draw, List<Glyph> choices, RichStyle style, float x, float y, float advance, int tint, int seed, boolean shadow) {
        int flags = (Boolean.TRUE.equals(style.italic()) ? 1 : 0) | (shadow ? 2 : 0);
        draw.obfuscated(choices, x, y, tint, seed, flags);
        if (Boolean.TRUE.equals(style.bold())) draw.obfuscated(choices, x, y, tint, seed, flags | 4);
        float shift = shadow ? choices.getFirst().boldOffset() : 0f;
        decorations(draw, style, x + shift, y + shift, advance, tint);
    }

    private static void paintGlyph(SunscreenDrawContext draw, SunscreenAssets.Region region, Glyph glyph, RichStyle style,
                                   float x, float y, float advance, int tint) {
        if (region != null) {
            boolean italic = Boolean.TRUE.equals(style.italic());
            draw.glyph(region, x, y + glyph.top(), glyph.width(), glyph.height(), tint, italic);
            if (Boolean.TRUE.equals(style.bold())) draw.glyph(region, x + glyph.boldOffset(), y + glyph.top(), glyph.width(), glyph.height(), tint, italic);
        }
        decorations(draw, style, x, y, advance, tint);
    }

    private static void decorations(SunscreenDrawContext draw, RichStyle style, float x, float y, float advance, int tint) {
        if (Boolean.TRUE.equals(style.underlined())) draw.fill(Math.round(x), Math.round(y + 8), Math.round(x + advance), Math.round(y + 9), tint);
        if (Boolean.TRUE.equals(style.strikethrough())) draw.fill(Math.round(x), Math.round(y + 4), Math.round(x + advance), Math.round(y + 5), tint);
    }

    private static String font(Object value) { return value == null ? DEFAULT : value.toString(); }

    @Override public int getWidth(String text) { return measured(text, DEFAULT, false); }
    @Override public int getWidth(String text, Object font) { return measured(text, font(font), false); }
    @Override public int getWidth(String text, TextRenderer.FontStyle style) {
        return measured(text, DEFAULT, style == TextRenderer.FontStyle.BOLD || style == TextRenderer.FontStyle.BOLD_ITALIC);
    }

    private int measured(String source, String font, boolean bold) {
        if (source == null || source.isEmpty()) return 0;
        return run(EmojiManager.translate(Translation.translatable(source)), font, bold).width();
    }

    @Override public synchronized TextAdvances prepareAdvances(String text, Object font) {
        long revision = TextRenderer.metricsRevision();
        if (measuredRevision != revision) {
            measurements.clear();
            measuredCharacters = 0;
            measuredRevision = revision;
        }
        Measurement key = new Measurement(text == null ? "" : text, font(font), font == null);
        TextAdvances result = measurements.get(key);
        if (result != null) return result;
        result = TextAdvances.preprocessed(key.source, key.translate, processed -> run(processed, key.font, false).offsets);
        if (key.source.length() <= 32768) {
            while (!measurements.isEmpty() && (measurements.size() >= 256 || measuredCharacters + key.source.length() > 32768)) {
                var oldest = measurements.entrySet().iterator();
                measuredCharacters -= oldest.next().getKey().source.length();
                oldest.remove();
            }
            measurements.put(key, result);
            measuredCharacters += key.source.length();
        }
        return result;
    }

    @Override public String trimToWidth(String source, int maxWidth) {
        if (source == null || source.isEmpty() || maxWidth <= 0) return "";
        String text = EmojiManager.translate(Translation.translatable(source));
        Run run = run(text, DEFAULT, false);
        for (int i = 0; i < text.length();) {
            int start = i;
            i += Character.charCount(text.codePointAt(i));
            if (run.offsets[i] > maxWidth) return text.substring(0, start);
        }
        return text;
    }

    private synchronized Run run(String text, String name, boolean initialBold) {
        Key key = new Key(text, name, initialBold);
        Run resident = runs.get(key);
        if (resident != null) return resident;
        List<Part> parts = new ArrayList<>();
        int[] offsets = new int[text.length() + 1];
        RichFormat style = new RichFormat();
        if (initialBold) style.split("§l");
        Matcher matcher = null;
        float x = 0;
        for (int index = 0; index < text.length();) {
            int point = text.codePointAt(index);
            int end = index + Character.charCount(point);
            if (point == '§') {
                if (matcher == null) matcher = FORMAT.matcher(text);
                if (matcher.region(index, text.length()).lookingAt()) {
                    String token = matcher.group();
                    style.split(token.equalsIgnoreCase("§i") ? "§o" : token);
                    end = matcher.end();
                    Arrays.fill(offsets, index + 1, end + 1, (int) Math.ceil(x));
                    index = end;
                    continue;
                }
            }
            Glyph glyph = glyph(name, point);
            float advance = glyph.advance() + (Boolean.TRUE.equals(style.style().bold()) ? glyph.boldOffset() : 0);
            parts.add(new Part(glyph, x, style.style(), advance));
            if (end > index + 1) offsets[index + 1] = (int) Math.ceil(x);
            x += advance;
            offsets[end] = (int) Math.ceil(x);
            index = end;
        }
        Run result = new Run(List.copyOf(parts), offsets);
        if (text.length() <= 32768) {
            while (!runs.isEmpty() && (runs.size() >= 512 || characters + text.length() > 32768)) {
                var oldest = runs.entrySet().iterator();
                characters -= oldest.next().getKey().text.length();
                oldest.remove();
            }
            runs.put(key, result);
            characters += text.length();
        }
        return result;
    }

    private Glyph glyph(String name, int point) {
        synchronized (fonts) {
            try {
                Glyph value = null;
                if (!DEFAULT.equals(name) && !unavailable.contains(name)) {
                    try { value = fonts.glyph(name, point); }
                    catch (RenderUnavailable missing) { unavailable.add(name); }
                }
                if (value == null) value = fonts.glyph(DEFAULT, point);
                return value == null ? fonts.missing() : value;
            } catch (RenderPending pending) {
                if (decoding == null && !closed) decoding = Thread.ofVirtual().name("Sunscreen Unicode Font").start(() -> finishFont(name, point));
                return fonts.missing();
            }
        }
    }

    private void finishFont(String name, int point) {
        try {
            while (!closed) {
                synchronized (fonts) {
                    try {
                        if (unavailable.contains(name) || fonts.glyph(name, point) == null) fonts.glyph(DEFAULT, point);
                        break;
                    } catch (RenderPending pending) {
                        continue;
                    }
                }
            }
        } finally {
            synchronized (this) {
                if (!closed) {
                    runs.clear();
                    characters = 0;
                    alternatives.clear();
                }
                synchronized (fonts) { decoding = null; }
            }
            if (!closed) {
                TextRenderer.invalidateMetrics();
                FrameSchedule.request();
            }
        }
    }

    private synchronized List<Glyph> obfuscated(String font, Glyph original) {
        Choice key = new Choice(font, original.advance());
        return alternatives.computeIfAbsent(key, choice -> {
            List<Glyph> result = new ArrayList<>();
            for (int point = 33; point <= 126; point++) {
                Glyph candidate = glyph(font, point);
                if (candidate.image() != null && candidate.advance() == choice.width) result.add(candidate);
            }
            return result;
        });
    }

    @Override public synchronized void close() {
        closed = true;
        context = null;
        runs.clear();
        measurements.clear();
        alternatives.clear();
        synchronized (fonts) { fonts.close(); }
    }
}
