package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.ui.server.RetraceBatch.Cell;
import redxax.oxy.remotely.ui.server.RetraceBatch.Region;

import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

final class RetraceVolume {
    private static final int CELLS = 4096;
    private static final int CUT_RADIUS = 4;
    private final Map<Long, Integer> ceiling = new HashMap<>();
    private final Map<Region, Bits> sections = new HashMap<>();

    private record Bits(BitSet solid, BitSet cut) {}

    RetraceVolume(List<Cell> changes) {
        for (Cell cell : changes) {
            for (int dz = -CUT_RADIUS; dz <= CUT_RADIUS; dz++) {
                for (int dx = -CUT_RADIUS; dx <= CUT_RADIUS; dx++) {
                    if (dx * dx + dz * dz > CUT_RADIUS * CUT_RADIUS) continue;
                    ceiling.merge(column(cell.x() + dx, cell.z() + dz), cell.y() + 1, Math::max);
                }
            }
        }
    }

    void add(Region region, RetraceSectionView view, Map<Integer, String> evidence) {
        var solid = new BitSet(CELLS);
        var cut = new BitSet(CELLS);
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                int top = ceiling.getOrDefault(column(region.x() + x, region.z() + z), Integer.MAX_VALUE);
                for (int y = 0; y < 16; y++) {
                    int i = y << 8 | z << 4 | x;
                    String override = evidence.get(i);
                    if (region.y() + y > top && override == null) cut.set(i);
                    else if (view.opaque(i, override)) solid.set(i);
                }
            }
        }
        sections.put(region, new Bits(solid, cut));
    }

    int faces(Region region, int i, boolean marker) {
        if (marker) return 63;
        var section = sections.get(region);
        if (section.cut.get(i)) return 0;
        if (!section.solid.get(i)) return 63;
        int x = i & 15, y = i >> 8, z = i >> 4 & 15;
        int faces = 63;
        if (y != 0 ? section.solid.get(i - 256) : solid(new Region(region.x(), region.y() - 16, region.z()), i + 3840)) faces &= ~1;
        if (y != 15 ? section.solid.get(i + 256) : solid(new Region(region.x(), region.y() + 16, region.z()), i - 3840)) faces &= ~2;
        if (z != 0 ? section.solid.get(i - 16) : solid(new Region(region.x(), region.y(), region.z() - 16), i + 240)) faces &= ~4;
        if (z != 15 ? section.solid.get(i + 16) : solid(new Region(region.x(), region.y(), region.z() + 16), i - 240)) faces &= ~8;
        if (x != 0 ? section.solid.get(i - 1) : solid(new Region(region.x() - 16, region.y(), region.z()), i + 15)) faces &= ~16;
        if (x != 15 ? section.solid.get(i + 1) : solid(new Region(region.x() + 16, region.y(), region.z()), i - 15)) faces &= ~32;
        return faces;
    }

    private boolean solid(Region region, int index) {
        Bits bits = sections.get(region);
        return bits != null && bits.solid.get(index);
    }

    private static long column(int x, int z) {
        return ((long) x << 32) | (z & 0xffffffffL);
    }
}
