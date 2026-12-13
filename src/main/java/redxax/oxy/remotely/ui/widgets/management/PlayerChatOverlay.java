package redxax.oxy.remotely.ui.widgets.management;

import redxax.oxy.remotely.util.AsyncTools;
import redxax.oxy.remotely.util.TaskSchedulers;
import redxax.restudio.Remodel.graphics.RenderPending;
import restudio.rescreen.game.MinecraftGameAssets;
import restudio.rescreen.game.tooltip.MinecraftTextComponent;
import restudio.rescreen.game.tooltip.MinecraftTextComponents;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.ITextRenderer;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.render.TextRenderer;
import restudio.rescreen.text.rich.MinecraftText;
import restudio.rescreen.text.rich.RichStyle;
import restudio.rescreen.text.rich.RichText;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.util.SimpleJsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

public final class PlayerChatOverlay {
    private static final int MAX_LINES = 100;
    private static final int LINE_HEIGHT = 9;
    private static final long TICK_NANOS = 50_000_000L;
    private final Supplier<MinecraftGameAssets> assetSource;
    private final Deque<Message> messages = new ArrayDeque<>();
    private MinecraftGameAssets assets;
    private long assetRevision = Long.MIN_VALUE;
    private long readinessRevision = Long.MIN_VALUE;
    private long languageGeneration;
    private long languageRevision = Long.MIN_VALUE;
    private boolean languageLoading;
    private boolean languageReady;
    private Map<String, String> translations = Map.of();
    private long version;
    private Layout layout;

    private record Message(MinecraftTextComponent component, String fallback, long addedAt) {}
    private record Unit(RichText.Glyph glyph, Object font, float width) {}
    private record Line(Message message, List<Unit> glyphs) {}
    private record Layout(long version, ITextRenderer renderer, long metrics, int width, List<Line> lines) {}

    public PlayerChatOverlay(Supplier<MinecraftGameAssets> assetSource) {
        this.assetSource = assetSource;
    }

    public void accept(String component, String fallback) {
        String plain = fallback == null ? "" : fallback;
        if ((component == null || component.isBlank()) && plain.isBlank()) return;
        MinecraftTextComponent text = component == null || component.isBlank() ? MinecraftTextComponents.literal(plain) : MinecraftTextComponents.fromJson(component);
        if (!text.hasText() && text.raw().isEmpty()) text = MinecraftTextComponents.literal(plain);
        add(text, plain);
    }

    public void acceptCommand(String command) {
        if (command == null || command.isBlank()) return;
        String value = command.startsWith("/") ? command : "/" + command;
        MinecraftTextComponent text = MinecraftTextComponents.fromMap(Map.of("text", "[Command] ", "color", "yellow",
                "extra", List.of(Map.of("text", value, "color", "white"))));
        add(text, "[Command] " + value);
    }

    private void add(MinecraftTextComponent text, String plain) {
        messages.addFirst(new Message(text, plain, System.nanoTime()));
        while (messages.size() > MAX_LINES) messages.removeLast();
        version++;
    }

    public void clear() {
        messages.clear();
        layout = null;
        version++;
    }

    public void draw(IDrawContext context, int x, int y, int width, int height) {
        draw(context, x, y, width, height, 1f);
    }

    public void draw(IDrawContext context, int x, int y, int width, int height, float opacity) {
        draw(context, x, y, width, height, opacity, false);
    }

    public void draw(IDrawContext context, int x, int y, int width, int height, float opacity, boolean typing) {
        if (context == null || width <= 8 || height < LINE_HEIGHT || messages.isEmpty()) return;
        float visible = Float.isFinite(opacity) ? Math.clamp(opacity, 0f, 1f) : 0f;
        if (visible == 0f) return;
        long now = System.nanoTime();
        if (!typing && age(messages.getFirst(), now) >= 200) return;
        syncAssets();
        List<Line> lines = layout(width - 8).lines();
        int count = Math.min(lines.size(), height / LINE_HEIGHT);
        context.pushScissorState();
        try {
            context.enableScissor(x, y, x + width, y + height);
            for (int index = count - 1; index >= 0; index--) {
                Line line = lines.get(index);
                double fade = typing ? 1d : Math.clamp((1d - age(line.message(), now) / 200d) * 10d, 0d, 1d);
                fade = fade * fade * visible;
                int alpha = (int) (255 * fade);
                if (alpha == 0) continue;
                int bottom = y + height - index * LINE_HEIGHT;
                context.fill(x, bottom - LINE_HEIGHT, x + width, bottom, (int) (127.5 * fade) << 24);
                float left = x + 4;
                for (Unit unit : line.glyphs()) {
                    unit.glyph().drawAt(context, left, bottom - 8, alpha << 24 | 0xFFFFFF, true, unit.font(), null);
                    left += unit.width();
                }
            }
        } finally {
            context.popScissorState();
        }
    }

