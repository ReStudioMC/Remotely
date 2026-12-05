package redxax.oxy.remotely.sunscreen.api;

import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.Clip;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.Geometry;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.Dropdown;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.Entrance;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.Kind;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.Interaction;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.HintBox;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.Op;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.PaintPair;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.Quad;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.Scroll;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.Scrollbar;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.Notice;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.NoticeImage;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.ObfuscatedGlyph;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.GlyphOption;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.GlyphOptions;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.TextRange;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.Caret;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.Cursor;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.AreaSelection;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.SelectionRow;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.MenuClose;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.MapViewport;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.TabClosing;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.LayoutMotion;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.ToggleKnob;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

public final class SunscreenDrawWire {
    public static final int WIDTH = 512;
    public static final int HEIGHT = 128;
    private static final int CAPACITY = WIDTH * HEIGHT;
    private static final int AXIS_ALIGNED = 1 << 4;
    private static final int FULL_GEOMETRY = 1 << 5;
    private static final int CLIPPED = 1 << 6;
    private static final int FULL_CLIP = 1 << 7;
    private static final int WHITE = 1 << 8;
    private static final int FULL_UV = 1 << 9;
    private static final int CONDITIONAL = 1 << 10;
    private static final int ORBIT_MESH = 1 << 13;
    private static final float ORBIT_SINE = (float) Math.sin(Math.toRadians(Math.PI * 10));
    private static final float ORBIT_COSINE = (float) Math.cos(Math.toRadians(Math.PI * 10));
    private static final int NORMAL = 0;
    private static final int HOVER = 1;
    private static final int HINT = 2;

    private final int width;
    private final int height;
    private final List<Entry> entries = new ArrayList<>();
    private final List<Hit> hits = new ArrayList<>();
    private final List<Notice> notices = new ArrayList<>();
    private final Map<Integer, Dropdown> dropdowns = new LinkedHashMap<>();
    private final List<Scroll> scrolls = new ArrayList<>();
    private final List<Integer> scrollParents = new ArrayList<>();
    private final Map<Integer, List<Integer>> entrances = new TreeMap<>(Integer::compareUnsigned);
    private final Map<EntranceKey, Integer> entranceScopes = new HashMap<>();
    private int entrance;
    private final ArrayDeque<LayoutMotion> layouts = new ArrayDeque<>();
    private boolean hasToggle;
    private boolean hasLayoutDrag;
    private float entranceLeft, entranceTop, entranceRight, entranceBottom;
    private TabClosing tab;
    private boolean entranceEnabled = true;
    private SunscreenFrame.PopupMotion popup;
    private boolean hasPopup;
    private final Set<Integer> popupCommands = new HashSet<>();
    private final Set<Integer> multilineText = new HashSet<>();
    private final Map<Integer, Scrollbar> scrollbars = new HashMap<>();
    private Scrollbar scrollbar;
    private Cursor cursor;
    private float overscanSteps = Float.POSITIVE_INFINITY;
    private Clip fixedViewport;
    private int scroll;
    private int predicate;
    private boolean animated;
    private boolean timed;
    private final Map<GlyphOptions, Integer> glyphSets = new IdentityHashMap<>();
    private final Map<SunscreenMesh.Orbit, Integer> orbits = new HashMap<>();
    private HintBox hintBox;
    private boolean hintContent;
    private int[] words = new int[1024];
    private int length = 16;
    private final List<Integer> text = new ArrayList<>();
    private final Map<Integer, Integer> areas = new HashMap<>();
    private final List<Integer> rows = new ArrayList<>();
    private Map<Integer, Integer> reusedHits;
    private int rowGate;
    private boolean rowVariants = true;
    private boolean residentTextRows = true;
    private int scene;
    private MenuClose close;
    private boolean mapCapture;
    private MapViewport hoveredMap;
    private int mapHoverPointer;

    private SunscreenDrawWire(int width, int height) {
        if (width <= 0 || height <= 0 || width > 65535 || height > 65535) throw new IllegalArgumentException("Invalid ReScreen Viewport");
        this.width = width;
        this.height = height;
        words[0] = 0x315352;
        words[1] = width | height << 16;
    }

    public static int[] encode(SunscreenFrame frame) {
        return encode(frame, 1, 0, 0);
    }

    public static int[] encode(SunscreenFrame frame, int session, int acknowledged, int slot) {
        return encode(frame, session, acknowledged, slot, 0);
    }

    public static int[] encode(SunscreenFrame frame, int session, int acknowledged, int slot, int buttonSerial) {
        SunscreenDrawWire wire = new SunscreenDrawWire(frame.width(), frame.height());
        try {
            return wire.encodeFrame(frame, session, acknowledged, slot, buttonSerial);
        } catch (Capacity exceeded) {
            if (wire.scrolls.isEmpty() && wire.rows.isEmpty() && wire.entrances.isEmpty()) throw exceeded;
        }
        wire = new SunscreenDrawWire(frame.width(), frame.height());
        wire.overscanSteps = 1;
        wire.residentTextRows = false;
        try {
            return wire.encodeFrame(frame, session, acknowledged, slot, buttonSerial);
        } catch (Capacity exceeded) {
            wire = new SunscreenDrawWire(frame.width(), frame.height());
            wire.overscanSteps = 0;
            wire.rowVariants = false;
            wire.entranceEnabled = false;
            return wire.encodeFrame(frame, session, acknowledged, slot, buttonSerial);
        }
    }

    private int[] encodeFrame(SunscreenFrame frame, int session, int acknowledged, int slot, int buttonSerial) {
        operations(frame.operations());
        for (int i = 0; i < hits.size(); i++) {
            predicate = (i + 1) << 2 | HINT;
            scroll = hits.get(i).scroll;
            Interaction interaction = hits.get(i).interaction;
            hintBox = interaction.motion().hint();
            animated |= hintBox != null;
            int first = entries.size();
            for (int j = 0; j < interaction.hint().size(); j++) {
                hintContent = hintBox != null && j >= hintBox.bodyCount();
                operations(interaction.hint().subList(j, j + 1));
            }
            if (hintBox != null && entries.size() > first + 1 && entries.subList(first, entries.size()).stream().noneMatch(entry -> {
                int kind = words[entry.command] & 15;
                return kind == 13 || kind == 14 || kind == 8 && (words[entry.command] & ORBIT_MESH) != 0;
            })) groupHint(first);
            hintBox = null;
        }
        indexScrolls();
        writeNotices(session);
        writeDropdowns(session);
        writeCursor(session);
        writeHits();
        writeScrolls(session, acknowledged, slot);
        writeEntrances(session);
        if (close != null) {
            words[9] = length;
            put(session);
            put(close.view());
            put(close.target());
            pair(close.hit().left(), close.hit().top(), true);
            pair(close.hit().right(), close.hit().bottom(), true);
            pair(close.files().left(), close.files().top(), true);
            pair(close.files().right(), close.files().bottom(), true);
            put(close.key());
            put(close.targetKey());
            var pending = close.pending();
            put(pending == null ? 0 : rgba(pending.background()));
            put(pending == null ? 0 : pending.u() | pending.v() << 16);
            put(pending == null ? 0 : pending.width() | pending.height() << 16);
        }
        if (!text.isEmpty() || !rows.isEmpty() || !scrollbars.isEmpty() || close != null || !dropdowns.isEmpty() || hasPopup || hasToggle || hasLayoutDrag || words[12] != 0) {
            words[6] = length;
            put(text.size());
            put(session);
            put(buttonSerial);
            for (int address : text) put(address);
            if (!areas.isEmpty() || !rows.isEmpty()) {
                put(rows.size());
                for (int row : rows) {
                    words[row + 4] = areas.getOrDefault(words[row], 0);
                    put(row);
                }
            }
        }
        return finish();
    }

    private record Hit(Interaction interaction, int last, int scroll) {}

    private void operations(List<Op> operations) {
        for (Op op : operations) {
            switch (op) {
                case Entrance motion -> entrance(motion);
                case TabClosing closing -> tabClosing(closing);
                case LayoutMotion motion -> layout(motion);
                case ToggleKnob knob -> knob(knob);
                case Scroll region -> scroll(region);
                case Scrollbar bar -> scrollbar(bar);
                case Quad quad -> quad(quad);
                case ObfuscatedGlyph glyph -> glyph(glyph);
                case Notice notice -> notices.add(notice);
                case Dropdown menu -> dropdowns.put(menu.identity(), menu);
                case NoticeImage image -> quad(image.first());
                case SunscreenFrame.TextRows lines -> textRows(lines);
                case TextRange range -> textRange(range);
                case AreaSelection area -> area(area);
                case MenuClose action -> close = action;
                case MapViewport map -> map(map);
                case Caret caret -> caret(caret);
                case Cursor pointer -> cursor = pointer;
                case SunscreenMesh mesh -> mesh(mesh);
                case Interaction interaction -> interaction(interaction);
            }
        }
    }

    private record EntranceKey(int identity, int parent, float delay, float rate, float x, float y, SunscreenFrame.PopupMotion popup) {}

