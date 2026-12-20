package redxax.oxy.remotely.ui.server;

import restudio.resync.protocol.Retrace.Bounds;

import java.util.ArrayList;
import java.util.List;

final class HistoryRegions {
    static boolean overlaps(Bounds a, Bounds b) {
        return a.minX() <= b.maxX() && b.minX() <= a.maxX() && a.minY() <= b.maxY() && b.minY() <= a.maxY()
            && a.minZ() <= b.maxZ() && b.minZ() <= a.maxZ();
    }

    static List<Bounds> subtract(List<Bounds> regions, Bounds newer) {
        var next = new ArrayList<Bounds>();
        for (Bounds a : regions) {
            if (!overlaps(a, newer)) {
                next.add(a);
                continue;
            }
            int x = Math.max(a.minX(), newer.minX()), endX = Math.min(a.maxX(), newer.maxX());
            int z = Math.max(a.minZ(), newer.minZ()), endZ = Math.min(a.maxZ(), newer.maxZ());
            if (a.minX() < x) next.add(new Bounds(a.minX(), a.minY(), a.minZ(), x - 1, a.maxY(), a.maxZ()));
            if (a.maxX() > endX) next.add(new Bounds(endX + 1, a.minY(), a.minZ(), a.maxX(), a.maxY(), a.maxZ()));
            if (a.minZ() < z) next.add(new Bounds(x, a.minY(), a.minZ(), endX, a.maxY(), z - 1));
            if (a.maxZ() > endZ) next.add(new Bounds(x, a.minY(), endZ + 1, endX, a.maxY(), a.maxZ()));
            if (a.minY() < newer.minY()) next.add(new Bounds(x, a.minY(), z, endX, newer.minY() - 1, endZ));
            if (a.maxY() > newer.maxY()) next.add(new Bounds(x, newer.maxY() + 1, z, endX, a.maxY(), endZ));
        }
        return next;
    }
}
