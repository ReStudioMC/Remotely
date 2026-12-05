package redxax.oxy.remotely.servercontroller.sunscreen;

import org.bukkit.entity.Player;
import redxax.oxy.remotely.sunscreen.api.SunscreenDrawWire;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame;
import redxax.oxy.remotely.sunscreen.api.TextureAtlas;

import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

final class ReScreenTransport implements AutoCloseable {
    private static final int WORDS = 128;
    static final int IMAGE = SunscreenDrawWire.WIDTH * SunscreenDrawWire.HEIGHT / WORDS;
    private static final int TILE_WIDTH = 16;
    private static final int TILE_HEIGHT = WORDS / TILE_WIDTH;
    private static final int ATLAS_SIZE = 1024;
    static final int CONTROL = IMAGE + ATLAS_SIZE * ATLAS_SIZE / WORDS;
    private static final int MAX_UPDATES = 48;
    private static final int[] EMPTY_TILE = new int[WORDS];
    private static final AtomicInteger SESSIONS = new AtomicInteger(ThreadLocalRandom.current().nextInt(1, Integer.MAX_VALUE));

    private final MapIngress ingress;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Map<Integer, int[]> tiles = new HashMap<>();
    private final BitSet dirty = new BitSet();
    private final int[] stamps = new int[CONTROL];
    private final int[] control = new int[WORDS];
    private SunscreenFrame submitted;
    private SunscreenFrame encoded;
    private TextureAtlas atlas;
    private int buttonSerial;
    private int encodedButton;
    private int wheelEvents;
    private int wheelSlot;
    private int encodedWheel;
    private int encodedSlot;
    private long revision;
    private int session = nextSession();
    private int epoch;
    private int drawPages;
    private int[] words = new int[0];
    private long imageSum;

    ReScreenTransport(Player player) {
        ingress = new MapIngress(player);
    }

    private static int nextSession() {
        return SESSIONS.updateAndGet(previous -> previous == Integer.MAX_VALUE ? 1 : previous + 1);
    }

    void submit(SunscreenFrame frame, TextureAtlas assets) {
        submit(frame, assets, 0, 0, 0);
    }

    void submit(SunscreenFrame frame, TextureAtlas assets, int events, int slot, int buttonSerial) {
        if (closed.get()) return;
        if (atlas != null && atlas != assets) throw new IllegalStateException("Texture Atlas Changed During Presentation");
        atlas = assets;
        submitted = frame;
        this.buttonSerial = buttonSerial;
        wheelEvents = events;
        wheelSlot = slot;
    }

    void tick(int presentationTicks) {
        if (closed.get() || submitted == null) return;
        if (dirty.isEmpty() && ingress.drained()) prepare();
        int remaining = MAX_UPDATES;
        if (dirty.get(CONTROL)) {
            ingress.put(CONTROL, session, epoch, checksum(CONTROL, session, epoch, control), control);
            dirty.clear(CONTROL);
            remaining--;
        }
        for (int page = dirty.nextSetBit(0); page >= 0 && remaining-- > 0; page = dirty.nextSetBit(page + 1)) {
            int[] data = page >= IMAGE ? tiles.get(page - IMAGE) : Arrays.copyOfRange(words, page * WORDS, (page + 1) * WORDS);
            ingress.put(page, session, epoch, checksum(page, session, epoch, data), data);
            dirty.clear(page);
        }
        ingress.flush(presentationTicks);
    }