    private void layout(LayoutMotion motion) {
        List<Integer> records = entrances.get(motion.identity());
        if (!entranceEnabled || records == null && entrances.size() >= 1023 || motion.drag() == null && motion.movement() == 0f && motion.expansion() == 0f) {
            operations(motion.content());
            return;
        }
        int parent = entrance;
        entrance = length;
        entrances.computeIfAbsent(motion.identity(), key -> new ArrayList<>()).add(entrance);
        put(parent);
        put(Float.floatToRawIntBits(motion.movement()));
        put(motion.drag() == null ? 0xff800001 : 0xff800003);
        put(Float.floatToRawIntBits(motion.expansion()));
        put(0);
        put(0);
        box(motion.source());
        box(motion.start());
        box(motion.target());
        if (motion.drag() != null) {
            var drag = motion.drag();
            hasLayoutDrag = true;
            box(drag.hit());
            pair(drag.position(), drag.minimum(), true);
            put(Float.floatToRawIntBits(drag.maximum()));
            put(drag.horizontal() ? 1 : 0);
        }
        layouts.addLast(motion);
        operations(motion.content());
        layouts.removeLast();
        entrance = parent;
    }

    private void knob(ToggleKnob knob) {
        List<Integer> records = entrances.get(knob.identity());
        if (!entranceEnabled || records == null && entrances.size() >= 1023) {
            operations(knob.content());
            return;
        }
        int parent = entrance;
        entrance = length;
        entrances.computeIfAbsent(knob.identity(), key -> new ArrayList<>()).add(entrance);
        put(parent);
        put(Float.floatToRawIntBits(knob.speed()));
        put(0xff800002);
        put(Float.floatToRawIntBits(knob.position()));
        put(Float.floatToRawIntBits(knob.travel()));
        put(0);
        put(knob.on() ? 1 : 0);
        put(scroll);
        box(knob.hit());
        hasToggle = true;
        float left = entranceLeft, right = entranceRight;
        entranceLeft -= knob.position() * knob.travel();
        entranceRight += (1f - knob.position()) * knob.travel();
        operations(knob.content());
        entranceLeft = left;
        entranceRight = right;
        entrance = parent;
    }

    private void box(Clip bounds) {
        pair(bounds.left(), bounds.top(), true);
        pair(bounds.right(), bounds.bottom(), true);
    }

    private void tabClosing(TabClosing closing) {
        int identity = closing.identity() | Integer.MIN_VALUE;
        List<Integer> records = entrances.get(identity);
        if (!entranceEnabled || records == null && entrances.size() >= 1023) {
            if (!closing.closing()) operations(closing.content());
            return;
        }
        if (records == null) {
            records = new ArrayList<>();
            entrances.put(identity, records);
        }
        int parent = entrance;
        TabClosing previous = tab;
        entrance = length;
        records.add(entrance);
        put(parent);
        put(Float.floatToRawIntBits(closing.speed()));
        put(Float.floatToRawIntBits(Float.NEGATIVE_INFINITY));
        pair(closing.anchorX(), closing.anchorY(), true);
        put(0);
        put(closing.attempt());
        put(closing.closing() ? 1 : 0);
        pair(closing.hit().left(), closing.hit().top(), true);
        pair(closing.hit().right(), closing.hit().bottom(), true);
        box(closing.bounds());
        put(scroll);
        tab = closing;
        operations(closing.content());
        tab = previous;
        entrance = parent;
    }

    private void map(MapViewport map) {
        int terrain = mapPaint(map.terrain());
        int[] markerPaints = new int[Math.min(map.markers().size(), 96)];
        for (int i = 0; i < markerPaints.length; i++) markerPaints[i] = mapPaint(map.markers().get(i).paints());
        int markers = length;
        put(markerPaints.length);
        for (int i = 0; i < markerPaints.length; i++) {
            var marker = map.markers().get(i);
            pair(marker.x(), marker.y(), true);
            put(markerPaints[i]);
        }
        int descriptor = length;
        put(map.identity());
        put((map.pan() ? 1 : 0) | (map.wheel() ? 2 : 0));
        pair(map.bounds().left(), map.bounds().top(), true);
        pair(map.bounds().right(), map.bounds().bottom(), true);
        pair(map.centerX(), map.centerY(), true);
        put(Float.floatToRawIntBits(map.zoom()));
        pair(map.targetX(), map.targetY(), true);
        put(Float.floatToRawIntBits(map.targetZoom()));
        pair(map.minimumZoom(), map.maximumZoom(), true);
        pair(map.zoomRate(), map.panRate(), true);
        pair(map.wheelScale(), map.controlScale(), true);
        put(terrain);
        put(markers);
        put(map.controls().size());
        for (Clip control : map.controls()) {
            pair(control.left(), control.top(), true);
            pair(control.right(), control.bottom(), true);
        }
        int hoverPointer = length;
        if (map.hover() != null) put(0);
        Clip bounds = map.bounds();
        if (admit(bounds.left(), bounds.top(), bounds.right(), bounds.bottom(), bounds, null)) {
            words[12] = descriptor;
            hoveredMap = map.hover() == null ? null : map;
            mapHoverPointer = hoverPointer;
            put(9 | 1 << 27);
        }
    }

    private void writeMapHover(int budget) {
        if (hoveredMap == null || budget < 512) return;
        var hover = hoveredMap.hover();
        int limit = length + Math.min(budget, 18000);
        int table = length;
        for (int i = 0; i < 22; i++) put(0);
        Map<Integer, Integer> glyphs = new HashMap<>();
        for (var entry : new TreeMap<>(hover.glyphs()).entrySet()) {
            if (length + 7 >= limit - 350) break;
            var glyph = entry.getValue();
            glyphs.put(entry.getKey(), length);
            put(glyph.u() | glyph.v() << 16);
            put(glyph.tw() | glyph.th() << 16);
            pair(glyph.width(), glyph.height(), true);
            pair(glyph.top(), glyph.advance(), true);
            put(Float.floatToRawIntBits(glyph.shade()));
        }
        Map<String, Integer> labels = new HashMap<>();
        List<String> base = List.of("Block: " + hover.missing(), "Biome: Unknown", "Block: Unknown", "X: ", " Z: ", "-", "0", "1",
                "2", "3", "4", "5", "6", "7", "8", "9");
        for (int i = 0; i < base.size(); i++) {
            int address = mapLabel(base.get(i), glyphs, labels, limit);
            words[table + i] = address;
        }
        words[table + 16] = hover.shadow() ? 1 : 0;
        int dataLabel = mapLabel("Open Player Data", glyphs, labels, limit);
        words[table + 21] = dataLabel;

        List<Integer> players = new ArrayList<>();
        for (var marker : hoveredMap.markers()) {
            if (players.size() == 96 * 4 || marker.name() == null || marker.radius() <= 0) continue;
            int label = mapLabel("Player: " + marker.name(), glyphs, labels, limit - players.size() - 4);
            if (label == 0) break;
            players.add(Float.floatToRawIntBits(marker.x()));
            players.add(Float.floatToRawIntBits(marker.y()));
            players.add(Float.floatToRawIntBits(marker.radius() * marker.radius()));
            players.add(label);
        }
        words[table + 17] = players.size() / 4;
        words[table + 18] = length;
        for (int player : players) put(player);

        List<MapChunkEntry> chunks = new ArrayList<>();
        for (var chunk : hover.chunks()) {
            int size = chunk.samples().size();
            if (size == 0 || size > 256) continue;
            int bits = size == 1 ? 0 : size <= 2 ? 1 : size <= 4 ? 2 : size <= 16 ? 4 : 8;
            int labelsLimit = limit - (chunks.size() + 1) * 3 - 1 - size - bits * 8;
            if (length >= labelsLimit) break;
            int[] samples = new int[size];
            boolean available = true;
            for (int index = 0; index < size; index++) {
                var sample = chunk.samples().get(index);
                int block = mapLabel("Block: " + sample.block(), glyphs, labels, labelsLimit);
                int biome = mapLabel("Biome: " + sample.biome(), glyphs, labels, labelsLimit);
                if (block == 0 || biome == 0) {
                    available = false;
                    break;
                }
                samples[index] = block | biome << 16;
            }
            if (!available) continue;
            chunks.add(new MapChunkEntry(chunk.x(), chunk.z(), length));
            put(bits | size << 8);
            for (int sample : samples) put(sample);
            if (bits != 0) {
                int step = 32 / bits;
                for (int offset = 0; offset < 256; offset += step) {
                    int packed = 0;
                    for (int i = 0; i < step; i++) packed |= chunk.column().applyAsInt(offset + i) << (i * bits);
                    put(packed);
                }
            }
        }
        chunks.sort(Comparator.comparingInt(MapChunkEntry::x).thenComparingInt(MapChunkEntry::z));
        words[table + 19] = chunks.size();
        words[table + 20] = length;
        for (MapChunkEntry chunk : chunks) {
            put(chunk.x());
            put(chunk.z());
            put(chunk.address());
        }
        words[mapHoverPointer] = table;
        words[words[12] + 1] |= 1 << 8;
    }

    private int mapLabel(String label, Map<Integer, Integer> glyphs, Map<String, Integer> labels, int limit) {
        Integer resident = labels.get(label);
        if (resident != null) return resident;
        int count = Math.min(64, label.codePointCount(0, label.length()));
        if (length + 1 + count > limit) return 0;
        int address = length;
        labels.put(label, address);
        put(count);
        for (int i = 0, offset = 0; i < count; i++) {
            int point = label.codePointAt(offset);
            put(glyphs.getOrDefault(point, 0));
            offset += Character.charCount(point);
        }
        return address;
    }

    private record MapChunkEntry(int x, int z, int address) {}

    private int mapPaint(List<Quad> quads) {
        int start = entries.size();
        mapCapture = true;
        try {
            for (Quad quad : quads) quad(quad);
            List<Entry> group = entries.subList(start, entries.size());
            return group.isEmpty() ? 0 : indexRun(group, 0, 6, 6).command();
        } finally {
            entries.subList(start, entries.size()).clear();
            mapCapture = false;
        }
    }

