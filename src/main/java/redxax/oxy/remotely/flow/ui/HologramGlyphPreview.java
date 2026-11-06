package redxax.oxy.remotely.flow.ui;

import redxax.restudio.Remodel.math.Matrix4f;
import redxax.restudio.Remodel.minecraft.MinecraftScene;
import restudio.resync.hologram.HologramDefinition.TextAnimation;
import restudio.resync.hologram.HologramDefinition.Transform;
import restudio.resync.hologram.HologramGlyphLayout;
import restudio.resync.hologram.HologramGlyphMotion;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

final class HologramGlyphPreview {
    private record Letter(int point, MinecraftScene.Span span) {}
    private record Glyph(int index, double x, double y, MinecraftScene.Text text) {}

    private static final class Prepared {
        private final MinecraftScene.Text text;
        private final List<Letter> characters;
        private final Map<String, Set<Integer>> request;
        private final String unsupported;
        private MinecraftScene.FontMetrics metrics;
        private long revision = Long.MIN_VALUE;
        private MinecraftScene.Text background;
        private List<Glyph> glyphs;
        private String diagnostic;
        private MinecraftScene.Node parent;
        private TextAnimation animation;
        private double tick;
        private List<MinecraftScene.Node> nodes;

        private Prepared(MinecraftScene.Text text) {
            this.text = text;
            List<Letter> characters = new ArrayList<>();
            Map<String, Set<Integer>> request = new LinkedHashMap<>();
            String unsupported = text.name() ? "Character Motion Requires A Text Display" : "";
            StringBuilder source = new StringBuilder();
            int visible = 0;
            for (MinecraftScene.Span span : text.spans()) {
                source.append(span.text());
                if (span.image() != null) unsupported = "Character Motion Does Not Support Inline Images";
                Set<Integer> points = request.computeIfAbsent(font(span.font()), ignored -> new LinkedHashSet<>());
                for (int offset = 0; offset < span.text().length();) {
                    int point = span.text().codePointAt(offset);
                    offset += Character.charCount(point);
                    characters.add(new Letter(point, span));
                    if (point != '\n') {
                        visible++;
                        points.add(point);
                    }
                }
            }
            if (source.toString().codePoints().anyMatch(HologramGlyphPreview::bidirectional)) unsupported = "Character Motion Requires Text Without Bidirectional Shaping";
            if (visible > 512 || characters.size() > 4096) unsupported = "Character Motion Supports Up To 512 Characters";
            this.characters = List.copyOf(characters);
            this.request = own(request);
            this.unsupported = unsupported;
            diagnostic = unsupported;
        }
    }

    private final Map<String, Prepared> prepared = new LinkedHashMap<>();
    private final Map<String, Map<String, Set<Integer>>> observed = new LinkedHashMap<>();
    private final Map<String, String> requestErrors = new LinkedHashMap<>();
    private Map<String, Set<Integer>> request = Map.of();
    private boolean requestChanged;
    private String requestDiagnostic = "";

