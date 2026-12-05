package redxax.oxy.remotely.sunscreen.api;

import java.util.List;
import java.util.Map;
import java.util.function.IntUnaryOperator;

public record SunscreenFrame(int width, int height, List<Op> operations) {
    public SunscreenFrame {
        operations = List.copyOf(operations);
    }

    public sealed interface Op permits ObfuscatedGlyph, Notice, NoticeImage, Quad, SunscreenMesh, Interaction, Scroll, Scrollbar, TextRows, TextRange, Caret, AreaSelection, Dropdown, Cursor, MenuClose, Entrance, MapViewport, TabClosing, LayoutMotion, ToggleKnob {
    }

    public record MapViewport(int identity, Clip bounds, Clip resident, float centerX, float centerY, float zoom,
                              float targetX, float targetY, float targetZoom, float minimumZoom, float maximumZoom,
                              float zoomRate, float panRate, float wheelScale, float controlScale, boolean pan, boolean wheel,
                              List<Clip> controls, List<Quad> terrain, List<MapMarker> markers, MapHover hover) implements Op {
        public MapViewport(int identity, Clip bounds, Clip resident, float centerX, float centerY, float zoom,
                           float targetX, float targetY, float targetZoom, float minimumZoom, float maximumZoom,
                           float zoomRate, float panRate, float wheelScale, float controlScale, boolean pan, boolean wheel,
                           List<Clip> controls, List<Quad> terrain, List<MapMarker> markers) {
            this(identity, bounds, resident, centerX, centerY, zoom, targetX, targetY, targetZoom, minimumZoom, maximumZoom,
                    zoomRate, panRate, wheelScale, controlScale, pan, wheel, controls, terrain, markers, null);
        }

        public MapViewport {
            controls = List.copyOf(controls);
            terrain = List.copyOf(terrain);
            markers = List.copyOf(markers);
        }
    }

    public record MapMarker(float x, float y, List<Quad> paints, String name, float radius) {
        public MapMarker(float x, float y, List<Quad> paints) { this(x, y, paints, null, 0); }
        public MapMarker { paints = List.copyOf(paints); }
    }

    public record MapHover(String missing, List<MapChunk> chunks, Map<Integer, MapGlyph> glyphs, boolean shadow) {
        public MapHover {
            chunks = List.copyOf(chunks);
            glyphs = Map.copyOf(glyphs);
        }
    }

    public record MapChunk(int x, int z, List<MapSample> samples, IntUnaryOperator column) {
        public MapChunk { samples = List.copyOf(samples); }
    }

    public record MapSample(String block, String biome) {}

    public record MapGlyph(int u, int v, int tw, int th, float width, float height, float top, float advance, float shade) {}

    public record TextRows(int firstLine, int count, float top, float lineHeight, Clip clip, List<Op> content) implements Op {
        public TextRows { content = List.copyOf(content); }
    }

    public record Entrance(int identity, float delay, float rate, float x, float y, PopupMotion popup, List<Op> content) implements Op {
        public Entrance(int identity, float delay, float rate, float x, float y, List<Op> content) {
            this(identity, delay, rate, x, y, null, content);
        }

        public Entrance { content = List.copyOf(content); }
    }

    public record PopupMotion(Clip bounds, Clip start, Clip close, float movementRate, float expansionRate, float closeRate, boolean closing) {}

    public record LayoutDrag(Clip hit, float position, float minimum, float maximum, boolean horizontal) {}

    public record LayoutMotion(int identity, Clip source, Clip start, Clip target, float movement, float expansion, LayoutDrag drag, List<Op> content) implements Op {
        public LayoutMotion { content = List.copyOf(content); }
    }

    public record ToggleKnob(int identity, Clip hit, float position, float travel, float speed, boolean on, List<Op> content) implements Op {
        public ToggleKnob { content = List.copyOf(content); }
    }

    public record TabClosing(int identity, int attempt, Clip bounds, Clip hit, float anchorX, float anchorY, float speed, boolean closing, List<Op> content) implements Op {
        public TabClosing { content = List.copyOf(content); }
    }