    private void entrance(Entrance motion) {
        List<Integer> records = entrances.get(motion.identity());
        if (!entranceEnabled || records == null && entrances.size() >= 1023) {
            operations(motion.content());
            return;
        }
        if (records == null) {
            records = new ArrayList<>();
            entrances.put(motion.identity(), records);
        }
        int parent = entrance;
        var window = motion.popup();
        EntranceKey key = new EntranceKey(motion.identity(), parent, motion.delay(), motion.rate(), motion.x(), motion.y(), window);
        Integer scope = entranceScopes.get(key);
        if (scope == null) {
            scope = length;
            entranceScopes.put(key, scope);
            records.add(scope);
            put(parent);
            put(Float.floatToRawIntBits(motion.delay()));
            put(Float.floatToRawIntBits(window == null ? motion.rate() : -window.expansionRate()));
            pair(motion.x(), motion.y(), true);
            put(0);
            if (window != null) {
                hasPopup = true;
                pair(window.bounds().left(), window.bounds().top(), true);
                pair(window.bounds().right(), window.bounds().bottom(), true);
                pair(window.start().left(), window.start().top(), true);
                pair(window.start().right(), window.start().bottom(), true);
                pair(window.close().left(), window.close().top(), true);
                pair(window.close().right(), window.close().bottom(), true);
                put(Float.floatToRawIntBits(window.movementRate()));
                put(Float.floatToRawIntBits(window.closeRate()));
                put(window.closing() ? 1 : 0);
            }
        }
        entrance = scope;
        var priorPopup = popup;
        if (window != null) popup = window;
        float left = entranceLeft, top = entranceTop, right = entranceRight, bottom = entranceBottom;
        entranceLeft += Math.min(0, motion.x());
        entranceTop += Math.min(0, motion.y());
        entranceRight += Math.max(0, motion.x());
        entranceBottom += Math.max(0, motion.y());
        operations(motion.content());
        entrance = parent;
        popup = priorPopup;
        entranceLeft = left;
        entranceTop = top;
        entranceRight = right;
        entranceBottom = bottom;
    }

    private void writeEntrances(int session) {
        if (entrances.isEmpty()) return;
        words[11] = length;
        put(entrances.size());
        put(session);
        int rank = 0;
        for (var entry : entrances.entrySet()) {
            put(entry.getKey());
            put(entry.getValue().getFirst());
            rank++;
            for (int scope : entry.getValue()) words[scope + 5] = rank;
        }
    }

    private void writeCursor(int session) {
        if (cursor == null) return;
        int table = length;
        words[10] = table;
        put(session);
        put(Float.floatToRawIntBits(cursor.bodySize()));
        put(Float.floatToRawIntBits(cursor.tailSize()));
        put(Float.floatToRawIntBits(cursor.followRate()));
        put(Float.floatToRawIntBits(cursor.turnRate()));
        put(Float.floatToRawIntBits(cursor.pressRate()));
        put(Float.floatToRawIntBits(cursor.exchangeRate()));
        put(Float.floatToRawIntBits(cursor.colorRate()));
        put(Float.floatToRawIntBits(cursor.hoverLift()));
        put(cursor.animated() ? 1 : 0);
        put(0);
        put(0);
        put(0);
        words[table + 10] = length;
        cursorPart(cursor.body());
        words[table + 11] = length;
        cursorPart(cursor.hovered());
        words[table + 12] = length;
        cursorPart(cursor.tail());
    }

    private void cursorPart(List<Quad> quads) {
        put(quads.size());
        for (Quad quad : quads) {
            var geometry = quad.geometry();
            put(quad.kind().ordinal());
            pair(geometry.x(), geometry.y(), true);
            pair(geometry.edgeXX(), geometry.edgeYY(), true);
            put(rgba(quad.color()));
            put(rgba(quad.endColor()));
        }
    }

    private void writeNotices(int session) {
        if (notices.isEmpty()) return;
        predicate = 0;
        scroll = 0;
        int[] runs = new int[notices.size()];
        for (int i = 0; i < notices.size(); i++) {
            int start = entries.size();
            for (Op op : notices.get(i).content()) {
                if (op instanceof Quad q) quad(q);
                else if (op instanceof ObfuscatedGlyph glyph) glyph(glyph);
                else if (op instanceof NoticeImage image) {
                    int command = length;
                    quad(image.first());
                    if (length > command) {
                        words[command] |= 1 << 14;
                        put(image.frames());
                        put(image.millis());
                    }
                }
            }
            List<Entry> group = entries.subList(start, entries.size());
            if (!group.isEmpty()) runs[i] = indexRun(group, 0).command();
            group.clear();
        }
        words[7] = length;
        put(notices.size());
        put(session);
        int x = 0, y = 0, row = 0;
        for (int i = 0; i < notices.size(); i++) {
            Notice n = notices.get(i);
            put(n.identity());
            put(n.timer());
            pair(n.bounds().left(), n.bounds().top(), true);
            pair(n.bounds().right(), n.bounds().bottom(), true);
            put(Float.floatToRawIntBits(n.seconds()));
            put(Float.floatToRawIntBits(n.entranceSpeed()));
            put(Float.floatToRawIntBits(n.entranceHeight()));
            put(Float.floatToRawIntBits(n.exitSpeed()));
            put((n.leaving() ? 1 : 0) | (n.paused() ? 2 : 0) | (n.actionDismiss() ? 4 : 0) | (n.swipe() ? 8 : 0));
            put(runs[i]);
            int w = (int) Math.ceil(n.bounds().right() - n.bounds().left()) + 8;
            int h = (int) Math.ceil(n.bounds().bottom() - n.bounds().top()) + 8;
            if (x + w > 1024) { x = 0; y += row; row = 0; }
            if (y + h > 1024 || w > 1024 || n.content().stream().anyMatch(op -> op instanceof NoticeImage || op instanceof ObfuscatedGlyph || op instanceof Quad q && q.kind() == Kind.CORNER_GRADIENT)) put(-1);
            else {
                put(x | y << 16);
                x += w;
                row = Math.max(row, h);
            }
            put(n.closeInset() | n.closeWidth() << 8 | n.closeHeight() << 16 | n.gap() << 24);
        }
    }

    private void writeDropdowns(int session) {
        if (dropdowns.isEmpty()) return;
        predicate = 0;
        scroll = 0;
        int[] descriptors = new int[Math.min(32, dropdowns.size())];
        int i = 0;
        for (Dropdown menu : dropdowns.values()) {
            if (i == descriptors.length) break;
            int shell = overlayPaint(menu.shell());
            int chevron = overlayPaint(menu.chevron().paint());
            int[] paints = new int[menu.options().size() * 3];
            for (int j = 0; j < menu.options().size(); j++) {
                var option = menu.options().get(j);
                paints[j * 3] = overlayPaint(option.idle());
                paints[j * 3 + 1] = overlayPaint(option.hover());
                paints[j * 3 + 2] = rgba(option.lineColor());
            }
            descriptors[i++] = length;
            put(menu.identity());
            put((menu.above() ? 1 : 0) | (menu.open() ? 2 : 0) | (menu.multi() ? 4 : 0) | (menu.interactive() ? 8 : 0));
            pair(menu.header().left(), menu.header().top(), true);
            pair(menu.header().right(), menu.header().bottom(), true);
            pair(menu.panel().left(), menu.panel().top(), true);
            pair(menu.panel().right(), menu.panel().bottom(), true);
            pair(menu.contentRight(), menu.itemHeight(), true);
            put(menu.total());
            put(menu.first());
            put(menu.options().size());
            pair(menu.offset(), menu.scrollTarget(), true);
            pair(menu.openTarget(), menu.expansionSpeed(), true);
            pair(menu.scrollSpeed(), menu.colorSpeed(), true);
            put(rgba(menu.background()));
            put(shell);
            put(menu.selected());
            for (int color = 0; color < 3; color++) {
                var value = color < menu.scrollbarColors().size() ? menu.scrollbarColors().get(color) : null;
                put(value == null ? 0 : rgba(value.background()));
                put(value == null ? 0 : rgba(value.border()));
            }
            put(dropdownScope(menu.scrollOwner()));
            put(chevron);
            pair(menu.chevron().x(), menu.chevron().y(), true);
            pair(menu.lineStart(), menu.lineWidth(), true);
            pair(menu.unitX(), menu.unitY(), true);
            put(Float.floatToRawIntBits(menu.paintTop()));
            put(Float.floatToRawIntBits(menu.phase()));
            pair(menu.lift(), menu.movementSpeed(), true);
            for (int paint : paints) put(paint);
        }
        words[8] = length;
        put(descriptors.length);
        put(session);
        for (int descriptor : descriptors) put(descriptor);
    }

    private int dropdownScope(int identity) {
        if (identity == 0) return 0;
        for (int index = 0; index < scrolls.size(); index++) {
            if (scrolls.get(index).identity() == identity) return index + 1;
        }
        return 0;
    }

    private int overlayPaint(List<Op> content) {
        int start = entries.size();
        for (Op op : content) {
            if (op instanceof Quad q) quad(q);
            else if (op instanceof ObfuscatedGlyph glyph) glyph(glyph);
        }
        List<Entry> group = entries.subList(start, entries.size());
        int run = group.isEmpty() ? 0 : indexRun(group, 0).command();
        group.clear();
        return run;
    }