    private void prepare() {
        if (epoch == Integer.MAX_VALUE) {
            session = nextSession();
            epoch = 0;
            encoded = null;
            imageSum = 0;
            Arrays.fill(stamps, 0);
            dirty.set(0, drawPages);
            tiles.keySet().forEach(tile -> dirty.set(IMAGE + tile));
        }
        long latest = atlas.revision();
        if (latest != revision) {
            atlas.changesSince(revision, this::update);
            revision = latest;
        }
        boolean resized = false;
        if (encoded != submitted) {
            int[] updated = SunscreenDrawWire.encode(submitted, session, wheelEvents, wheelSlot, buttonSerial);
            encodedButton = buttonSerial;
            encodedWheel = wheelEvents;
            encodedSlot = wheelSlot;
            int count = (updated.length + WORDS - 1) / WORDS;
            for (int page = 0; page < count; page++) {
                int from = page * WORDS;
                if (page >= drawPages || !Arrays.equals(words, from, Math.min(from + WORDS, words.length),
                        updated, from, Math.min(from + WORDS, updated.length))) dirty.set(page);
            }
            for (int page = count; page < drawPages; page++) {
                ingress.remove(page);
                stamps[page] = 0;
            }
            resized = count != drawPages;
            words = updated;
            drawPages = count;
            encoded = submitted;
        } else if (wheelEvents != encodedWheel || wheelSlot != encodedSlot) {
            int at = SunscreenDrawWire.wheelAddress(words);
            if (at != 0) {
                words[at] = wheelEvents;
                words[at + 1] = wheelSlot;
                dirty.set(at / WORDS, (at + 1) / WORDS + 1);
            }
            encodedWheel = wheelEvents;
            encodedSlot = wheelSlot;
        }
        if (encodedButton != buttonSerial) {
            int at = SunscreenDrawWire.buttonAddress(words);
            if (at != 0) {
                words[at] = buttonSerial;
                dirty.set(at / WORDS);
            }
            encodedButton = buttonSerial;
        }
        if (dirty.isEmpty() && !resized) return;
        epoch++;
        for (int page = dirty.nextSetBit(0); page >= 0; page = dirty.nextSetBit(page + 1)) {
            if (page >= IMAGE) imageSum += (long) epoch - stamps[page];
            stamps[page] = epoch;
        }
        long drawSum = 0;
        for (int page = 0; page < drawPages; page++) drawSum += stamps[page];
        control[0] = drawPages;
        control[1] = (int) drawSum;
        control[2] = (int) (drawSum >>> 32);
        control[3] = (int) imageSum;
        control[4] = (int) (imageSum >>> 32);
        dirty.set(CONTROL);
    }

    private void update(TextureAtlas.Upload upload) {
        int x = upload.x(), y = upload.y(), w = upload.width(), h = upload.height();
        int[] pixels = upload.rgba();
        if (x < 0 || y < 0 || w < 1 || h < 1 || (long) x + w > ATLAS_SIZE || (long) y + h > ATLAS_SIZE || pixels.length != w * h) {
            throw new IllegalArgumentException("Invalid ReScreen Texture Bounds");
        }
        for (int row = 0; row < h; row++) {
            for (int column = 0; column < w;) {
                int px = x + column, py = y + row;
                int tile = (py / TILE_HEIGHT) * (ATLAS_SIZE / TILE_WIDTH) + px / TILE_WIDTH;
                int count = Math.min(w - column, TILE_WIDTH - px % TILE_WIDTH);
                int from = row * w + column, to = py % TILE_HEIGHT * TILE_WIDTH + px % TILE_WIDTH;
                int[] data = tiles.getOrDefault(tile, EMPTY_TILE);
                if (!Arrays.equals(pixels, from, from + count, data, to, to + count)) {
                    if (data == EMPTY_TILE) {
                        data = new int[WORDS];
                        tiles.put(tile, data);
                    }
                    System.arraycopy(pixels, from, data, to, count);
                    dirty.set(IMAGE + tile);
                }
                column += count;
            }
        }
    }

    private static int checksum(int page, int session, int epoch, int[] data) {
        int hash = (0x811c9dc5 ^ page) * 0x01000193;
        hash = (hash ^ session) * 0x01000193;
        hash = (hash ^ epoch) * 0x01000193;
        for (int word : data) hash = (hash ^ word) * 0x01000193;
        return hash;
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) ingress.close();
    }
}