    public record MenuClose(int view, int key, int target, int targetKey, Clip hit, Clip files, MenuPending pending) implements Op {
        public static final int TERMINAL = 1;
        public static final int FILES = 2;
        public static final int FOLDER = 3;
        public static final int EDITOR = 4;
        public static final int WORLD = 5;
        public static final int WORLD_MAP = 6;
    }

    public record MenuPending(int u, int v, int width, int height, int background) {}

    public record Cursor(float bodySize, float tailSize, float followRate, float turnRate, float pressRate, float exchangeRate,
                         float colorRate, float hoverLift, boolean animated, List<Quad> body, List<Quad> hovered, List<Quad> tail) implements Op {
        public Cursor {
            body = List.copyOf(body);
            hovered = List.copyOf(hovered);
            tail = List.copyOf(tail);
        }
    }

    public record Notice(int identity, int timer, Clip bounds, float seconds, float entranceSpeed, float entranceHeight, float exitSpeed,
                         boolean leaving, boolean paused, boolean actionDismiss, boolean swipe, int closeInset, int closeWidth, int closeHeight,
                         int gap, List<Op> content) implements Op {
        public Notice { content = List.copyOf(content); }
    }

    public record Dropdown(int identity, Clip header, Clip panel, float contentRight, float itemHeight, int total, int first,
                           int selected, float offset, float scrollTarget, float openTarget, boolean above, boolean open, boolean multi,
                           boolean interactive, float phase, float expansionSpeed, float scrollSpeed, float colorSpeed, int background,
                           int scrollOwner, float paintTop, float lineStart, float lineWidth, float unitX, float unitY,
                           float lift, float movementSpeed, DropdownChevron chevron,
                           List<DropdownColor> scrollbarColors, List<Op> shell, List<DropdownOption> options) implements Op {
        public Dropdown {
            scrollbarColors = List.copyOf(scrollbarColors);
            shell = List.copyOf(shell);
            options = List.copyOf(options);
        }
    }

    public record DropdownChevron(float x, float y, List<Op> paint) {
        public DropdownChevron { paint = List.copyOf(paint); }
    }

    public record DropdownColor(int background, int border) {}

    public record DropdownOption(List<Op> idle, List<Op> hover, int lineColor) {
        public DropdownOption {
            idle = List.copyOf(idle);
            hover = List.copyOf(hover);
        }
    }

    public record NoticeImage(Quad first, int frames, int millis) implements Op {}

    public record GlyphOption(int u, int v, int pixelsWide, int pixelsHigh, float width, float height, float top, float boldOffset) {}
    public record GlyphOptions(List<GlyphOption> choices, Clip bounds) {
        public GlyphOptions { choices = List.copyOf(choices); }
    }
    public record ObfuscatedGlyph(Quad box, GlyphOptions options, int seed, int style) implements Op {}

    public record Interaction(int identity, Clip hit, float hintDelay, List<Op> normal, List<Op> hover, List<Op> hint,
                              Motion motion, List<PaintPair> pairs, SelectionRow row) implements Op {
        public Interaction(int identity, Clip hit, float hintDelay, List<Op> normal, List<Op> hover, List<Op> hint, Motion motion, List<PaintPair> pairs) {
            this(identity, hit, hintDelay, normal, hover, hint, motion, pairs, null);
        }

        public Interaction(int identity, Clip hit, float hintDelay, List<Op> normal, List<Op> hover, List<Op> hint) {
            this(identity, hit, hintDelay, normal, hover, hint, new Motion(0, 0, 0), List.of());
        }

        public Interaction {
            normal = List.copyOf(normal);
            hover = List.copyOf(hover);
            hint = List.copyOf(hint);
            pairs = List.copyOf(pairs);
        }
    }

