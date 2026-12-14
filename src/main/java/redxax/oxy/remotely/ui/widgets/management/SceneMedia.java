package redxax.oxy.remotely.ui.widgets.management;

import redxax.oxy.remotely.data.flow.player.PlayerSceneUpdate;
import redxax.restudio.Remodel.minecraft.MinecraftScene;
import restudio.rebase.minecraft.audio.MinecraftSceneAudio;
import restudio.rescreen.game.MinecraftGameAssets;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

final class SceneMedia implements AutoCloseable {
    private record Seen(String view, long tick) {}
    private final Map<Object, Seen> recent = new LinkedHashMap<>();
    private final MinecraftSceneAudio audio;

    SceneMedia(Supplier<MinecraftGameAssets> assets) { audio = new MinecraftSceneAudio(assets); }

    void emit(MinecraftScene scene, PlayerSceneUpdate update, int originX, int originY, int originZ, long displayTime,
              boolean particles, boolean sounds, double x, double y, double z, Integer slice) {
        if (particles) for (var particle : update.particles()) {
            if (slice != null && particle.y() > slice + 1 || duplicate(update, particle)) continue;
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
        audio.stop();
    }

    @Override public void close() {
        recent.clear();
        audio.close();
    }
}