    boolean prepare(String key, MinecraftScene.Text text, MinecraftScene.FontMetrics metrics) {
        Objects.requireNonNull(key);
        Objects.requireNonNull(text);
        Objects.requireNonNull(metrics);
        Prepared value = prepared.get(key);
        if (value == null || !value.text.equals(text)) {
            value = new Prepared(text);
            prepared.put(key, value);
            if (value.unsupported.isEmpty()) observe(key, value.request);
        }
        if (!value.unsupported.isEmpty()) return false;
        request();
        if (!requestDiagnostic.isEmpty()) return false;
        if (value.glyphs != null && value.revision == metrics.revision()) return true;
        if (value.metrics == metrics) return false;
        value.metrics = metrics;
        value.glyphs = null;
        value.background = null;
        value.nodes = null;
        if (!metrics.ready()) {
            value.diagnostic = metrics.failed() ? metrics.diagnostic() : "Loading Character Font Metrics";
            return false;
        }
        List<HologramGlyphLayout.Glyph> advances = new ArrayList<>();
        for (Letter character : value.characters) {
            if (character.point() == '\n') {
                advances.add(new HologramGlyphLayout.Glyph(0, false, true));
                continue;
            }
            String font = font(character.span().font());
            MinecraftScene.GlyphAdvance advance = metrics.fonts().getOrDefault(font, Map.of()).get(character.point());
            if (advance == null) {
                value.diagnostic = "Font Metrics Are Missing For " + font + " U+" + Integer.toHexString(character.point()).toUpperCase();
                return false;
            }
            advances.add(new HologramGlyphLayout.Glyph(advance.advance(), character.span().bold() ? advance.boldOffset() : 0,
                character.point() == ' ', false));
        }
        HologramGlyphLayout.Layout layout = HologramGlyphLayout.layout(advances, text.lineWidth(), text.alignment());
        List<Glyph> glyphs = new ArrayList<>();
        for (HologramGlyphLayout.Position position : layout.glyphs()) {
            Letter character = value.characters.get(position.index());
            MinecraftScene.Span span = character.span();
            MinecraftScene.Span glyph = new MinecraftScene.Span(new String(Character.toChars(character.point())), span.font(), span.color(),
                span.bold(), span.italic(), span.underline(), span.strike(), span.obfuscated(), null, span.shadowColor());
            MinecraftScene.Text content = new MinecraftScene.Text(List.of(glyph), 2048, "center", 0, text.shadow(), text.seeThrough(), false);
            glyphs.add(new Glyph(position.index(), position.x(), position.y(), content));
        }
        List<MinecraftScene.Span> invisible = new ArrayList<>();
        for (MinecraftScene.Span span : text.spans()) invisible.add(new MinecraftScene.Span(span.text(), span.font(), 0,
            span.bold(), span.italic(), false, false, false, null, 0));
        value.background = new MinecraftScene.Text(invisible, text.lineWidth(), text.alignment(), text.background(), false, text.seeThrough(), false);
        value.glyphs = List.copyOf(glyphs);
        value.revision = metrics.revision();
        value.diagnostic = "";
        return true;
    }

    Map<String, Set<Integer>> request() {
        if (!requestChanged) return request;
        Map<String, Set<Integer>> next = new LinkedHashMap<>();
        requestDiagnostic = requestErrors.values().stream().findFirst().orElse("");
        int total = 0;
        for (Map<String, Set<Integer>> owner : observed.values()) {
            for (Map.Entry<String, Set<Integer>> font : owner.entrySet()) {
                Set<Integer> points = next.computeIfAbsent(font.getKey(), ignored -> new LinkedHashSet<>());
                for (int point : font.getValue()) {
                    if (points.add(point)) total++;
                }
                if (next.size() > 16 || points.size() > 4096 || total > 8192) requestDiagnostic = "Character Font Capture Supports Up To 16 Fonts And 8192 Characters";
                if (!requestDiagnostic.isEmpty()) break;
            }
            if (!requestDiagnostic.isEmpty()) break;
        }
        request = requestDiagnostic.isEmpty() ? own(next) : Map.of();
        requestChanged = false;
        return request;
    }

    String diagnostic(String key) {
        request();
        if (!requestDiagnostic.isEmpty()) return requestDiagnostic;
        Prepared value = prepared.get(key);
        return value == null ? "Character Preview Is Not Prepared" : value.diagnostic;
    }