    private void scroll(Scroll region) {
        if (overscanSteps == 0 || scrolls.size() >= 255) {
            Clip previous = fixedViewport;
            fixedViewport = visibleClip(region.viewport());
            operations(region.content());
            fixedViewport = previous;
            return;
        }
        if (Float.isFinite(overscanSteps)) {
            float margin = Math.abs(region.step()) * overscanSteps;
            region = new Scroll(region.identity(), region.viewport(), region.offset(), region.target(), Math.max(region.minimum(), region.offset() - margin),
                    Math.min(region.maximum(), region.offset() + margin), region.step(), region.speed(), region.verticalWheelWithShift(), region.horizontal(), region.extent(), region.content());
        }
        int parent = scroll;
        scrolls.add(region);
        scrollParents.add(region.horizontal() ? parent : 0);
        scroll = scrolls.size();
        operations(region.content());
        scroll = parent;
    }

    private void scrollbar(Scrollbar bar) {
        int scope = 0;
        for (int i = scrolls.size() - 1; i >= 0; i--) {
            if (scrolls.get(i).identity() == bar.scroll()) {
                scope = i + 1;
                break;
            }
        }
        float trackLength = scope > 0 && scrolls.get(scope - 1).horizontal()
                ? bar.track().right() - bar.track().left() : bar.track().bottom() - bar.track().top();
        if (scope == 0 || bar.paint().isEmpty() || bar.maximum() <= 0f || trackLength <= bar.thumbHeight()) {
            operations(bar.paint());
            return;
        }
        scrollbars.put(bar.scroll(), bar);
        int previous = scroll;
        scroll = scope;
        scrollbar = bar;
        operations(bar.paint());
        scrollbar = null;
        scroll = previous;
    }

    private Clip visibleClip(Clip clip) {
        return fixedViewport == null ? clip : new Clip(Math.max(fixedViewport.left(), clip.left()), Math.max(fixedViewport.top(), clip.top()),
                Math.min(fixedViewport.right(), clip.right()), Math.min(fixedViewport.bottom(), clip.bottom()));
    }

    public static int wheelAddress(int[] encoded) {
        return encoded.length >= 6 && (encoded[2] & 1 << 30) != 0 ? encoded[5] + 2 : 0;
    }

    public static int buttonAddress(int[] encoded) {
        return encoded.length >= 8 && (encoded[2] & 1 << 27) != 0 ? encoded[6] + 2 : 0;
    }

    private boolean textHeader(int kind, int identity, Clip clip, float left, float top, float right, float bottom) {
        if (!admit(left, top, right, bottom, clip, null)) return false;
        header(kind);
        text.add(length);
        put(kind);
        put(identity);
        put(scroll);
        pair(clip.left(), clip.top(), true);
        pair(clip.right(), clip.bottom(), true);
        return true;
    }

    private void area(AreaSelection area) {
        Clip canvas = new Clip(0, 0, width, height);
        if (!admit(0, 0, width, height, canvas, null)) return;
        header(10 | 1 << 16);
        areas.put(area.identity(), length);
        text.add(length);
        put(13);
        put(area.identity());
        int scope = 0;
        for (int i = 0; i < scrolls.size(); i++) if (scrolls.get(i).identity() == area.identity()) scope = i + 1;
        put(scope);
        Clip viewport = area.viewport();
        pair(viewport.left(), viewport.top(), true);
        pair(viewport.right(), viewport.bottom(), true);
        put(Float.floatToRawIntBits(area.offset()));
        put(area.linked() ? 1 : 0);
        put(area.interactive() && rowVariants ? 1 : 0);
        put(Float.floatToRawIntBits(area.threshold()));
        put(rgba(area.fill()));
        put(rgba(area.border()));
        put(area.prepared() ? 1 : 0);
        put(area.active() ? 1 : 0);
        pair(area.startX(), area.startY(), true);
        put(Float.floatToRawIntBits(area.startContentY()));
        pair(area.currentX(), area.currentY(), true);
        put(area.mode());
        put(area.lastSelectedIndex());
        Clip bar = area.scrollbar();
        pair(bar == null ? 0 : bar.left(), bar == null ? 0 : bar.top(), true);
        pair(bar == null ? 0 : bar.right(), bar == null ? 0 : bar.bottom(), true);
    }

    private int selectionRow(SelectionRow row, int hit) {
        int address = length;
        rows.add(address);
        put(row.area());
        put(row.order());
        put((row.selected() ? 1 : 0) | (row.baseline() ? 2 : 0) | (row.focused() ? 4 : 0) | (row.focusable() ? 8 : 0) | hit << 16);
        put(scroll);
        put(0);
        Clip bounds = row.bounds();
        pair(bounds.left(), bounds.top(), true);
        pair(bounds.right(), bounds.bottom(), true);
        return address;
    }

    private void textRows(SunscreenFrame.TextRows lines) {
        SunscreenTextRowsWire.Packed packed = residentTextRows && scroll != 0 && predicate == 0 && rowGate == 0
                ? SunscreenTextRowsWire.pack(lines, width) : null;
        int base = Math.ceilDiv(length + 13, 128) * 128;
        if (packed == null || base + packed.slots().length * SunscreenTextRowsWire.SLOT_WORDS > CAPACITY - 4096) {
            operations(lines.content());
            return;
        }
        Clip clip = lines.clip();
        if (!admit(clip.left(), clip.top(), clip.right(), clip.bottom(), clip, null)) return;
        header(9 | 1 << 19);
        put(base);
        put(lines.count());
        put(Math.floorMod(lines.firstLine(), lines.count()));
        put(packed.bins());
        put(Float.floatToRawIntBits(lines.top()));
        put(Float.floatToRawIntBits(lines.lineHeight()));
        pair(clip.left(), clip.top(), true);
        pair(clip.right(), clip.bottom(), true);
        while (length < base) put(0);
        for (int[] row : packed.slots()) {
            if (row == null) for (int i = 0; i < SunscreenTextRowsWire.SLOT_WORDS; i++) put(0);
            else for (int value : row) put(value);
        }
    }

    private void textRange(TextRange range) {
        Clip clip = visibleClip(range.viewport());
        if (!textHeader(10, range.identity(), clip, clip.left(), clip.top(), clip.right(), clip.bottom())) return;
        boolean multiline = !range.rows().isEmpty();
        if (multiline) multilineText.add(range.identity());
        pair(range.originX(), range.originY(), true);
        pair(range.paintY(), range.cellWidth(), true);
        put(Float.floatToRawIntBits(range.lineHeight()));
        put(multiline ? -1 : range.columns());
        put(range.minRow());
        put(range.maxRow());
        put(range.anchorColumn());
        put(range.anchorRow());
        put(range.focusColumn());
        put(range.focusRow());
        put(range.firstColumn());
        put(multiline ? range.rows().size() : range.stops().size());
        put(range.interactive() ? 1 : 0);
        if (multiline) {
            int stops = length + range.rows().size() * 7;
            for (SunscreenFrame.TextRow row : range.rows()) {
                put(row.row());
                put(Float.floatToRawIntBits(row.y()));
                put(row.firstColumn());
                put(row.lastColumn());
                put(Float.floatToRawIntBits(row.x()));
                put(Float.floatToRawIntBits(row.step()));
                put(row.stops().isEmpty() ? 0 : stops);
                stops += row.stops().size();
            }
            for (SunscreenFrame.TextRow row : range.rows()) for (float stop : row.stops()) put(Float.floatToRawIntBits(stop));
        } else for (float stop : range.stops()) put(Float.floatToRawIntBits(stop));
    }

    private void caret(Caret caret) {
        Clip clip = visibleClip(caret.clip());
        boolean multiline = multilineText.contains(caret.identity());
        if (!textHeader(11, caret.identity(), clip, clip.left(), multiline ? clip.top() : caret.y() - 3,
                clip.right(), multiline ? clip.bottom() : caret.y() + caret.height() + 3)) return;
        pair(caret.x(), caret.y(), true);
        put(Float.floatToRawIntBits(caret.height()));
        put(rgba(caret.color()));
        put(caret.animated() ? 1 : 0);
        put(Long.hashCode(caret.reset()));
    }

    private void writeScrolls(int session, int acknowledged, int slot) {
        if (scrolls.isEmpty() && dropdowns.isEmpty() && words[12] == 0) return;
        words[5] = length;
        put(scrolls.size());
        put(session);
        put(acknowledged);
        put(slot);
        for (int i = 0; i < scrolls.size(); i++) {
            Scroll region = scrolls.get(i);
            put(region.identity());
            Clip bounds = region.viewport();
            pair(bounds.left(), bounds.top(), true);
            pair(bounds.right(), bounds.bottom(), true);
            put(Float.floatToRawIntBits(region.offset()));
            put(Float.floatToRawIntBits(region.target()));
            put(Float.floatToRawIntBits(region.minimum()));
            put(Float.floatToRawIntBits(region.maximum()));
            put(Float.floatToRawIntBits(region.step()));
            put(Float.floatToRawIntBits(region.speed()));
            Scrollbar bar = scrollbars.get(region.identity());
            Clip track = bar == null ? new Clip(0, 0, 0, 0) : bar.track();
            pair(track.left(), track.top(), true);
            pair(track.right(), track.bottom(), true);
            put(bar == null ? 0 : Float.floatToRawIntBits(bar.thumbTop()));
            put(bar == null ? 0 : Float.floatToRawIntBits(bar.thumbHeight()));
            put(Float.floatToRawIntBits(bar == null ? region.extent() : bar.maximum()));
            put((region.verticalWheelWithShift() ? 1 : 0) | (region.horizontal() ? 2 : 0) | scrollParents.get(i) << 8);
            put(Float.floatToRawIntBits(bar == null ? Float.NaN : bar.dragAnchor()));
            put(bar == null ? 0 : Float.floatToRawIntBits(bar.dragOffset()));
        }
    }

