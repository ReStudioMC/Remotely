package redxax.oxy.remotely.ui.widgets.management;

import com.google.gson.JsonObject;
import redxax.oxy.remotely.data.flow.player.PlayerSceneUpdate;
import redxax.oxy.remotely.data.flow.player.PlayerTrackingJson;
import redxax.oxy.remotely.data.flow.player.PlayerVisualEvent;
import redxax.oxy.remotely.data.player.management.PlayerContainerSnapshot;
import redxax.oxy.remotely.data.player.management.PlayerDataContribution;
import redxax.oxy.remotely.data.player.management.ReSyncPlayerDataAdapter;
import redxax.oxy.remotely.flow.data.FlowJson;
import restudio.rebase.minecraft.player.PlayerData;
import restudio.resync.protocol.PlayerRecording;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import static restudio.resync.protocol.PlayerRecording.PAGE_TICKS;

final class PlayerReplayPage {
    private final Step[] steps = new Step[PAGE_TICKS];
    private PlayerDataContribution lastData;
    private boolean visibility;

    boolean visibility() { return visibility; }

    record Step(PlayerData data, PlayerVisualEvent pose, PlayerVisualEvent scene, PlayerVisualEvent container, PlayerVisualEvent swing,
                PlayerVisualEvent update, List<PlayerVisualEvent> events, PlayerReplaySurface.State surface, boolean dataChanged) {}

    Step at(int tick) { return steps[tick % PAGE_TICKS]; }

    static PlayerReplayPage read(UUID player, PlayerReplay.Recording recording, int index, String encoded) {
        return read(player, recording, index, encoded, null, PlayerReplaySurface.State.EMPTY);
    }

    static PlayerReplayPage read(UUID player, PlayerReplay.Recording recording, int index, String encoded, PlayerReplayPage previous,
                                 PlayerReplaySurface.State baseline) {
        return read(player, recording, index, PlayerRecording.decode(encoded), previous, baseline);
    }

    static PlayerReplayPage read(UUID player, PlayerReplay.Recording recording, int index, List<PlayerRecording.Frame> frames,
                                 PlayerReplayPage previous, PlayerReplaySurface.State baseline) {
        PlayerReplayPage page = new PlayerReplayPage();
        var stream = new PlayerSceneUpdate.Stream(player, "1", -1);
        int start = index * PAGE_TICKS, end = Math.min(start + PAGE_TICKS, recording.durationTicks());
        int cursor = 0;
        Step prior = previous == null ? null : previous.at(start - 1);
        PlayerReplaySurface.State surface = prior == null ? baseline : prior.surface();
        PlayerDataContribution data = null;
        PlayerVisualEvent pose = null, scene = null, swing = null;
        PlayerVisualEvent container = prior == null ? null : prior.container();
        List<PlayerVisualEvent> events = new ArrayList<>();
        List<PlayerRecording.Frame> changes = new ArrayList<>();
        for (int tick = start; tick < end; tick++) {
            PlayerDataContribution beforeData = tick == start && previous != null ? previous.lastData : data;
            long time = PlayerReplay.time(tick);
            PlayerVisualEvent update = null;
            while (cursor < frames.size() && frames.get(cursor).tick() == tick) {
                PlayerRecording.Frame frame = frames.get(cursor++);
                JsonObject event = frame.event();
                switch (FlowJson.string(event, "type", "")) {
                    case "terrain" -> changes.add(frame);
                    case "playerData" -> {
                        if (data == null) data = beforeData;
                        JsonObject fields = FlowJson.object(event, "data");
                        if (data != null && data.inventoryRevision() >= 0 && data.inventoryRevision() == FlowJson.longValue(fields, "inventoryRevision", -1)) {
                            fields = fields.deepCopy();
                            fields.remove("inventory");
                            fields.remove("armor");
                            fields.remove("offhand");
                        }
                        data = ReSyncPlayerDataAdapter.adapt(PlayerTrackingJson.readData(fields), null, recording.startedAt() + tick * 50L, -1, data, recording.id());
                        if (data == null) throw new IllegalArgumentException("Invalid Recorded Inventory");
                    }
                    case "player_visual" -> {
                        PlayerVisualEvent visual = PlayerVisualEvent.read(event, time, tick, -1, time);
                        if (!player.equals(visual.playerId())) throw new IllegalArgumentException("Incorrect Recorded Player");
                        if (visual.pose() != null) {
                            if (pose != null && pose.motionEpoch() != visual.motionEpoch()) swing = null;
                            pose = visual;
                        } else {
                            if (visual.container() != null) {
                                var before = container == null ? null : container.container().snapshot();
                                var after = visual.container().apply(before);
                                if (after == null) throw new IllegalArgumentException("Missing Recorded Container");
                                container = restore(visual, null, new PlayerContainerSnapshot.Update(after, false));
                                if (tick == start && after.equals(before)) continue;
                            } else if ("containerClose".equals(visual.action())) {
                                if (tick == start && prior != null && prior.container() == null && container == null) continue;
                                container = null;
                            }
                            if (visual.swing()) swing = visual;
                            else if ("breakStop".equals(visual.action())) swing = null;
                            events.add(visual);
                        }
                    }
                    case "player_scene" -> {
                        if (tick == start) page.visibility = FlowJson.integer(event, "terrainVisibility", 0) == 1;
                        if (FlowJson.bool(event, "resetTerrain", false)) {
                            surface = PlayerReplaySurface.State.EMPTY;
                            changes.clear();
                            swing = null;
                        }
                        update = stream.read(event, -1, tick, time);
                        scene = snapshot(update, scene);
                    }
                    default -> throw new IllegalArgumentException("Unsupported Recording Event");
                }
            }
            if (data == null || pose == null || scene == null) throw new IllegalArgumentException("Missing Recording Checkpoint");
            if (swing != null && time - swing.receivedNanos() >= swing.durationTicks() * PlayerReplay.TICK) swing = null;
            if (tick == start && prior != null && !page.visibility) surface = surface.checkpoint(scene.scene().x(), scene.scene().z());
            surface = surface.apply(recording.id(), scene.scene().world(), changes);
            if (tick == start && prior != null) update = delta(scene, prior.scene());
            boolean changed = data != beforeData && (beforeData == null || !sameDisplay(data.data(), beforeData.data()));
            page.steps[tick - start] = new Step(data.data(), pose, scene, container, swing, update, List.copyOf(events), surface, changed);
            events.clear();
            changes.clear();
        }
        if (cursor != frames.size()) throw new IllegalArgumentException("Invalid Recording Times");
        page.lastData = data;
        return page;
    }