    private long age(Message message, long now) {
        return Math.max(0L, (now - message.addedAt()) / TICK_NANOS);
    }

    private Layout layout(int width) {
        ITextRenderer renderer = TextRenderer.getTr();
        long metrics = TextRenderer.metricsRevision();
        if (layout != null && layout.version() == version && layout.renderer() == renderer && layout.metrics() == metrics && layout.width() == width) return layout;
        List<Line> lines = new ArrayList<>();
        for (Message message : messages) {
            List<Unit> glyphs = new ArrayList<>();
            flatten(message.component(), RichStyle.EMPTY, null, renderer, glyphs, 0);
            if (glyphs.isEmpty()) append(message.fallback(), RichStyle.EMPTY, null, renderer, glyphs);
            List<List<Unit>> wrapped = wrap(glyphs, width);
            for (int index = wrapped.size() - 1; index >= 0 && lines.size() < MAX_LINES; index--) lines.add(new Line(message, wrapped.get(index)));
            if (lines.size() == MAX_LINES) break;
        }
        layout = new Layout(version, renderer, metrics, width, List.copyOf(lines));
        return layout;
    }

    private List<List<Unit>> wrap(List<Unit> glyphs, int width) {
        Deque<List<Unit>> lines = new ArrayDeque<>();
        List<Unit> line = new ArrayList<>();
        float used = 0;
        int space = -1;
        for (int index = 0; index < glyphs.size(); index++) {
            Unit glyph = glyphs.get(index);
            if (glyph.glyph().text().equals("\n")) {
                addLine(lines, line);
                line = new ArrayList<>();
                used = 0;
                space = -1;
                continue;
            }
            if (used + glyph.width() > width && !line.isEmpty()) {
                if (space >= 0) {
                    addLine(lines, line.subList(0, space));
                    line = new ArrayList<>(line.subList(space + 1, line.size()));
                } else {
                    addLine(lines, line);
                    line = new ArrayList<>();
                }
                used = 0;
                space = -1;
                for (int offset = 0; offset < line.size(); offset++) {
                    used += line.get(offset).width();
                    if (line.get(offset).glyph().text().equals(" ")) space = offset;
                }
                if (glyph.glyph().text().equals(" ") && line.isEmpty()) continue;
            }
            line.add(glyph);
            used += glyph.width();
            if (glyph.glyph().text().equals(" ")) space = line.size() - 1;
        }
        addLine(lines, line);
        return List.copyOf(lines);
    }

    private void addLine(Deque<List<Unit>> lines, List<Unit> line) {
        lines.addLast(List.copyOf(line));
        while (lines.size() > MAX_LINES) lines.removeFirst();
    }

    private void flatten(MinecraftTextComponent component, RichStyle inherited, Object inheritedFont, ITextRenderer renderer, List<Unit> glyphs, int depth) {
        if (component == null || depth > 64) return;
        RichStyle style = style(component, inherited);
        Object font = component.font() == null ? inheritedFont : component.font();
        if (component.text() != null) append(component.text(), style, font, renderer, glyphs);
        else if (component.translate() != null) {
            String pattern = translations.getOrDefault(component.translate(), component.fallback() == null ? component.translate() : component.fallback());
            translated(pattern, component.with(), style, font, renderer, glyphs, depth);
        } else if (component.raw().get("keybind") instanceof String key) append(translations.getOrDefault(key, key), style, font, renderer, glyphs);
        else if (component.fallback() != null) append(component.fallback(), style, font, renderer, glyphs);
        for (MinecraftTextComponent child : component.extra()) flatten(child, style, font, renderer, glyphs, depth + 1);
    }