    private void interaction(Interaction interaction) {
        if (fixedViewport != null) {
            Clip hit = visibleClip(interaction.hit());
            if (hit.left() >= hit.right() || hit.top() >= hit.bottom()) {
                operations(interaction.normal());
                return;
            }
            interaction = new Interaction(interaction.identity(), hit, interaction.hintDelay(), interaction.normal(), interaction.hover(), interaction.hint(), interaction.motion(), interaction.pairs(), interaction.row());
        }
        int parent = predicate, previousRow = rowGate;
        Integer reusable = reusedHits == null ? null : reusedHits.get(interaction.identity());
        int index = reusable != null ? reusable : hits.size();
        if (reusable == null) hits.add(null);
        int start = hits.size();
        SelectionRow row = interaction.row();
        int address = row == null || !rowVariants ? 0 : selectionRow(row, index + 1);
        if (address != 0) rowGate = address;
        int last = address != 0 && row.selected() ? paintInteraction(index + 1, row.otherNormal(), row.otherHover(), row.otherPairs())
                : paintInteraction(index + 1, interaction.normal(), interaction.hover(), interaction.pairs());
        if (address != 0) {
            Map<Integer, Integer> saved = reusedHits;
            if (start < hits.size()) {
                reusedHits = new HashMap<>();
                for (int i = start; i < hits.size(); i++) {
                    Hit child = hits.get(i);
                    if (child != null) reusedHits.put(child.interaction.identity(), i);
                }
            }
            rowGate = address | Integer.MIN_VALUE;
            int selected = row.selected() ? paintInteraction(index + 1, interaction.normal(), interaction.hover(), interaction.pairs())
                    : paintInteraction(index + 1, row.otherNormal(), row.otherHover(), row.otherPairs());
            last = Math.max(last, selected);
            reusedHits = saved;
        }
        if (reusable == null) hits.set(index, new Hit(interaction, last, scroll));
        rowGate = previousRow;
        predicate = parent;
    }

    private int paintInteraction(int id, List<Op> idle, List<Op> active, List<PaintPair> pairs) {
        int normal = 0, hover = 0;
        for (PaintPair pair : pairs) {
            predicate = id << 2 | NORMAL;
            operations(idle.subList(normal, pair.normal()));
            predicate = id << 2 | HOVER;
            operations(active.subList(hover, pair.hover()));
            normal = pair.normal() + 1;
            hover = pair.hover() + 1;
            predicate = id << 2 | 3;
            Quad cold = (Quad) idle.get(pair.normal());
            Quad hot = (Quad) active.get(pair.hover());
            if (cold.equals(hot)) quad(cold);
            else tween(cold, hot, pair);
        }
        predicate = id << 2 | NORMAL;
        operations(idle.subList(normal, idle.size()));
        int last = hits.size();
        predicate = id << 2 | HOVER;
        operations(active.subList(hover, active.size()));
        return last;
    }

    private void writeHits() {
        if (hits.isEmpty()) return;
        words[4] = length;
        put(hits.size());
        for (Hit hit : hits) {
            Interaction interaction = hit.interaction;
            put(interaction.identity());
            put(hit.last);
            Clip clip = interaction.hit();
            pair(clip.left(), clip.top(), true);
            pair(clip.right(), clip.bottom(), true);
            put(Float.floatToRawIntBits(interaction.hintDelay()));
            if (!scrolls.isEmpty() || !dropdowns.isEmpty() || words[12] != 0) put(hit.scroll);
        }
        if (!animated) return;
        Integer[] order = new Integer[hits.size()];
        for (int i = 0; i < order.length; i++) order[i] = i;
        Arrays.sort(order, (a, b) -> Integer.compareUnsigned(hits.get(a).interaction.identity(), hits.get(b).interaction.identity()));
        int[] ranks = new int[order.length];
        for (int i = 0; i < order.length; i++) ranks[order[i]] = i + 1;
        for (int i = 0; i < hits.size(); i++) {
            var motion = hits.get(i).interaction.motion();
            put(ranks[i]);
            put(order[i] + 1);
            put(Float.floatToRawIntBits(motion.movementRate()));
            put(Float.floatToRawIntBits(motion.colorRate()));
            put(Float.floatToRawIntBits(motion.expansionRate()));
            HintBox box = motion.hint();
            put(box == null ? 0 : Float.floatToRawIntBits(box.x()));
            put(box == null ? 0 : Float.floatToRawIntBits(box.y()));
            put(box == null ? 0 : Float.floatToRawIntBits(box.width()));
            put(box == null ? 0 : Float.floatToRawIntBits(box.height()));
            put(box == null ? 0 : (box.below() ? 1 : 0) | box.lineHeight() << 1 | box.lines() << 16);
        }
    }

    private void header(int value) {
        int movementFlag = entrance == 0 ? 0 : (value & 15) == 8 ? 1 << 14 : 1 << 18;
        put(value | (predicate == 0 ? 0 : CONDITIONAL) | (scroll == 0 ? 0 : 1 << 11) | (rowGate == 0 ? 0 : 1 << 15) | movementFlag);
        if (predicate != 0) put(predicate);
        if (scroll != 0) put(scroll);
        if (rowGate != 0) put(rowGate);
        if (movementFlag != 0) put(entrance);
    }

    private record Solid(Clip bounds, Clip core, int rgba) {
        boolean covers(int left, int top, int right, int bottom) {
            return left >= bounds.left() && top >= bounds.top() && right <= bounds.right() && bottom <= bounds.bottom()
                    && (left >= core.left() && right <= core.right() || top >= core.top() && bottom <= core.bottom());
        }
    }

    private record Entry(int command, int left, int top, int right, int bottom, int sourceLeft, int sourceTop, int sourceRight, int sourceBottom,
                         int scope, Solid solid) {}

    private void glyph(ObfuscatedGlyph glyph) {
        int table = glyphSets.computeIfAbsent(glyph.options(), options -> {
            int offset = length;
            put(options.choices().size());
            pair(options.bounds().left(), options.bounds().top(), true);
            pair(options.bounds().right(), options.bounds().bottom(), true);
            for (GlyphOption variant : options.choices()) {
                put(variant.u() | variant.v() << 16);
                put(variant.pixelsWide() | variant.pixelsHigh() << 16);
                pair(variant.width(), variant.height(), true);
                pair(variant.top(), variant.boldOffset(), true);
            }
            return offset;
        });
        int start = length;
        quad(glyph.box());
        if (length == start) return;
        put(table);
        put(glyph.seed());
        put(glyph.style());
    }

    private void quad(Quad quad) {
        if ((quad.color() | quad.endColor()) >>> 24 == 0) return;
        Geometry g = quad.geometry();
        if (g.edgeXX() * g.edgeYY() == g.edgeXY() * g.edgeYX()) return;
        float left = g.x() + Math.min(0, g.edgeXX()) + Math.min(0, g.edgeYX());
        float top = g.y() + Math.min(0, g.edgeXY()) + Math.min(0, g.edgeYY());
        float right = g.x() + Math.max(0, g.edgeXX()) + Math.max(0, g.edgeYX());
        float bottom = g.y() + Math.max(0, g.edgeXY()) + Math.max(0, g.edgeYY());
        Clip c = visibleClip(quad.clip());
        Kind kind = quad.kind();
        Solid solid = null;
        if (predicate == 0 && scroll == 0 && entrance == 0 && quad.color() >>> 24 == 255 && (kind == Kind.FILL || kind == Kind.ROUNDED)
                && g.edgeXY() == 0 && g.edgeYX() == 0 && g.edgeXX() > 0 && g.edgeYY() > 0) {
            float rx = kind == Kind.ROUNDED ? g.edgeXX() * Math.round(Math.clamp(quad.radiusX(), 0f, .5f) * 65535) / 65535f : 0;
            float ry = kind == Kind.ROUNDED ? g.edgeYY() * Math.round(Math.clamp(quad.radiusY(), 0f, .5f) * 65535) / 65535f : 0;
            solid = new Solid(new Clip(Math.max(left, c.left()), Math.max(top, c.top()), Math.min(right, c.right()), Math.min(bottom, c.bottom())),
                    new Clip(left + rx, top + ry, right - rx, bottom - ry), rgba(quad.color()));
        }
        if (hintBox != null) {
            if (!admit(hintBox.x() - 1, hintBox.y() - 1, hintBox.x() + hintBox.width() + 1, hintBox.y() + hintBox.height() + 3,
                    new Clip(0, 0, width, height), null)) return;
        } else if (!admit(left, top, right, bottom, c, solid)) return;
        boolean clipped = left + entranceLeft < c.left() || top + entranceTop < c.top() || right + entranceRight > c.right() || bottom + entranceBottom > c.bottom()
                || tab != null && (tab.anchorX() < c.left() || tab.anchorX() > c.right() || tab.anchorY() < c.top() || tab.anchorY() > c.bottom());
        boolean aligned = g.edgeXY() == 0 && g.edgeYX() == 0;
        boolean full = !fixed(g.x(), g.y()) || !fixed(g.edgeXX(), g.edgeXY()) || !fixed(g.edgeYX(), g.edgeYY());
        boolean fullClip = clipped && (!fixed(c.left(), c.top()) || !fixed(c.right(), c.bottom()));
        boolean sprite = kind == Kind.SPRITE || kind == Kind.SPRITE_LINEAR;
        float u = quad.u() + (quad.page() & 7) * 128;
        float v = quad.v() + (quad.page() >> 3) * 128;
        boolean fullUv = sprite && (!fixed(u, v) || !fixed(quad.uWidth(), quad.vHeight()));
        int code = kind == Kind.CORNER_GRADIENT ? 13 : kind == Kind.OBFUSCATED ? 14 : kind.ordinal();
        header(code | (scrollbar == null ? 0 : 1 << 26) | (hintBox == null ? 0 : hintContent ? 1 << 25 : 1 << 24) | (aligned ? AXIS_ALIGNED : 0) | (full ? FULL_GEOMETRY : 0) | (clipped ? CLIPPED : 0)
                | (fullClip ? FULL_CLIP : 0) | (quad.color() == -1 ? WHITE : 0) | (fullUv ? FULL_UV : 0));
        if (clipped) {
            pair(c.left(), c.top(), fullClip);
            pair(c.right(), c.bottom(), fullClip);
        }
        pair(g.x(), g.y(), full);
        if (aligned) pair(g.edgeXX(), g.edgeYY(), full);
        else {
            pair(g.edgeXX(), g.edgeXY(), full);
            pair(g.edgeYX(), g.edgeYY(), full);
        }
        if (quad.color() != -1) put(rgba(quad.color()));
        switch (kind) {
            case CORNER_GRADIENT -> put(Float.floatToRawIntBits(quad.radiusX() / quad.radiusY()));
            case GRADIENT_X, GRADIENT_Y, RADIAL -> put(rgba(quad.endColor()));
            case ROUNDED -> put(Math.round(Math.clamp(quad.radiusX(), 0f, .5f) * 65535) | Math.round(Math.clamp(quad.radiusY(), 0f, .5f) * 65535) << 16);
            case SPRITE, SPRITE_LINEAR -> {
                pair(u, v, fullUv);
                pair(quad.uWidth(), quad.vHeight(), fullUv);
            }
            default -> {}
        }
    }

