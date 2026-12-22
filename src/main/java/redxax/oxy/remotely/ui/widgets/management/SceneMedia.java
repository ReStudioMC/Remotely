package redxax.oxy.remotely.ui.widgets.management;

import redxax.oxy.remotely.data.flow.player.PlayerSceneUpdate;
import redxax.restudio.Remodel.minecraft.MinecraftScene;
import restudio.rebase.minecraft.audio.MinecraftSceneAudio;
import restudio.rescreen.game.MinecraftGameAssets;
import restudio.resync.protocol.PlayerSceneView;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

final class SceneMedia implements AutoCloseable {
    private record Seen(String view, long tick) {}
    private final Map<Object, Seen> recent = new LinkedHashMap<>();
    private record Debris(int x, int y, int z, String material) {
        Debris {
            int properties = material.indexOf('[');
            if (properties >= 0) material = material.substring(0, properties);
        }
    }
    private final Map<Debris, Long> predicted = new LinkedHashMap<>();
    private final MinecraftSceneAudio audio;

    SceneMedia(Supplier<MinecraftGameAssets> assets) { audio = new MinecraftSceneAudio(assets); }

    void breakBlock(MinecraftScene scene, int x, int y, int z, String state, int originX, int originY, int originZ, long now) {
        predicted.put(new Debris(x, y, z, state), now);
        if (predicted.size() > 16) predicted.remove(predicted.keySet().iterator().next());
        scene.particles().emit("block", x - originX + .5f, y - originY + .5f, z - originZ + .5f,
                .28f, .28f, .28f, .12f, PlayerSceneView.MAX_PARTICLES, -1, state, now / 50_000_000d, 1);
    }

    private boolean echoed(PlayerSceneUpdate.Particle particle, long now) {
        if (predicted.isEmpty() || !"block".equals(particle.type()) || particle.count() != PlayerSceneView.MAX_PARTICLES || particle.material() == null) return false;
        int x = (int) Math.floor(particle.x()), y = (int) Math.floor(particle.y()), z = (int) Math.floor(particle.z());
        if (particle.x() != x + .5 || particle.y() != y + .5 || particle.z() != z + .5) return false;
        Long start = predicted.remove(new Debris(x, y, z, particle.material()));
        return start != null && now >= start && now - start <= 750_000_000L;
    }

    void emit(MinecraftScene scene, PlayerSceneUpdate update, int originX, int originY, int originZ, long displayTime,
              boolean particles, boolean sounds, double x, double y, double z, Integer slice) {
        if (particles) for (var particle : update.particles()) {
            if (slice != null && particle.y() > slice + 1 || duplicate(update, particle) || echoed(particle, displayTime)) continue;
            scene.particles().emit(particle.type(), (float) (particle.x() - originX), (float) (particle.y() - originY), (float) (particle.z() - originZ),
                    particle.dx(), particle.dy(), particle.dz(), particle.speed(), particle.count(), particle.color(), particle.material(), displayTime / 50_000_000d, particle.scale());
        }
        if (!sounds || update.sounds().isEmpty()) return;
        double yaw = Math.toRadians(scene.camera().yaw());
        for (var sound : update.sounds()) {
            if (slice != null && sound.y() > slice + 1 || duplicate(update, sound)) continue;
            double dx = sound.x() - x, dy = sound.y() - y, dz = sound.z() - z;
            double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
            float gain = (float) (Math.min(1, sound.volume()) * (1 - distance / (16 * Math.max(1, sound.volume()))));
            if (gain <= 0) continue;
            float pan = (float) ((Math.cos(yaw) * dx + Math.sin(yaw) * dz) / Math.max(2, distance));
            audio.play(sound.event(), gain, sound.pitch(), pan);
        }
    }

    private boolean duplicate(PlayerSceneUpdate update, Object effect) {
        Seen old = recent.get(effect);
        if (old != null && !old.view.equals(update.viewId()) && Math.abs(old.tick - update.tick()) <= 1) return true;
        recent.put(effect, new Seen(update.viewId(), update.tick()));
        if (recent.size() > 256) recent.remove(recent.keySet().iterator().next());
        return false;
    }

    void stop() {
        recent.clear();
        predicted.clear();
        audio.stop();
    }

    @Override public void close() {
        recent.clear();
        predicted.clear();
        audio.close();
    }
}
