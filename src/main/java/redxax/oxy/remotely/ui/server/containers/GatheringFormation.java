package redxax.oxy.remotely.ui.server.containers;

import java.util.Random;

final class GatheringFormation {
    private static final double TURN = 2 * Math.PI;
    private static final float SPACING = 1.35f;
    private final Random random = new Random(0x1cbe07L);
    private final int[] occupied;
    private final float[] x, z, yaw;
    private final float[] localX = new float[7], localZ = new float[7], facing = new float[7];
    private int start, end;
    private float centerX, centerZ;

    GatheringFormation(float[] x, float[] z, float[] yaw) {
        occupied = new int[Integer.highestOneBit(x.length) << 2];
        this.x = x;
        this.z = z;
        this.yaw = yaw;
    }

    void place(int slot, int index) {
        if (slot == end) planGroup(slot);
        int member = slot - start;
        float px = centerX + localX[member], pz = centerZ + localZ[member];
        x[index] = px;
        z[index] = pz;
        yaw[index] = facing[member];
        occupied[slot(cell(px), cell(pz))] = index + 1;
    }

    private void planGroup(int first) {
        start = first;
        int size = 2 + random.nextInt(4) + (random.nextFloat() < .16f ? 2 : 0);
        end = first + size;
        double sweep = size == 2 ? 2.3 : 3.9 + random.nextDouble() * 1.5;
        double step = sweep / (size - 1);
        double radius = (.77 + random.nextDouble() * .16) / Math.sin(step * .5);
        double rotation = random.nextDouble() * TURN;
        for (int i = 0; i < size; i++) {
            double angle = rotation + step * (i + .12 * (random.nextDouble() - .5));
            double r = radius + .16 * random.nextDouble();
            localX[i] = (float) (Math.cos(angle) * r);
            localZ[i] = (float) (Math.sin(angle) * r);
            facing[i] = (float) Math.toDegrees(Math.atan2(-localX[i], -localZ[i])) + random.nextFloat() * 26 - 13;
        }
        double reach = Math.sqrt(first) * .88;
        for (int attempt = 0; ; attempt++) {
            double angle = random.nextDouble() * TURN;
            double outline = 1 + .19 * Math.sin(3 * angle + .4) + .12 * Math.cos(5 * angle) + .08 * Math.sin(2 * angle);
            double distance = reach * (.55 + .52 * random.nextDouble()) * outline;
            centerX = (float) (Math.cos(angle) * distance * 1.16);
            centerZ = (float) (Math.sin(angle) * distance);
            boolean clear = true;
            for (int i = 0; i < size && clear; i++) {
                float px = centerX + localX[i], pz = centerZ + localZ[i];
                clear = room(px, pz, cell(px), cell(pz));
            }
            if (clear) return;
            if ((attempt & 15) == 15) reach *= 1.10;
        }
    }

    private boolean room(float px, float pz, int cx, int cz) {
        for (int dx = -2; dx <= 2; dx++) for (int dz = -2; dz <= 2; dz++) {
            int other = occupied[slot(cx + dx, cz + dz)] - 1;
            if (other < 0) continue;
            float ox = x[other] - px, oz = z[other] - pz;
            if (ox * ox + oz * oz < SPACING * SPACING) return false;
        }
        return true;
    }

    private static int cell(float value) { return (int) Math.floor(value / (SPACING * .7f)); }
    private int slot(int cx, int cz) {
        int hash = cx * 0x8da6b343 ^ cz * 0xd8163841;
        int mask = occupied.length - 1;
        int slot = (hash ^ hash >>> 16) & mask;
        while (occupied[slot] != 0) {
            int other = occupied[slot] - 1;
            if (cell(x[other]) == cx && cell(z[other]) == cz) break;
            slot = (slot + 1) & mask;
        }
        return slot;
    }
}