    private static Clip extent(Quad quad) {
        Geometry g = quad.geometry();
        return new Clip(g.x() + Math.min(0, g.edgeXX()) + Math.min(0, g.edgeYX()), g.y() + Math.min(0, g.edgeXY()) + Math.min(0, g.edgeYY()),
                g.x() + Math.max(0, g.edgeXX()) + Math.max(0, g.edgeYX()), g.y() + Math.max(0, g.edgeXY()) + Math.max(0, g.edgeYY()));
    }

    private void tween(Quad a, Quad b, PaintPair match) {
        Geometry g = a.geometry(), h = b.geometry();
        Clip p = extent(a), q = extent(b), c = visibleClip(a.clip()), d = visibleClip(b.clip());
        Clip union = new Clip(Math.min(c.left(), d.left()), Math.min(c.top(), d.top()), Math.max(c.right(), d.right()), Math.max(c.bottom(), d.bottom()));
        if (!admit(Math.min(p.left(), q.left()), Math.min(p.top(), q.top()), Math.max(p.right(), q.right()), Math.max(p.bottom(), q.bottom()), union, null)) return;
        animated = true;
        header(12 | 1 << 13);
        int descriptor = length;
        put(0);
        int flags = a.kind().ordinal() | match.color().ordinal() << 12 | match.endColor().ordinal() << 14;
        boolean aligned = g.edgeXY() == 0 && g.edgeYX() == 0 && h.edgeXY() == 0 && h.edgeYX() == 0;
        if (aligned) flags |= 1 << 18;
        flags |= tweenPair(g.x(), g.y(), h.x(), h.y(), 4);
        flags |= tweenPair(g.edgeXX(), aligned ? g.edgeYY() : g.edgeXY(), h.edgeXX(), aligned ? h.edgeYY() : h.edgeXY(), 5);
        if (!aligned) flags |= tweenPair(g.edgeYX(), g.edgeYY(), h.edgeYX(), h.edgeYY(), 6);
        if (p.left() + entranceLeft < c.left() || p.top() + entranceTop < c.top() || p.right() + entranceRight > c.right() || p.bottom() + entranceBottom > c.bottom()
                || q.left() + entranceLeft < d.left() || q.top() + entranceTop < d.top() || q.right() + entranceRight > d.right() || q.bottom() + entranceBottom > d.bottom()) {
            flags |= 1 << 17;
            flags |= tweenPair(c.left(), c.top(), d.left(), d.top(), 7);
            flags |= tweenPair(c.right(), c.bottom(), d.right(), d.bottom(), 8);
        }
        put(rgba(a.color()));
        if (a.color() != b.color()) { flags |= 1 << 9; put(rgba(b.color())); }
        switch (a.kind()) {
            case GRADIENT_X, GRADIENT_Y, RADIAL -> {
                put(rgba(a.endColor()));
                if (a.endColor() != b.endColor()) { flags |= 1 << 10; put(rgba(b.endColor())); }
            }
            case ROUNDED -> flags |= tweenPair(a.radiusX(), a.radiusY(), b.radiusX(), b.radiusY(), 11);
            case SPRITE, SPRITE_LINEAR -> {
                pair(a.u() + (a.page() & 7) * 128, a.v() + (a.page() >> 3) * 128, true);
                pair(a.uWidth(), a.vHeight(), true);
            }
            default -> {}
        }
        words[descriptor] = flags;
    }

    private int tweenPair(float x, float y, float hotX, float hotY, int flag) {
        boolean wide = !fixed(x, y) || !fixed(hotX, hotY);
        pair(x, y, wide);
        int flags = wide ? 1 << (flag + 16) : 0;
        if (x != hotX || y != hotY) {
            pair(hotX, hotY, wide);
            flags |= 1 << flag;
        }
        return flags;
    }

    private void mesh(SunscreenMesh mesh) {
        if (mesh.opacity() <= 0f) return;
        int meshId = ++scene | Math.round((1f - mesh.opacity()) * 65535f) << 16;
        for (SunscreenMesh.Batch batch : mesh.batches()) {
            List<SunscreenMesh.Vertex> vertices = batch.vertices();
            List<Integer> indices = batch.indices();
            if (indices.isEmpty()) continue;
            Clip outer = visibleClip(mesh.clip());
            Clip inner = batch.clip();
            Clip clip = new Clip(Math.max(inner.left(), outer.left()), Math.max(inner.top(), outer.top()),
                    Math.min(inner.right(), outer.right()), Math.min(inner.bottom(), outer.bottom()));
            if (clip.left() >= clip.right() || clip.top() >= clip.bottom()) continue;
            SunscreenMesh.Orbit orbit = batch.orbit();
            int orbitAddress = orbit == null ? 0 : orbits.computeIfAbsent(orbit, this::writeOrbit);
            int material = length;
            SunscreenMesh.State state = batch.state();
            SunscreenMesh.Texture texture = batch.texture();
            put(meshId);
            put(Float.floatToRawIntBits(clip.left()));
            put(Float.floatToRawIntBits(clip.top()));
            put(Float.floatToRawIntBits(clip.right()));
            put(Float.floatToRawIntBits(clip.bottom()));
            int flags = state.depthFunction() - 512 | (state.alphaFunction() - 512) << 3 | (state.depthWrite() ? 64 : 0);
            boolean emission = vertices.stream().anyMatch(vertex -> vertex.emission() != 0);
            if (texture != null) flags |= 128 | (texture.linear() ? 256 : 0) | (texture.repeatU() ? 512 : 0) | (texture.repeatV() ? 1024 : 0) | (texture.mask() ? 2048 : 0);
            if (emission) flags |= 4096;
            if (orbit != null) flags |= orbit.cull() ? 24576 : 8192;
            put(flags);
            put(Float.floatToRawIntBits(state.alphaReference()));
            put(blend(state.sourceBlend()) | blend(state.destBlend()) << 4 | blend(state.sourceAlphaBlend()) << 8 | blend(state.destAlphaBlend()) << 12);
            if (texture != null) {
                int x = texture.x() + (texture.page() & 7) * 128;
                int y = texture.y() + (texture.page() >> 3) * 128;
                put(x | y << 16);
                put(texture.width() | texture.height() << 16);
            }
            if (orbit != null) put(orbitAddress);
            int base = length;
            int stride = emission ? 8 : 7;
            for (SunscreenMesh.Vertex vertex : vertices) {
                put(Float.floatToRawIntBits(vertex.x()));
                put(Float.floatToRawIntBits(vertex.y()));
                put(Float.floatToRawIntBits(vertex.depth()));
                put(Float.floatToRawIntBits(vertex.inverseW()));
                put(Float.floatToRawIntBits(vertex.u()));
                put(Float.floatToRawIntBits(vertex.v()));
                put(rgba(vertex.color()));
                if (emission) put(rgba(vertex.emission()));
            }
            List<Clip> swept = orbit == null ? List.of() : vertices.stream().map(vertex -> orbitBounds(vertex, orbit, clip)).toList();
            for (int i = 0; i < indices.size(); i += 3) {
                int a = indices.get(i);
                int b = indices.get(i + 1);
                int c = indices.get(i + 2);
                SunscreenMesh.Vertex first = vertices.get(a);
                SunscreenMesh.Vertex second = vertices.get(b);
                SunscreenMesh.Vertex third = vertices.get(c);
                float left = Math.min(first.x(), Math.min(second.x(), third.x()));
                float top = Math.min(first.y(), Math.min(second.y(), third.y()));
                float right = Math.max(first.x(), Math.max(second.x(), third.x()));
                float bottom = Math.max(first.y(), Math.max(second.y(), third.y()));
                if (orbit != null) {
                    Clip firstBounds = swept.get(a), secondBounds = swept.get(b), thirdBounds = swept.get(c);
                    left = Math.min(firstBounds.left(), Math.min(secondBounds.left(), thirdBounds.left()));
                    top = Math.min(firstBounds.top(), Math.min(secondBounds.top(), thirdBounds.top()));
                    right = Math.max(firstBounds.right(), Math.max(secondBounds.right(), thirdBounds.right()));
                    bottom = Math.max(firstBounds.bottom(), Math.max(secondBounds.bottom(), thirdBounds.bottom()));
                }
                if (!admit(left, top, right, bottom, clip, null)) continue;
                header(8 | (orbit == null ? 0 : ORBIT_MESH) | material << 16);
                put(base + a * stride | (base + b * stride) << 16);
                put(base + c * stride);
            }
        }
    }

