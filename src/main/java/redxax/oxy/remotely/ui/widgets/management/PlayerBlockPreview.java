package redxax.oxy.remotely.ui.widgets.management;

import redxax.oxy.remotely.data.flow.player.PlayerSceneUpdate.Block;
import restudio.rebase.worldmap.WorldMapOcclusion;

import java.util.ArrayList;
import java.util.List;

final class PlayerBlockPreview {
    private record Edit(int serial, Block before, Block after, long until) {}
    private final List<Edit> edits = new ArrayList<>();
    private boolean dirty;

    static boolean cube(String state) {
        int properties = state.indexOf('[');
        if (properties > 0) state = state.substring(0, properties);
        return WorldMapOcclusion.solid(state) || state.startsWith("minecraft:") && (state.endsWith("_planks") || state.endsWith("_wool")
                || state.endsWith("_concrete") || state.endsWith("_log") || state.endsWith("_stained_glass") || state.equals("minecraft:glass")
                || state.equals("minecraft:cobbled_deepslate") || state.equals("minecraft:obsidian") || state.equals("minecraft:bricks"));
    }

    boolean removed(int x, int y, int z) {
        for (int i = 0; i < edits.size(); i++) {
            Edit edit = edits.get(i);
            if (edit.before != null && at(edit.after, x, y, z)) return true;
        }
        return false;
    }

    void clear() {
        dirty |= !edits.isEmpty();
        edits.clear();
    }

    void cancel(int serial) {
        dirty |= edits.removeIf(edit -> edit.serial == serial);
    }

    boolean predict(int serial, List<Block> blocks, int x, int y, int z, String state, Block source, long now) {
        if (edits.size() >= 12) return false;
        for (Edit edit : edits) if (at(edit.after, x, y, z)) return false;
        Block before = state == null ? source : null;
        if (state != null && find(blocks, x, y, z) != null) return false;
        Block after = new Block(x, y, z, state == null ? "minecraft:air" : state, source.biome(), 63, source.light());
        edits.add(new Edit(serial, before, after, now + 550_000_000L));
        dirty = true;
        return true;
    }

    static Block find(List<Block> blocks, int x, int y, int z) {
        for (Block block : blocks) if (at(block, x, y, z)) return block;
        return null;
    }

    private static boolean at(Block block, int x, int y, int z) {
        return block.x() == x && block.y() == y && block.z() == z;
    }

    boolean refresh(List<Block> snapshot, long now) {
        for (int i = edits.size() - 1; i >= 0; i--) {
            Edit edit = edits.get(i);
            Block cell = edit.after;
            if (now < edit.until) {
                if (snapshot == null) continue;
                Block current = find(snapshot, cell.x(), cell.y(), cell.z());
                if (current == edit.before || current != null && edit.before != null && current.state().equals(edit.before.state())) continue;
            }
            edits.remove(i);
            dirty = true;
        }
        boolean changed = dirty;
        dirty = false;
        return changed;
    }

    List<Block> display(List<Block> blocks, PlayerTerrain terrain) {
        if (edits.isEmpty()) return blocks;
        var result = new ArrayList<>(blocks);
        for (Edit edit : edits) {
            Block cell = edit.after;
            if (edit.before == null) {
                result.add(cell);
                continue;
            }
            int missing = 63;
            for (int i = 0; i < result.size(); i++) {
                Block block = result.get(i);
                int dx = cell.x() - block.x(), dy = cell.y() - block.y(), dz = cell.z() - block.z();
                int distance = Math.abs(dx) + Math.abs(dy) + Math.abs(dz);
                if (distance == 0) result.set(i, cell);
                if (distance != 1) continue;
                int face = dx < 0 ? 16 : dx > 0 ? 32 : dy < 0 ? 1 : dy > 0 ? 2 : dz < 0 ? 4 : 8;
                missing &= ~face;
                if ((block.faces() & face) == 0) result.set(i, new Block(block.x(), block.y(), block.z(), block.state(), block.biome(), block.faces() | face, block.light(), block.sides()));
            }
            if (terrain == null) continue;
            for (int face = 1; face <= 32; face <<= 1) {
                if ((missing & face) == 0) continue;
                int x = cell.x() + (face == 16 ? 1 : face == 32 ? -1 : 0);
                int y = cell.y() + (face == 1 ? 1 : face == 2 ? -1 : 0);
                int z = cell.z() + (face == 4 ? 1 : face == 8 ? -1 : 0);
                Block exposed = terrain.exposed(x, y, z, face, cell.light());
                if (exposed != null) result.add(exposed);
            }
        }
        return result;
    }
}
