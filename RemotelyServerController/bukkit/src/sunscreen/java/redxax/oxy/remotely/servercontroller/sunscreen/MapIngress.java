package redxax.oxy.remotely.servercontroller.sunscreen;

import me.combimagnetron.passport.internal.entity.Entity.EntityId;
import me.combimagnetron.shaded.packetevents.api.PacketEvents;
import me.combimagnetron.shaded.packetevents.api.netty.channel.ChannelHelper;
import me.combimagnetron.shaded.packetevents.api.protocol.component.ComponentTypes;
import me.combimagnetron.shaded.packetevents.api.protocol.entity.data.EntityData;
import me.combimagnetron.shaded.packetevents.api.protocol.entity.data.EntityDataTypes;
import me.combimagnetron.shaded.packetevents.api.protocol.entity.type.EntityTypes;
import me.combimagnetron.shaded.packetevents.api.protocol.item.ItemStack;
import me.combimagnetron.shaded.packetevents.api.protocol.item.type.ItemTypes;
import me.combimagnetron.shaded.packetevents.api.protocol.player.User;
import me.combimagnetron.shaded.packetevents.api.util.Vector3d;
import me.combimagnetron.shaded.packetevents.api.wrapper.PacketWrapper;
import me.combimagnetron.shaded.packetevents.api.wrapper.play.server.WrapperPlayServerBundle;
import me.combimagnetron.shaded.packetevents.api.wrapper.play.server.WrapperPlayServerDestroyEntities;
import me.combimagnetron.shaded.packetevents.api.wrapper.play.server.WrapperPlayServerEntityMetadata;
import me.combimagnetron.shaded.packetevents.api.wrapper.play.server.WrapperPlayServerMapData;
import me.combimagnetron.shaded.packetevents.api.wrapper.play.server.WrapperPlayServerSpawnEntity;
import org.bukkit.Location;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

final class MapIngress implements AutoCloseable {
    private static final int SIZE = 128;
    private static final int LAST = 8704;
    private static final int MANIFEST = LAST / 16;
    private static final int MAPS_PER_TICK = 8;
    private static final int LANES = 12;
    private static final int[] COLORS = {
            135, 160, 236, 243, 219, 217, 245, 84, 147, 221, 222, 206, 238, 35, 183, 119,
            153, 165, 232, 163, 112, 175, 73, 176, 208, 199, 92, 186, 172, 174, 228, 235,
            213, 181, 247, 134, 231, 108, 210, 169, 202, 161, 151, 170, 246, 171, 233, 182,
            230, 56, 242, 196, 226, 234, 158, 184, 212, 194, 218, 116, 239, 189, 241, 244
    };
    private final User user;
    private final Vector3d anchor;
    private final int facing;
    private final int mapBase;
    private final Map<Integer, Sheet> sheets = new HashMap<>();
    private final Relay[] relays = new Relay[LANES];
    private final BitSet resident = new BitSet();
    private final BitSet changed = new BitSet();
    private final BitSet dirty = new BitSet();
    private final AtomicBoolean closed = new AtomicBoolean();
    private int cursor;
    private long turn;
    private int queuedSession;
    private int queuedEpoch;
    private boolean awaitingManifest;
    private boolean manifestReady;
    private boolean changedDwell;
    private int hold;

    MapIngress(Player player) {
        for (int lane = 0; lane < LANES; lane++) relays[lane] = new Relay();
        user = PacketEvents.getAPI().getPlayerManager().getUser(player);
        Location eye = player.getLocation().add(0, 1.62, 0);
        anchor = new Vector3d(eye.getBlockX(), eye.getBlockY(), eye.getBlockZ());
        facing = eye.getX() - eye.getBlockX() < 0.5 ? 5 : 4;
        mapBase = 0x80000000 | ((player.getUniqueId().hashCode() ^ 0x52654d70) & 0x7ffffc00);
    }

    private static int group(int address) {
        if (address < 512 || address == LAST) return address / 16;
        int tile = address - 512;
        return 32 + tile / 256 * 16 + tile % 64 / 4;
    }

    private static int index(int address) {
        if (address < 512 || address == LAST) return address % 16;
        int tile = address - 512;
        return tile / 64 % 4 * 4 + tile % 4;
    }