    private int writeOrbit(SunscreenMesh.Orbit orbit) {
        int address = length;
        pair(orbit.centerX(), orbit.centerY(), true);
        pair(orbit.focalX(), orbit.focalY(), true);
        pair(orbit.anchorX(), orbit.anchorY(), true);
        put(Float.floatToRawIntBits(orbit.distance()));
        pair(orbit.depthScale(), orbit.depthOffset(), true);
        return address;
    }

    private static Clip orbitBounds(SunscreenMesh.Vertex vertex, SunscreenMesh.Orbit orbit, Clip clip) {
        float w = 1 / vertex.inverseW();
        float x = (vertex.x() - orbit.centerX()) * w / orbit.focalX();
        float y = (vertex.y() - orbit.centerY()) * w / orbit.focalY();
        float z = orbit.distance() - w;
        float dx = Math.abs(x) * (1 - ORBIT_COSINE) + Math.abs(z) * ORBIT_SINE;
        float dy = Math.abs(y) * (1 - ORBIT_COSINE) + (Math.abs(z) + Math.abs(x) * ORBIT_SINE) * ORBIT_SINE;
        float dz = Math.abs(z) * (1 - ORBIT_COSINE * ORBIT_COSINE) + (Math.abs(x) + Math.abs(y)) * ORBIT_SINE;
        float near = w - dz;
        if (!(near > 0.1f)) return clip;
        float far = w + dz;
        float left = x - dx, right = x + dx, top = y - dy, bottom = y + dy;
        return new Clip(orbit.centerX() + orbit.focalX() * left / (left < 0 ? near : far),
                orbit.centerY() + orbit.focalY() * top / (top < 0 ? near : far),
                orbit.centerX() + orbit.focalX() * right / (right > 0 ? near : far),
                orbit.centerY() + orbit.focalY() * bottom / (bottom > 0 ? near : far));
    }

    private static int blend(int factor) {
        if (factor == 0 || factor == 1) return factor;
        if (factor >= 768 && factor <= 776) return factor - 766;
        throw new IllegalArgumentException("Unsupported ReScreen Blend Factor " + factor);
    }

    private boolean admit(float left, float top, float right, float bottom, Clip clip, Solid solid) {
        if (tab != null) {
            left = Math.min(left, tab.anchorX());
            top = Math.min(top, tab.anchorY());
            right = Math.max(right, tab.anchorX());
            bottom = Math.max(bottom, tab.anchorY());
        }
        left += entranceLeft;
        top += entranceTop;
        right += entranceRight;
        bottom += entranceBottom;
        left = Math.max(left, clip.left());
        top = Math.max(top, clip.top());
        right = Math.min(right, clip.right());
        bottom = Math.min(bottom, clip.bottom());
        float sourceLeft = left, sourceTop = top, sourceRight = right, sourceBottom = bottom;
        if (left < right && top < bottom && !layouts.isEmpty()) {
            Clip swept = new Clip(left, top, right, bottom);
            for (LayoutMotion motion : layouts.reversed()) {
                Clip start = shift(swept, motion.source(), motion.start());
                Clip target = shift(swept, motion.source(), motion.target());
                swept = new Clip(Math.min(swept.left(), Math.min(start.left(), target.left())),
                        Math.min(swept.top(), Math.min(start.top(), target.top())),
                        Math.max(swept.right(), Math.max(start.right(), target.right())),
                        Math.max(swept.bottom(), Math.max(start.bottom(), target.bottom())));
            }
            left = sourceLeft = swept.left();
            top = sourceTop = swept.top();
            right = sourceRight = swept.right();
            bottom = sourceBottom = swept.bottom();
        }
        if (scrollbar != null) {
            Clip track = scrollbar.track();
            if (scrolls.get(scroll - 1).horizontal()) {
                left = sourceLeft = Math.max(track.left(), clip.left());
                right = sourceRight = Math.min(track.right(), clip.right());
            } else {
                top = sourceTop = Math.max(track.top(), clip.top());
                bottom = sourceBottom = Math.min(track.bottom(), clip.bottom());
            }
        } else if (scroll != 0) {
            Scroll region = scrolls.get(scroll - 1);
            Clip bounds = region.viewport();
            int vertical = scroll;
            if (region.horizontal()) {
                float lo = region.minimum() - region.offset(), hi = region.maximum() - region.offset();
                sourceLeft = Math.max(left, bounds.left() + lo);
                sourceRight = Math.min(right, bounds.right() + hi);
                left = Math.max(bounds.left(), sourceLeft - hi);
                right = Math.min(bounds.right(), sourceRight - lo);
                vertical = scrollParents.get(scroll - 1);
            } else {
                left = sourceLeft = Math.max(left, bounds.left());
                right = sourceRight = Math.min(right, bounds.right());
            }
            if (vertical > 0) {
                Scroll motion = scrolls.get(vertical - 1);
                float lo = motion.minimum() - motion.offset(), hi = motion.maximum() - motion.offset();
                sourceTop = Math.max(top, bounds.top() + lo);
                sourceBottom = Math.min(bottom, bounds.bottom() + hi);
                top = Math.max(bounds.top(), sourceTop - hi);
                bottom = Math.min(bounds.bottom(), sourceBottom - lo);
            }
        }
        if (popup != null && left < right && top < bottom) {
            Clip bounds = popup.bounds(), start = popup.start();
            float scaleX = (start.right() - start.left()) / Math.max(1f, bounds.right() - bounds.left());
            float scaleY = (start.bottom() - start.top()) / Math.max(1f, bounds.bottom() - bounds.top());
            float shiftX = start.left() - bounds.left(), shiftY = start.top() - bounds.top();
            float centerX = (bounds.left() + bounds.right()) / 2f, centerY = (bounds.top() + bounds.bottom()) / 2f;
            left = Math.min(centerX, Math.min(left, bounds.left() + (left - bounds.left()) * scaleX) + Math.min(0f, shiftX));
            right = Math.max(centerX, Math.max(right, bounds.left() + (right - bounds.left()) * scaleX) + Math.max(0f, shiftX));
            top = Math.min(centerY, Math.min(top, bounds.top() + (top - bounds.top()) * scaleY) + Math.min(0f, shiftY));
            bottom = Math.max(centerY, Math.max(bottom, bounds.top() + (bottom - bounds.top()) * scaleY) + Math.max(0f, shiftY));
        }
        if (!mapCapture) {
            left = Math.max(0, left);
            right = Math.min(width, right);
            top = Math.max(0, top);
            bottom = Math.min(height, bottom);
        }
        if (!(left < right && top < bottom && sourceTop < sourceBottom && sourceLeft < sourceRight)) return false;
        if ((popup != null || !layouts.isEmpty()) && scroll != 0) popupCommands.add(length);
        entries.add(new Entry(length, (int) left, (int) top, (int) Math.ceil(right) - 1, (int) Math.ceil(bottom) - 1,
                (int) Math.floor(sourceLeft), (int) Math.floor(sourceTop), (int) Math.ceil(sourceRight) - 1, (int) Math.ceil(sourceBottom) - 1, scroll, solid));
        return true;
    }

    private static Clip shift(Clip clip, Clip from, Clip to) {
        float x = to.left() - from.left(), y = to.top() - from.top();
        return new Clip(clip.left() + x, clip.top() + y, clip.right() + x, clip.bottom() + y);
    }

    private void indexScrolls() {
        if (scrolls.isEmpty()) return;
        List<Entry> indexed = new ArrayList<>();
        for (int first = 0; first < entries.size();) {
            Entry entry = entries.get(first);
            int end = first + 1;
            if (entry.scope != 0 && indexedPrimitive(entry)) {
                while (end < entries.size() && entries.get(end).scope == entry.scope && indexedPrimitive(entries.get(end))) end++;
            }
            List<Entry> run = entries.subList(first, end);
            if (run.size() >= 4) indexed.add(indexRun(run, entry.scope));
            else indexed.addAll(run);
            first = end;
        }
        entries.clear();
        entries.addAll(indexed);
    }

    private void groupHint(int first) {
        List<Entry> children = entries.subList(first, entries.size());
        Entry area = children.getFirst();
        int left = area.left, top = area.top, right = area.right, bottom = area.bottom;
        int sourceLeft = area.sourceLeft, sourceTop = area.sourceTop, sourceRight = area.sourceRight, sourceBottom = area.sourceBottom;
        for (Entry child : children) {
            if (child.scope != area.scope) return;
            left = Math.min(left, child.left);
            top = Math.min(top, child.top);
            right = Math.max(right, child.right);
            bottom = Math.max(bottom, child.bottom);
            sourceTop = Math.min(sourceTop, child.sourceTop);
            sourceBottom = Math.max(sourceBottom, child.sourceBottom);
            sourceLeft = Math.min(sourceLeft, child.sourceLeft);
            sourceRight = Math.max(sourceRight, child.sourceRight);
        }
        int descriptor = length;
        header(15);
        put(children.size());
        for (int i = 0; i < children.size(); i += 2) {
            int high = i + 1 < children.size() ? children.get(i + 1).command : 0;
            put(children.get(i).command | high << 16);
        }
        children.clear();
        entries.add(new Entry(descriptor, left, top, right, bottom, sourceLeft, sourceTop, sourceRight, sourceBottom, area.scope, null));
    }

