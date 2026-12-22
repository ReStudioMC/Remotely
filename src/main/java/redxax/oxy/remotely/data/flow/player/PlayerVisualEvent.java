package redxax.oxy.remotely.data.flow.player;

import com.google.gson.JsonObject;
import redxax.oxy.remotely.flow.data.FlowJson;
import redxax.oxy.remotely.data.player.management.PlayerContainerSnapshot;
import redxax.restudio.Remodel.minecraft.MinecraftPlayerAnimation;

import java.util.UUID;

public record PlayerVisualEvent(UUID playerId, long sequence, long timestamp, String action, boolean offHand,
                                boolean swing, boolean leftHanded, int durationTicks, MinecraftPlayerAnimation.Pose pose, String message, String component,
                                MinecraftPlayerAnimation.Look look, PlayerContainerSnapshot.Update container, long serverTick, long receivedNanos,
                                long motionEpoch, String useItem, int connectionGeneration, PlayerSceneUpdate scene, boolean sprinting, boolean flying, boolean onGround, Motion motion) {
    public record Motion(String view, long control, long input, double x, double y, double z, boolean blocked) {}

    public PlayerVisualEvent(UUID playerId, long sequence, long timestamp, String action, boolean offHand,
                             boolean swing, boolean leftHanded, int durationTicks, MinecraftPlayerAnimation.Pose pose) {
        this(playerId, sequence, timestamp, action, offHand, swing, leftHanded, durationTicks, pose, "", "", null, null, -1, System.nanoTime(), -1, "", -1, null, false, false, true, null);
    }

    public PlayerVisualEvent(UUID playerId, long sequence, long timestamp, String action, boolean offHand,
                             boolean swing, boolean leftHanded, int durationTicks, MinecraftPlayerAnimation.Pose pose, String message, String component,
                             MinecraftPlayerAnimation.Look look, PlayerContainerSnapshot.Update container) {
        this(playerId, sequence, timestamp, action, offHand, swing, leftHanded, durationTicks, pose, message, component, look, container, -1, System.nanoTime(), -1, "", -1, null, false, false, true, null);
    }

    private static MinecraftPlayerAnimation.Rowing rowing(JsonObject json) {
        if (!json.has("rowing") || !json.get("rowing").isJsonObject()) return null;
        JsonObject value = json.getAsJsonObject("rowing");
        return new MinecraftPlayerAnimation.Rowing((float) FlowJson.decimal(value, "left", 0), (float) FlowJson.decimal(value, "right", 0),
                FlowJson.bool(value, "leftMoving", false), FlowJson.bool(value, "rightMoving", false));
    }

    public static PlayerVisualEvent read(JsonObject json) {
        return read(json, System.nanoTime(), -1);
    }

    public static PlayerVisualEvent read(JsonObject json, long received, long batchTick) {
        return read(json, received, batchTick, -1);
    }

    public static PlayerVisualEvent read(JsonObject json, long received, long batchTick, int generation) {
        return read(json, received, batchTick, generation, Long.MIN_VALUE);
    }

    public boolean replaceable() {
        return "pose".equals(action) && !swing && container == null;
    }

    public static PlayerVisualEvent read(JsonObject json, long received, long batchTick, int generation, long sampledNanos) {
        UUID id = UUID.fromString(FlowJson.string(json, "playerId", ""));
        String action = FlowJson.string(json, "action", "");
        long serverTick = FlowJson.longValue(json, "serverTick", batchTick);
        long age = batchTick < 0 || serverTick < 0 ? 0 : Math.clamp(batchTick - serverTick, 0, 4);
        long sampled = sampledNanos == Long.MIN_VALUE ? received - age * 50_000_000L : sampledNanos;
        MinecraftPlayerAnimation.Pose pose = "pose".equals(action) ? new MinecraftPlayerAnimation.Pose(sampled,
                (float) FlowJson.decimal(json, "walkPosition", 0), (float) FlowJson.decimal(json, "walkSpeed", 0),
                (float) FlowJson.decimal(json, "speedValue", 1), FlowJson.bool(json, "crouching", false),
                FlowJson.bool(json, "swimming", false), FlowJson.bool(json, "fallFlying", false),
                FlowJson.bool(json, "usingItem", false), "off".equals(FlowJson.string(json, "useHand", "main")),
                FlowJson.string(json, "useAction", "ITEM"), FlowJson.integer(json, "useTicks", 0), FlowJson.integer(json, "chargeTicks", 25),
                FlowJson.integer(json, "useDurationTicks", FlowJson.integer(json, "chargeTicks", 32)), FlowJson.bool(json, "riding", false), FlowJson.bool(json, "sleeping", false),
                (float) FlowJson.decimal(json, "bedYaw", 0), FlowJson.bool(json, "bedYawPresent", false),
                new MinecraftPlayerAnimation.Condition(FlowJson.bool(json, "invisible", false), FlowJson.bool(json, "spectator", false),
                        FlowJson.bool(json, "dead", false), FlowJson.integer(json, "deathTicks", 0), FlowJson.integer(json, "hurtTicks", 0)), rowing(json)) : null;
        MinecraftPlayerAnimation.Look look = pose != null && FlowJson.bool(json, "hasLook", true) && json.has("yaw") && json.has("pitch") ? new MinecraftPlayerAnimation.Look(sampled,
                (float) FlowJson.decimal(json, "yaw", 0), (float) FlowJson.decimal(json, "pitch", 0), (float) FlowJson.decimal(json, "bodyYaw", FlowJson.decimal(json, "yaw", 0))) : null;
        return new PlayerVisualEvent(id, FlowJson.longValue(json, "sequence", 0), FlowJson.longValue(json, "timestamp", 0), action,
                "off".equals(FlowJson.string(json, "hand", "main")), FlowJson.bool(json, "swing", false), FlowJson.bool(json, "leftHanded", false),
                Math.clamp(FlowJson.integer(json, "durationTicks", 6), 1, 1200), pose, FlowJson.string(json, "message", ""), FlowJson.string(json, "component", ""), look, "containerOpen".equals(action) || "containerUpdate".equals(action)
                        ? PlayerContainerSnapshot.read(json, "containerUpdate".equals(action)) : null, serverTick, received,
                FlowJson.longValue(json, "motionEpoch", -1), FlowJson.string(json, "useItem", ""), generation, null,
                FlowJson.bool(json, "sprinting", false), FlowJson.bool(json, "flying", false), FlowJson.bool(json, "onGround", true), null);
    }
}
