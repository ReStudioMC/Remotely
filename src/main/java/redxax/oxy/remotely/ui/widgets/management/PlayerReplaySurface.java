package redxax.oxy.remotely.ui.widgets.management;

import redxax.oxy.remotely.data.flow.ReSyncWorldMapDataProvider;
import redxax.oxy.remotely.flow.data.FlowJson;
import restudio.rebase.ui.worldmap.WorldMapAssets;
import restudio.rebase.ui.worldmap.WorldMapRenderer;
import restudio.rebase.ui.worldmap.WorldMapSession;
import restudio.rebase.worldmap.WorldSurfaceChunk;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.IDrawContext;
import restudio.resync.protocol.PlayerRecording;
import restudio.resync.protocol.PlayerSceneView;

import java.nio.ByteBuffer;
import java.util.List;

final class PlayerReplaySurface implements WorldMapRenderer, WorldMapAssets {
    private static final int SIZE = 32;
    final WorldMapSession session = new WorldMapSession(this, this, null);
    private State visible = State.EMPTY;
    private long revision;

    static final class State {
        static final State EMPTY = new State(null, new WorldSurfaceChunk[SIZE][]);
        private final String world;
        private final WorldSurfaceChunk[][] rows;

        private State(String world, WorldSurfaceChunk[][] rows) {
            this.world = world;
            this.rows = rows;
        }

        private static WorldSurfaceChunk get(WorldSurfaceChunk[][] rows, int x, int z) {
            WorldSurfaceChunk[] row = rows[z & (SIZE - 1)];
            WorldSurfaceChunk chunk = row == null ? null : row[x & (SIZE - 1)];
            return chunk != null && chunk.chunkX() == x && chunk.chunkZ() == z ? chunk : null;
        }

        State checkpoint(double x, double z) {
            int cx = (int) Math.floor(x) >> 4, cz = (int) Math.floor(z) >> 4;
            int radius = PlayerSceneView.LANDSCAPE_RANGE / 16;
            WorldSurfaceChunk[][] next = rows;
            for (int i = 0; i < SIZE; i++) {
                WorldSurfaceChunk[] row = rows[i];
                if (row == null) continue;
                for (int j = 0; j < SIZE; j++) {
                    WorldSurfaceChunk chunk = row[j];
                    if (chunk == null || Math.abs(chunk.chunkX() - cx) <= radius && Math.abs(chunk.chunkZ() - cz) <= radius) continue;
                    if (next == rows) next = rows.clone();
                    if (next[i] == row) next[i] = row.clone();
                    next[i][j] = null;
                }
            }
            return next == rows ? this : new State(world, next);
        }

        State apply(String recording, String dimension, List<PlayerRecording.Frame> changes) {
            WorldSurfaceChunk[][] original = dimension.equals(world) ? rows : EMPTY.rows;
            WorldSurfaceChunk[][] next = original;
            for (PlayerRecording.Frame frame : changes) {
                String source = FlowJson.string(frame.event(), "world", "");
                ByteBuffer bytes = frame.terrain();
                if (source.isBlank() || bytes == null) throw new IllegalArgumentException("Invalid Recorded Terrain");
                if (!dimension.equals(source)) continue;
                bytes = bytes.duplicate();
                boolean hidden = bytes.remaining() == 10 && bytes.getShort(bytes.position() + 8) == 0;
                int x = bytes.getInt(bytes.position()), z = bytes.getInt(bytes.position() + 4);
                var snapshot = hidden ? null : ReSyncWorldMapDataProvider.decodeChunk(bytes);
                if (hidden) bytes.position(bytes.limit());
                if (bytes.hasRemaining()) throw new IllegalArgumentException("Invalid Recorded Chunk Size");
                WorldSurfaceChunk current = get(next, x, z);
                WorldSurfaceChunk chunk = hidden ? null : snapshot.surface(recording, dimension, frame.tick(), null, current);
                if (current == chunk) continue;
                if (next == original) next = original.clone();
                int row = z & (SIZE - 1);
                if (next[row] == original[row]) next[row] = next[row] == null ? new WorldSurfaceChunk[SIZE] : next[row].clone();
                next[row][x & (SIZE - 1)] = chunk;
            }
            return next == rows && dimension.equals(world) ? this : new State(dimension, next);
        }
    }

    static State baseline(String recording, int index, String encoded) {
        return baseline(recording, index, PlayerRecording.decode(encoded));
    }

    static State baseline(String recording, int index, List<PlayerRecording.Frame> frames) {
        if (frames.isEmpty()) return State.EMPTY;
        if (frames.size() > 441) throw new IllegalArgumentException("Invalid Terrain Checkpoint");
        String world = FlowJson.string(frames.getFirst().event(), "world", "");
        for (PlayerRecording.Frame frame : frames) {
            if (frame.tick() != index * PlayerRecording.PAGE_TICKS || !world.equals(FlowJson.string(frame.event(), "world", "")))
                throw new IllegalArgumentException("Invalid Terrain Checkpoint");
        }
        return State.EMPTY.apply(recording, world, frames);
    }

    void show(State state) {
        if (visible == state) return;
        visible = state;
        revision++;
    }

    @Override public long surfaceRevision(String dimension) { return dimension.equals(visible.world) ? revision : -1; }
    @Override public WorldSurfaceChunk residentChunk(int x, int z) { return State.get(visible.rows, x, z); }
    @Override public void clearCache() { show(State.EMPTY); }

    @Override public void render(IDrawContext context, float panX, float panY, float zoom, int screenWidth, int screenHeight) {}
    @Override public Async<Void> loadExtraColors() { return Async.completed(null); }
    @Override public boolean highQualityLoaded() { return false; }
}
