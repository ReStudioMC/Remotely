package redxax.oxy.remotely.sunscreen.api;

import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.Geometry;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.Kind;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.Op;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.Quad;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.TextRows;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class SunscreenTextRowsWire {
    static final int SLOT_WORDS = 512;
    private static final int BIN_WIDTH = 32;
    private static final int MAX_ROWS = 64;

    record Packed(int bins, int[][] slots) {}
    private record Style(int size, int texture, int extent, int tint) {}

    static Packed pack(TextRows strip, int width) {
        int count = strip.count();
        if (count < 1 || count > MAX_ROWS || width > 1024 || !(strip.lineHeight() > 0) || strip.lineHeight() > 32) return null;
        if (strip.top() * 16 != (int) (strip.top() * 16) || strip.lineHeight() * 16 != (int) (strip.lineHeight() * 16)) return null;
        int bins = Math.ceilDiv(width, BIN_WIDTH);
        List<List<Quad>> rows = new ArrayList<>(count);
        for (int i = 0; i < count; i++) rows.add(new ArrayList<>());
        for (Op op : strip.content()) {
            if (!(op instanceof Quad q) || !q.clip().equals(strip.clip())) return null;
            Geometry g = q.geometry();
            if ((q.kind() != Kind.SPRITE && q.kind() != Kind.FILL) || g.edgeXY() != 0 || g.edgeYX() != 0
                    || !(g.edgeXX() > 0) || !(g.edgeYY() > 0) || g.x() < 0 || g.x() >= width) return null;
            int row = (int) Math.floor((g.y() - strip.top()) / strip.lineHeight());
            if (row < 0 || row >= count || g.y() + g.edgeYY() > strip.top() + (row + 1) * strip.lineHeight()) return null;
            rows.get(row).add(q);
        }
        int[][] packed = new int[count][];
        for (int row = 0; row < count; row++) {
            if (rows.get(row).isEmpty()) continue;
            int[] words = packRow(rows.get(row), bins, strip.top() + row * strip.lineHeight());
            if (words == null) return null;
            packed[Math.floorMod(strip.firstLine() + row, count)] = words;
        }
        return new Packed(bins, packed);
    }

    private static int[] packRow(List<Quad> row, int bins, float top) {
        if (row.size() > 255) return null;
        int[] words = new int[SLOT_WORDS];
        int positions = 1 + bins;
        Map<Style, Integer> styles = new LinkedHashMap<>();
        for (int index = 0; index < row.size(); index++) {
            Quad q = row.get(index);
            Geometry g = q.geometry();
            float y = g.y() - top;
            float u = q.u() + (q.page() & 7) * 128;
            float v = q.v() + (q.page() >> 3) * 128;
            if (!fixed(g.x(), y) || !fixed(g.edgeXX(), g.edgeYY()) || !fixed(u, v) || !fixed(q.uWidth(), q.vHeight())) return null;
            var style = new Style(pair(g.edgeXX(), g.edgeYY()), q.kind() == Kind.FILL ? -1 : pair(u, v), pair(q.uWidth(), q.vHeight()), rgba(q.color()));
            int id = styles.computeIfAbsent(style, ignored -> styles.size());
            words[positions + index] = (int) (g.x() * 16) | (int) (y * 16) << 14 | id << 23;
        }
        int palette = positions + row.size();
        int length = palette + styles.size() * 4;
        if (length > SLOT_WORDS) return null;
        words[0] = palette;
        for (var entry : styles.entrySet()) {
            int at = palette + entry.getValue() * 4;
            Style style = entry.getKey();
            words[at] = style.size();
            words[at + 1] = style.texture();
            words[at + 2] = style.extent();
            words[at + 3] = style.tint();
        }
        for (int bin = 0; bin < bins; bin++) {
            int start = length;
            int hits = 0;
            int left = bin * BIN_WIDTH, right = left + BIN_WIDTH;
            for (int index = 0; index < row.size(); index++) {
                Geometry g = row.get(index).geometry();
                if (g.x() >= right || g.x() + g.edgeXX() <= left) continue;
                int at = start + hits / 4;
                if (at >= SLOT_WORDS) return null;
                words[at] |= index << ((hits++ & 3) * 8);
            }
            if (hits != 0) words[1 + bin] = start | hits << 16;
            length += Math.ceilDiv(hits, 4);
        }
        return words;
    }

    private static int pair(float x, float y) {
        return (int) (x * 16) & 65535 | (int) (y * 16) << 16;
    }

    private static boolean fixed(float x, float y) {
        return x * 16 == (short) (x * 16) && y * 16 == (short) (y * 16);
    }

    private static int rgba(int argb) {
        return argb & 0xff00ff00 | (argb & 255) << 16 | argb >>> 16 & 255;
    }
}