    synchronized void put(int address, int session, int epoch, int checksum, int[] words) {
        if (closed.get()) return;
        if (address < 0 || address > LAST || words.length != 128) throw new IllegalArgumentException("Invalid presentation map page");
        if (session != queuedSession || epoch != queuedEpoch) {
            queuedSession = session;
            queuedEpoch = epoch;
            awaitingManifest = true;
            manifestReady = false;
        }
        int group = group(address);
        int index = index(address);
        int local = address == LAST ? 0 : address < 512 ? address : address - 512;
        Sheet sheet = sheets.computeIfAbsent(group, id -> new Sheet(id, mapBase + id));
        sheet.pages.set(index);
        int[] header = {0x5bc7 | local << 16, session, epoch, checksum};
        int digit = 0;
        long bits = 0;
        int count = 0;
        for (int i = 0; i < header.length + words.length; i++) {
            int value = i < header.length ? header[i] : words[i - header.length];
            bits |= Integer.toUnsignedLong(value) << count;
            count += 32;
            while (count >= 6) {
                int row = digit / SIZE;
                sheet.set(digit % SIZE, index * 8 + row + row / 3, (byte) COLORS[(int) bits & 63]);
                digit++;
                bits >>>= 6;
                count -= 6;
            }
        }
        if (sheet.bottom >= 0) dirty.set(group);
    }

    synchronized void remove(int address) {
        if (closed.get()) return;
        int group = group(address);
        int index = index(address);
        Sheet sheet = sheets.get(group);
        if (sheet == null || !sheet.pages.get(index)) return;
        sheet.pages.clear(index);
        int y = index * 8;
        for (int row = 0; row < 6; row++) {
            int length = row == 5 ? 64 : SIZE;
            for (int x = 0; x < length; x++) sheet.set(x, y + row + row / 3, (byte) 0);
        }
        dirty.set(group);
    }

    private static int lane(int group) {
        if (group == MANIFEST) return 0;
        if (group < 32) return 1 + group % 6;
        int tile = group - 32;
        return 7 + (tile / 16 + 3 * (tile % 16)) % 5;
    }

    private static int next(BitSet values, int cursor, int lane) {
        for (int group = values.nextSetBit(cursor); group >= 0; group = values.nextSetBit(group + 1)) {
            if (lane(group) == lane) return group;
        }
        for (int group = values.nextSetBit(0); group >= 0 && group < cursor; group = values.nextSetBit(group + 1)) {
            if (lane(group) == lane) return group;
        }
        return -1;
    }

    private void present(List<PacketWrapper<?>> packets, int presentationTicks) {
        if (awaitingManifest && !manifestReady) return;
        if (hold > 0) {
            hold--;
            return;
        }
        int outstanding = changed.cardinality();
        changedDwell = false;
        for (int lane = 0; lane < LANES; lane++) {
            Relay relay = relays[lane];
            int group = -1;
            if (awaitingManifest && lane == 0) group = MANIFEST;
            if (group < 0 && (turn & 3) != 3) group = next(changed, relay.changedCursor, lane);
            int nextResident = next(resident, relay.residentCursor, lane);
            if (group < 0) group = nextResident;
            if (group == nextResident) relay.residentCursor = group + 1;
            if (group >= 0 && changed.get(group)) {
                changed.clear(group);
                changedDwell = true;
                relay.changedCursor = group + 1;
            }
            if (group == relay.displayed) continue;
            if (group < 0) {
                packets.add(new WrapperPlayServerDestroyEntities(relay.entity));
            } else {
                ItemStack item = sheets.get(group).item;
                if (relay.displayed < 0) {
                    packets.add(new WrapperPlayServerSpawnEntity(relay.entity, Optional.of(relay.uuid), EntityTypes.GLOW_ITEM_FRAME,
                            anchor, 0, 0, 0, facing, Optional.empty()));
                    packets.add(new WrapperPlayServerEntityMetadata(relay.entity, List.of(
                            new EntityData<>(0, EntityDataTypes.BYTE, (byte) 0x20),
                            new EntityData<>(9, EntityDataTypes.ITEMSTACK, item))));
                } else {
                    packets.add(new WrapperPlayServerEntityMetadata(relay.entity, List.of(new EntityData<>(9, EntityDataTypes.ITEMSTACK, item))));
                }
            }
            relay.displayed = group;
        }
        awaitingManifest = false;
        hold = (turn++ / 7) % 3 == 2 ? 2 : 1;
        if (outstanding >= LANES) hold += 2;
        hold = Math.max(hold, presentationTicks - 1);
    }