    List<MinecraftScene.Node> nodes(String key, MinecraftScene.Node parent, TextAnimation animation, double tick) {
        Objects.requireNonNull(parent);
        Objects.requireNonNull(animation);
        request();
        Prepared value = prepared.get(key);
        if (!animation.spatial() || !requestDiagnostic.isEmpty() || value == null || value.glyphs == null || !value.text.equals(parent.content())) return List.of(parent);
        if (value.parent == parent && animation.equals(value.animation) && value.tick == tick && value.nodes != null) return value.nodes;
        List<MinecraftScene.Node> nodes = new ArrayList<>();
        Matrix4f pose = parent.transform();
        nodes.add(node(parent, value.background, pose));
        for (Glyph glyph : value.glyphs) {
            Transform motion = HologramGlyphMotion.sample(animation, glyph.index(), value.characters.size(), tick);
            Matrix4f transform = new Matrix4f(pose).translate((float) glyph.x(), (float) glyph.y(), 0.001f)
                .translate((float) motion.translation().x(), (float) motion.translation().y(), (float) motion.translation().z())
                .rotateXYZ((float) Math.toRadians(motion.rotation().x()), (float) Math.toRadians(motion.rotation().y()), (float) Math.toRadians(motion.rotation().z()))
                .scale((float) motion.scale().x(), (float) motion.scale().y(), (float) motion.scale().z());
            nodes.add(node(parent, glyph.text(), transform));
        }
        value.parent = parent;
        value.animation = animation;
        value.tick = tick;
        value.nodes = List.copyOf(nodes);
        return value.nodes;
    }

    void retain(Set<String> keys) {
        prepared.keySet().retainAll(keys);
        if (observed.keySet().retainAll(keys)) requestChanged = true;
        if (requestErrors.keySet().retainAll(keys)) requestChanged = true;
    }

    void clear() {
        prepared.clear();
        observed.clear();
        requestErrors.clear();
        request = Map.of();
        requestChanged = false;
        requestDiagnostic = "";
    }

    private static MinecraftScene.Node node(MinecraftScene.Node parent, MinecraftScene.Text content, Matrix4f transform) {
        return new MinecraftScene.Node(parent.id(), content, transform, parent.billboard(), false, 0, parent.x(), parent.y(), parent.z(), parent.opacity());
    }

    private void observe(String key, Map<String, Set<Integer>> fonts) {
        Map<String, Set<Integer>> owner = observed.computeIfAbsent(key, ignored -> new LinkedHashMap<>());
        int total = owner.values().stream().mapToInt(Set::size).sum();
        for (Map.Entry<String, Set<Integer>> font : fonts.entrySet()) {
            if (!owner.containsKey(font.getKey()) && owner.size() >= 16) {
                requestErrors.put(key, "Character Font Capture Supports Up To 16 Fonts");
                requestChanged = true;
                return;
            }
            Set<Integer> points = owner.computeIfAbsent(font.getKey(), ignored -> new LinkedHashSet<>());
            Set<Integer> incoming = new LinkedHashSet<>(font.getValue());
            for (int point = 32; point <= 126; point++) incoming.add(point);
            for (int point : incoming) {
                if (points.contains(point)) continue;
                if (points.size() >= 4096 || total >= 8192) {
                    requestErrors.put(key, "Character Font Capture Supports Up To 4096 Characters Per Font And 8192 Characters Total");
                    requestChanged = true;
                    return;
                }
                points.add(point);
                total++;
                requestChanged = true;
            }
        }
    }

    private static boolean bidirectional(int point) {
        byte direction = Character.getDirectionality(point);
        return direction == Character.DIRECTIONALITY_RIGHT_TO_LEFT || direction == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC
            || direction == Character.DIRECTIONALITY_RIGHT_TO_LEFT_EMBEDDING || direction == Character.DIRECTIONALITY_RIGHT_TO_LEFT_OVERRIDE
            || direction == Character.DIRECTIONALITY_ARABIC_NUMBER || direction == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ISOLATE;
    }

    private static String font(String font) {
        if (font == null || font.isBlank()) return "minecraft:default";
        return font.contains(":") ? font : "minecraft:" + font;
    }

    private static Map<String, Set<Integer>> own(Map<String, Set<Integer>> values) {
        Map<String, Set<Integer>> owned = new LinkedHashMap<>();
        values.forEach((font, points) -> owned.put(font, Collections.unmodifiableSet(new LinkedHashSet<>(points))));
        return Collections.unmodifiableMap(owned);
    }
}