    private boolean indexedPrimitive(Entry entry) {
        int flags = words[entry.command], kind = flags & 15;
        if (kind == 8 && (flags & ORBIT_MESH) != 0) return false;
        return !popupCommands.contains(entry.command) && (flags & 1 << 26) == 0 && !(kind == 9 && (flags & 1 << 19) != 0)
                && kind != 10 && kind != 11 && kind != 13 && kind != 14 && kind != 15;
    }

    private Entry indexRun(List<Entry> run, int scope) {
        return indexRun(run, scope, 4, 3);
    }

    private Entry indexRun(List<Entry> run, int scope, int widthBits, int heightBits) {
        int left = width, top = height, right = 0, bottom = 0;
        int sourceLeft = Integer.MAX_VALUE, sourceTop = Integer.MAX_VALUE, sourceRight = Integer.MIN_VALUE, sourceBottom = Integer.MIN_VALUE;
        boolean conditional = false, selectable = false, entering = false;
        for (Entry entry : run) {
            left = Math.min(left, entry.left);
            top = Math.min(top, entry.top);
            right = Math.max(right, entry.right);
            bottom = Math.max(bottom, entry.bottom);
            sourceTop = Math.min(sourceTop, entry.sourceTop);
            sourceBottom = Math.max(sourceBottom, entry.sourceBottom);
            sourceLeft = Math.min(sourceLeft, entry.sourceLeft);
            sourceRight = Math.max(sourceRight, entry.sourceRight);
            conditional |= (words[entry.command] & CONDITIONAL) != 0;
            selectable |= (words[entry.command] & 1 << 15) != 0;
            entering |= hasEntrance(words[entry.command]);
        }
        int x0 = sourceLeft >> widthBits, y0 = sourceTop >> heightBits;
        int columns = (sourceRight >> widthBits) - x0 + 1, rows = (sourceBottom >> heightBits) - y0 + 1;
        if ((long) columns * rows + length + 6 >= CAPACITY) throw new Capacity();
        int descriptor = length;
        put(9 | 2048 | (conditional ? 4096 : 0) | (selectable ? 1 << 17 : 0) | (entering ? 1 << 18 : 0));
        put(scope);
        put(x0);
        put(y0);
        put(columns);
        put(rows);
        int directory = length;
        int[] counts = new int[columns * rows];
        for (Entry entry : run) {
            for (int y = entry.sourceTop >> heightBits; y <= entry.sourceBottom >> heightBits; y++) {
                int row = (y - y0) * columns - x0;
                for (int x = entry.sourceLeft >> widthBits; x <= entry.sourceRight >> widthBits; x++) counts[row + x]++;
            }
        }
        int[] starts = new int[counts.length + 1];
        for (int cell = 0; cell < counts.length; cell++) {
            if ((long) starts[cell] + counts[cell] > CAPACITY * 16L) throw new Capacity();
            starts[cell + 1] = starts[cell] + counts[cell];
            counts[cell] = starts[cell];
            put(0);
        }
        int[] refs = new int[starts[counts.length]];
        for (Entry entry : run) {
            for (int y = entry.sourceTop >> heightBits; y <= entry.sourceBottom >> heightBits; y++) {
                int row = (y - y0) * columns - x0;
                for (int x = entry.sourceLeft >> widthBits; x <= entry.sourceRight >> widthBits; x++) refs[counts[row + x]++] = entry.command;
            }
        }
        for (int cell = 0; cell < counts.length; cell++) {
            int from = starts[cell], to = counts[cell];
            if (from == to) continue;
            int adjacent = cell % columns == 0 ? -1 : cell - 1;
            if (adjacent < 0 || !Arrays.equals(refs, from, to, refs, starts[adjacent], counts[adjacent])) {
                adjacent = cell - columns;
                if (adjacent >= 0 && !Arrays.equals(refs, from, to, refs, starts[adjacent], counts[adjacent])) adjacent = -1;
            }
            if (adjacent >= 0) words[directory + cell] = words[directory + adjacent];
            else {
                words[directory + cell] = length | (to - from) << 16;
                for (int i = from; i < to; i += 2) put(refs[i] | (i + 1 < to ? refs[i + 1] << 16 : 0));
            }
        }
        return new Entry(descriptor, left, top, right, bottom, sourceLeft, sourceTop, sourceRight, sourceBottom, scope, null);
    }

    private int[] finish() {
        for (int tile = 32; tile <= 65536; tile *= 2) {
            int columns = Math.ceilDiv(width, tile);
            int rows = Math.ceilDiv(height, tile);
            if ((long) columns * rows + length >= CAPACITY) continue;
            int[] counts = new int[columns * rows];
            int[] flags = new int[counts.length];
            int[] cutoff = new int[counts.length];
            int[] background = new int[counts.length];
            int order = 0;
            for (Entry entry : entries) {
                order++;
                for (int y = entry.top / tile; y <= entry.bottom / tile; y++) {
                    for (int x = entry.left / tile; x <= entry.right / tile; x++) {
                        int bin = y * columns + x;
                        if (entry.solid != null && entry.solid.covers(x * tile, y * tile, Math.min(width, (x + 1) * tile), Math.min(height, (y + 1) * tile))) {
                            cutoff[bin] = order;
                            background[bin] = entry.solid.rgba;
                            counts[bin] = 0;
                            flags[bin] = Integer.MIN_VALUE;
                        } else {
                            counts[bin]++;
                            int kind = words[entry.command] & 15;
                            if (kind == 10 || kind == 11 || (words[entry.command] & (1 << 15 | 1 << 17)) != 0) flags[bin] |= 1 << 28;
                            if (kind == 13 || kind == 14) {
                                flags[bin] |= 1 << 27;
                                timed = true;
                            }
                            if (hasEntrance(words[entry.command])) flags[bin] |= 1 << 26;
                            if (kind == 8 && (words[entry.command] & ORBIT_MESH) != 0) flags[bin] |= 1 << 25;
                            flags[bin] |= (words[entry.command] & CONDITIONAL) << 20 | (words[entry.command] & 2048) << 18 | (words[entry.command] & 4096) << 18;
                        }
                    }
                }
            }
            long total = length + counts.length;
            boolean opaque = true;
            for (int i = 0; i < counts.length; i++) {
                if (cutoff[i] != 0) total += 2 + (counts[i] + 1) / 2;
                else {
                    opaque = false;
                    if (counts[i] != 0) total += 1 + (counts[i] + 1) / 2;
                }
            }
            if (total > CAPACITY) continue;
            int beforeHover = length;
            writeMapHover((int) (CAPACITY - total));
            total += length - beforeHover;
            words[2] = tile | (timed ? 1 << 25 : 0) | (notices.isEmpty() ? 0 : 1 << 26) | (animated ? 1 << 28 : 0) | (hits.isEmpty() ? 0 : Integer.MIN_VALUE) | (scrolls.isEmpty() && dropdowns.isEmpty() ? 0 : 1 << 30) | (opaque ? 1 << 29 : 0) | (words[6] == 0 ? 0 : 1 << 27) | (areas.isEmpty() && this.rows.isEmpty() ? 0 : 1 << 24) | (close == null ? 0 : 1 << 21) | (dropdowns.isEmpty() ? 0 : 1 << 23);
            if (cursor != null) words[2] |= 1 << 22;
            if (!entrances.isEmpty()) words[2] |= 1 << 20;
            if (words[12] != 0) words[2] |= 1 << 19 | 1 << 30;
            words[3] = length;
            int directory = length;
            words = Arrays.copyOf(words, (int) total);
            length += counts.length;
            int[] next = new int[counts.length];
            for (int i = 0; i < counts.length; i++) {
                if (counts[i] == 0 && cutoff[i] == 0) continue;
                words[directory + i] = length;
                words[length++] = counts[i] | flags[i];
                if (cutoff[i] != 0) words[length++] = background[i];
                next[i] = length * 2;
                length += (counts[i] + 1) / 2;
            }
            order = 0;
            for (Entry entry : entries) {
                order++;
                for (int y = entry.top / tile; y <= entry.bottom / tile; y++) {
                    for (int x = entry.left / tile; x <= entry.right / tile; x++) {
                        int bin = y * columns + x;
                        if (order <= cutoff[bin]) continue;
                        int slot = next[bin]++;
                        words[slot / 2] |= entry.command << ((slot & 1) * 16);
                    }
                }
            }
            return words;
        }
        throw new Capacity();
    }

    private static int rgba(int argb) {
        return argb & 0xff00ff00 | (argb & 255) << 16 | argb >>> 16 & 255;
    }

    private static boolean hasEntrance(int header) {
        return (header & ((header & 15) == 8 ? 1 << 14 : 1 << 18)) != 0;
    }

    private static boolean fixed(float a, float b) {
        float x = a * 16f;
        float y = b * 16f;
        return x == (short) x && y == (short) y;
    }

    private void pair(float a, float b, boolean full) {
        if (full) {
            put(Float.floatToRawIntBits(a));
            put(Float.floatToRawIntBits(b));
        } else put((int) (a * 16) & 65535 | (int) (b * 16) << 16);
    }

    private void put(int value) {
        if (length == CAPACITY) throw new Capacity();
        if (length == words.length) words = Arrays.copyOf(words, Math.min(CAPACITY, length * 2));
        words[length++] = value;
    }

    private static final class Capacity extends IllegalArgumentException {
        private Capacity() { super("ReScreen Frame Exceeds The Draw Texture Capacity"); }
    }
}