    synchronized boolean drained() {
        return !awaitingManifest && dirty.isEmpty() && changed.isEmpty() && (!changedDwell || hold == 0);
    }

    synchronized void flush(int presentationTicks) {
        if (closed.get()) return;
        List<PacketWrapper<?>> packets = new ArrayList<>();
        int count = 0;
        while (!dirty.isEmpty() && count++ < MAPS_PER_TICK) {
            int group = dirty.get(MANIFEST) ? MANIFEST : dirty.nextSetBit(cursor);
            if (group < 0) group = dirty.nextSetBit(0);
            dirty.clear(group);
            if (group != MANIFEST) cursor = group + 1;
            Sheet sheet = sheets.get(group);
            if (sheet.pages.isEmpty()) {
                sheets.remove(group);
                resident.clear(group);
                changed.clear(group);
                continue;
            }
            sheet.patch(mapBase + group, packets);
            resident.set(group);
            changed.set(group);
            if (group == MANIFEST) manifestReady = true;
        }
        present(packets, presentationTicks);
        if (packets.isEmpty()) return;
        var channel = user.getChannel();
        ChannelHelper.runInEventLoop(channel, () -> {
            if (closed.get() || !ChannelHelper.isOpen(channel)) return;
            user.sendPacketSilently(new WrapperPlayServerBundle());
            try {
                for (PacketWrapper<?> packet : packets) {
                    user.sendPacketSilently(packet);
                    if (packet instanceof WrapperPlayServerSpawnEntity spawn) {
                        for (Relay relay : relays) if (relay.entity == spawn.getEntityId()) relay.sent = true;
                    } else if (packet instanceof WrapperPlayServerDestroyEntities destroy) {
                        for (int entity : destroy.getEntityIds()) for (Relay relay : relays) if (relay.entity == entity) relay.sent = false;
                    }
                }
            } finally {
                user.sendPacketSilently(new WrapperPlayServerBundle());
            }
        });
    }

    @Override public synchronized void close() {
        if (!closed.compareAndSet(false, true)) return;
        sheets.clear();
        dirty.clear();
        var channel = user.getChannel();
        ChannelHelper.runInEventLoop(channel, () -> {
            if (!ChannelHelper.isOpen(channel)) return;
            for (Relay relay : relays) {
                if (relay.sent) user.sendPacketSilently(new WrapperPlayServerDestroyEntities(relay.entity));
                relay.sent = false;
            }
        });
    }

    private static final class Relay {
        final int entity = EntityId.next().intValue();
        final UUID uuid = UUID.randomUUID();
        int displayed = -1;
        int changedCursor;
        int residentCursor;
        boolean sent;
    }

    private static final class Sheet {
        final ItemStack item;
        final byte[] pixels = new byte[SIZE * SIZE];
        final BitSet pages = new BitSet(16);
        int left = 0, right = SIZE - 1, top = 0, bottom = SIZE - 1;

        Sheet(int group, int map) {
            item = ItemStack.builder().type(ItemTypes.FILLED_MAP).component(ComponentTypes.MAP_ID, map).build();
            int[] marker = {9, 40, 17, 50, group & 63, group >> 6, (group & 63) ^ 63, (group >> 6) ^ 63};
            for (int i = 0; i < marker.length; i++) pixels[6 * SIZE + 120 + i] = (byte) COLORS[marker[i]];
        }

        void set(int x, int y, byte color) {
            int index = y * SIZE + x;
            if (pixels[index] == color) return;
            pixels[index] = color;
            left = Math.min(left, x);
            right = Math.max(right, x);
            top = Math.min(top, y);
            bottom = Math.max(bottom, y);
        }

        void patch(int map, List<PacketWrapper<?>> packets) {
            if (bottom < 0) return;
            int width = right - left + 1, height = bottom - top + 1;
            byte[] data = new byte[width * height];
            for (int y = 0; y < height; y++) System.arraycopy(pixels, (top + y) * SIZE + left, data, y * width, width);
            packets.add(new WrapperPlayServerMapData(map, (byte) 0, false, true, List.of(), width, height, left, top, data));
            left = top = SIZE;
            right = bottom = -1;
        }
    }
}