    private static boolean sameDisplay(PlayerData a, PlayerData b) {
        return a.selectedSlot() == b.selectedSlot() && a.health() == b.health() && a.absorption() == b.absorption() && a.food() == b.food()
                && a.experienceLevel() == b.experienceLevel() && a.experienceProgress() == b.experienceProgress() && Objects.equals(a.gameMode(), b.gameMode())
                && a.inventory().equals(b.inventory()) && a.armor().equals(b.armor()) && a.offhand().equals(b.offhand())
                && a.effects().equals(b.effects()) && a.attributes().equals(b.attributes());
    }

    private static PlayerVisualEvent delta(PlayerVisualEvent current, PlayerVisualEvent previous) {
        PlayerSceneUpdate state = current.scene(), last = previous.scene();
        if (current.motionEpoch() != previous.motionEpoch() || !state.world().equals(last.world())) return current;
        boolean blocks = state.blocks().equals(last.blocks()) || state.blocks().size() == last.blocks().size()
                && new HashSet<>(last.blocks()).containsAll(state.blocks());
        boolean actors = state.actors().equals(last.actors());
        if (!blocks && !actors) return current;
        return scene(current, blocks ? null : state.blocks(), actors ? null : state.actors());
    }

    private static PlayerVisualEvent snapshot(PlayerVisualEvent update, PlayerVisualEvent previous) {
        PlayerSceneUpdate state = update.scene();
        if (state.blocks() != null && state.actors() != null) return update;
        if (previous == null || update.motionEpoch() != previous.motionEpoch()) throw new IllegalArgumentException("Missing Recorded Scene");
        PlayerSceneUpdate last = previous.scene();
        return scene(update, state.blocks() == null ? last.blocks() : state.blocks(), state.actors() == null ? last.actors() : state.actors());
    }

    private static PlayerVisualEvent scene(PlayerVisualEvent update, List<PlayerSceneUpdate.Block> blocks, List<PlayerSceneUpdate.Actor> actors) {
        PlayerSceneUpdate state = update.scene();
        PlayerSceneUpdate scene = new PlayerSceneUpdate(state.viewId(), state.world(), state.tick(), state.cloudTime(), state.skyTime(),
                state.moonPhase(), state.advancing(), state.x(), state.y(), state.z(), state.clearance(), state.eyeHeight(), state.eyeFluid(),
                state.enclosed(), state.target(), blocks, actors, state.damage(), state.particles(), state.sounds(), state.sections());
        return restore(update, scene, null);
    }

    private static PlayerVisualEvent restore(PlayerVisualEvent event, PlayerSceneUpdate scene, PlayerContainerSnapshot.Update container) {
        return new PlayerVisualEvent(event.playerId(), event.sequence(), event.timestamp(), container == null ? "scene" : "containerOpen",
                event.offHand(), false, event.leftHanded(), event.durationTicks(), null, "", "", null, container, event.serverTick(),
                event.receivedNanos(), event.motionEpoch(), event.useItem(), -1, scene, event.sprinting(), event.flying(), event.onGround(), null);
    }
}