    public record Motion(float movementRate, float colorRate, float expansionRate, HintBox hint) {
        public Motion(float movementRate, float colorRate, float expansionRate) { this(movementRate, colorRate, expansionRate, null); }
    }
    public record HintBox(float x, float y, float width, float height, boolean below, int bodyCount, int lineHeight, int lines) {}
    public enum ColorRole { SURFACE, BORDER, TEXT, FIXED }
    public record PaintPair(int normal, int hover, ColorRole color, ColorRole endColor) {}

    public record Scroll(int identity, Clip viewport, float offset, float target, float minimum, float maximum, float step, float speed,
                         boolean verticalWheelWithShift, boolean horizontal, float extent, List<Op> content) implements Op {
        public Scroll(int identity, Clip viewport, float offset, float target, float minimum, float maximum, float step, List<Op> content) {
            this(identity, viewport, offset, target, minimum, maximum, step, 0, true, false, maximum, content);
        }

        public Scroll {
            content = List.copyOf(content);
        }
    }

    public record Scrollbar(int scroll, Clip track, float thumbTop, float thumbHeight, float maximum, float dragAnchor,
                            float dragOffset, List<Op> paint) implements Op {
        public Scrollbar { paint = List.copyOf(paint); }
    }

    public record AreaSelection(int identity, Clip viewport, Clip scrollbar, float offset, boolean interactive, boolean linked,
                                float threshold, int fill, int border, boolean prepared, boolean active, float startX, float startY,
                                float startContentY, float currentX, float currentY, int mode, int lastSelectedIndex) implements Op {}

    public record SelectionRow(int area, int order, Clip bounds, boolean selected, boolean baseline, boolean focusable, boolean focused,
                               List<Op> otherNormal, List<Op> otherHover, List<PaintPair> otherPairs) {
        public SelectionRow(int area, int order, Clip bounds, boolean selected, boolean baseline,
                            List<Op> otherNormal, List<Op> otherHover, List<PaintPair> otherPairs) {
            this(area, order, bounds, selected, baseline, true, false, otherNormal, otherHover, otherPairs);
        }

        public SelectionRow {
            otherNormal = List.copyOf(otherNormal);
            otherHover = List.copyOf(otherHover);
            otherPairs = List.copyOf(otherPairs);
        }
    }

    public record TextRange(int identity, Clip viewport, float originX, float originY, float paintY, float cellWidth, float lineHeight,
                            int columns, int minRow, int maxRow, int anchorColumn, int anchorRow, int focusColumn, int focusRow,
                            int firstColumn, List<Float> stops, boolean interactive, List<TextRow> rows) implements Op {
        public TextRange(int identity, Clip viewport, float originX, float originY, float paintY, float cellWidth, float lineHeight,
                         int columns, int minRow, int maxRow, int anchorColumn, int anchorRow, int focusColumn, int focusRow,
                         int firstColumn, List<Float> stops, boolean interactive) {
            this(identity, viewport, originX, originY, paintY, cellWidth, lineHeight, columns, minRow, maxRow, anchorColumn, anchorRow,
                    focusColumn, focusRow, firstColumn, stops, interactive, List.of());
        }

        public TextRange {
            stops = List.copyOf(stops);
            rows = List.copyOf(rows);
        }
    }

    public record TextRow(int row, float x, float y, int firstColumn, int lastColumn, float step, List<Float> stops) {
        public TextRow { stops = List.copyOf(stops); }
    }

    public record Caret(int identity, long reset, Clip clip, float x, float y, float height, int color, boolean animated) implements Op {}

    public enum Kind {
        FILL, GRADIENT_X, GRADIENT_Y, ROUNDED, RADIAL, SPRITE, SPRITE_LINEAR, INVERT, CORNER_GRADIENT, OBFUSCATED
    }

    public record Geometry(float x, float y, float edgeXX, float edgeXY, float edgeYX, float edgeYY) {
    }

    public record Clip(float left, float top, float right, float bottom) {
    }

    public record Quad(Kind kind, Geometry geometry, Clip clip, int color, int endColor, float radiusX, float radiusY,
                       int page, float u, float v, float uWidth, float vHeight) implements Op {
    }
}