    private void translated(String pattern, List<MinecraftTextComponent> arguments, RichStyle style, Object font, ITextRenderer renderer, List<Unit> glyphs, int depth) {
        int argument = 0;
        int start = 0;
        for (int index = 0; index < pattern.length(); index++) {
            if (pattern.charAt(index) != '%' || index + 1 >= pattern.length()) continue;
            int end = index + 1;
            int selected = -1;
            if (pattern.charAt(end) == '%') {
                append(pattern.substring(start, index) + "%", style, font, renderer, glyphs);
                start = ++end;
                index = end - 1;
                continue;
            }
            while (end < pattern.length() && Character.isDigit(pattern.charAt(end))) end++;
            if (end > index + 1 && end < pattern.length() && pattern.charAt(end) == '$') {
                try { selected = Integer.parseInt(pattern.substring(index + 1, end)) - 1; } catch (NumberFormatException ignored) { }
                end++;
            }
            if (end >= pattern.length() || pattern.charAt(end) != 's') continue;
            append(pattern.substring(start, index), style, font, renderer, glyphs);
            if (selected < 0) selected = argument++;
            if (selected >= 0 && selected < arguments.size()) flatten(arguments.get(selected), style, font, renderer, glyphs, depth + 1);
            else append(pattern.substring(index, end + 1), style, font, renderer, glyphs);
            start = end + 1;
            index = end;
        }
        append(pattern.substring(start), style, font, renderer, glyphs);
    }

    private void append(String text, RichStyle inherited, Object font, ITextRenderer renderer, List<Unit> glyphs) {
        String literal = text.replace("\r\n", "\n").replace('\r', '\n').replace("\\", "\\\\").replace("<", "\\<");
        for (RichText.Glyph part : RichText.parse(literal).glyphs()) {
            RichStyle own = part.style();
            RichStyle style = new RichStyle(own.color() == null ? inherited.color() : own.color(), null,
                    own.bold() == null ? inherited.bold() : own.bold(), own.italic() == null ? inherited.italic() : own.italic(),
                    own.underlined() == null ? inherited.underlined() : own.underlined(), own.strikethrough() == null ? inherited.strikethrough() : own.strikethrough(),
                    own.obfuscated() == null ? inherited.obfuscated() : own.obfuscated(), null, null);
            RichText.Glyph glyph = new RichText.Glyph(part.text(), style, null);
            Float advance = MinecraftText.advance(glyph, font);
            glyphs.add(new Unit(glyph, font, glyph.text().equals("\n") ? 0 : advance == null ? renderer.getGlyphWidth(glyph, font) : advance));
        }
    }

    private RichStyle style(MinecraftTextComponent component, RichStyle parent) {
        return new RichStyle(component.color() == null ? parent.color() : component.color(), null,
                component.bold() == null ? parent.bold() : component.bold(), component.italic() == null ? parent.italic() : component.italic(),
                component.underlined() == null ? parent.underlined() : component.underlined(), component.strikethrough() == null ? parent.strikethrough() : component.strikethrough(),
                component.obfuscated() == null ? parent.obfuscated() : component.obfuscated(), null, null);
    }

    private void syncAssets() {
        MinecraftGameAssets next = assetSource == null ? MinecraftGameAssets.EMPTY : assetSource.get();
        if (next == null) next = MinecraftGameAssets.EMPTY;
        long revision = next.contentRevision();
        long readiness = next.revision();
        if (assets != next || assetRevision != revision) {
            assets = next;
            assetRevision = revision;
            readinessRevision = Long.MIN_VALUE;
            translations = Map.of();
            languageGeneration++;
            languageLoading = false;
            languageReady = false;
            languageRevision = Long.MIN_VALUE;
        }
        if (readinessRevision != readiness) {
            readinessRevision = readiness;
            version++;
        }
        if (languageLoading || languageReady || languageRevision == readiness || next == MinecraftGameAssets.EMPTY) return;
        languageLoading = true;
        languageRevision = readiness;
        long generation = languageGeneration;
        MinecraftGameAssets source = next;
        AsyncTools.supply(TaskSchedulers.current(), () -> language(source)).whenComplete((language, failure) -> ScreenManager.getInstance().execute(() -> {
            if (languageGeneration != generation || assets != source || assetRevision != revision) return;
            languageLoading = false;
            Throwable problem = failure;
            while (problem != null && problem.getCause() != null) problem = problem.getCause();
            languageReady = !(problem instanceof RenderPending);
            translations = failure == null && language != null ? language : Map.of();
            version++;
            FrameSchedule.request();
        }));
    }

    private Map<String, String> language(MinecraftGameAssets source) {
        try {
            String json = new String(source.readBytes(source.asset("minecraft", "lang/en_us.json")), StandardCharsets.UTF_8);
            Map<String, String> result = new HashMap<>();
            for (Map.Entry<String, Object> entry : new SimpleJsonParser(json).parse().entrySet()) {
                if (entry.getValue() instanceof String text) result.put(entry.getKey(), text);
            }
            return Map.copyOf(result);
        } catch (RenderPending pending) {
            throw pending;
        } catch (IOException | RuntimeException ignored) {
            return Map.of();
        }
    }
}
