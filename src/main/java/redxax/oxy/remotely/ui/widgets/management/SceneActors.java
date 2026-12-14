package redxax.oxy.remotely.ui.widgets.management;

import redxax.oxy.remotely.data.flow.player.PlayerSceneUpdate;
import redxax.oxy.remotely.data.flow.player.PlayerSceneUpdate.Actor;
import redxax.restudio.Remodel.math.Matrix4f;
import redxax.restudio.Remodel.minecraft.MinecraftPlayerAnimation;
import redxax.restudio.Remodel.minecraft.MinecraftRenderEntity;
import redxax.restudio.Remodel.minecraft.MinecraftScene;
import restudio.rescreen.game.PlayerSkins;
import restudio.rescreen.util.Identifier;
import restudio.resync.protocol.PlayerSceneView;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

final class SceneActors {
    static final long CONTROL_TICK = 50_000_000L;
    private final UUID playerId;
    private final MinecraftScene scene;
    private int originX, originY, originZ;
    private boolean bodiesDirty;
    private boolean primed;
    private long cadence = 2 * CONTROL_TICK;
    private final List<Neighbor> departing = new ArrayList<>();
    private Map<UUID, Neighbor> neighbors = Map.of();

    SceneActors(UUID playerId, MinecraftScene scene) {
        this.playerId = playerId;
        this.scene = scene;
    }

    void cadence(long nanos) { cadence = nanos; }

    void origin(int x, int y, int z) {
        originX = x;
        originY = y;
        originZ = z;
    }

    void clear() {
        departing.forEach(Neighbor::close);
        departing.clear();
        neighbors.values().forEach(Neighbor::close);
        neighbors = Map.of();
        bodiesDirty = true;
    }

    Iterable<Neighbor> active() { return neighbors.values(); }

    boolean primed() { return primed; }

    void preview(List<Actor> actors, long time) {
        if (actors == null) return;
        for (Actor actor : actors) {
            Neighbor neighbor = neighbors.get(actor.id());
            if (neighbor != null && neighbor.matches(actor)) {
                neighbor.position.preview(actor.x() - originX, actor.y() - originY, actor.z() - originZ, actor, time);
            }
        }
    }

    void update(List<Actor> actors, List<PlayerSceneUpdate.Damage> hits, long displayTime) {
        for (PlayerSceneUpdate.Damage damage : hits) {
            Neighbor neighbor = neighbors.get(damage.id());
            if (neighbor == null) continue;
            neighbor.hit = displayTime;
            if (damage.lethal()) neighbor.death = displayTime;
        }
        if (actors != null) updateNeighbors(actors, displayTime);
    }

    private void updateNeighbors(List<Actor> actors, long displayTime) {
        if (actors.size() == neighbors.size()) {
            int index = 0;
            for (Neighbor neighbor : neighbors.values()) {
                Actor actor = actors.get(index);
                if (!neighbor.source.id().equals(actor.id()) || !neighbor.matches(actor)) break;
                index++;
            }
            if (index == actors.size()) {
                for (Actor actor : actors) neighbors.get(actor.id()).move(actor, displayTime);
                return;
            }
        }
        Map<UUID, Neighbor> next = new LinkedHashMap<>();
        for (Actor actor : actors) {
            if (actor.id().equals(playerId) || next.containsKey(actor.id())) continue;
            Neighbor neighbor = neighbors.get(actor.id());
            if (neighbor == null || !neighbor.matches(actor)) neighbor = new Neighbor(actor, displayTime);
            neighbor.move(actor, displayTime);
            next.put(actor.id(), neighbor);
        }
        neighbors.forEach((id, previous) -> {
            if (next.get(id) == previous) return;
            if (previous.death == 0 && !previous.object || next.containsKey(id)) previous.close();
            else {
                if (departing.size() == PlayerSceneView.MAX_ACTORS) departing.removeFirst().close();
                previous.until = previous.death != 0 ? previous.death + 1_000_000_000L : displayTime;
                departing.add(previous);
            }
        });
        bodiesDirty = true;
        neighbors = next;
    }

    boolean advance(long now, float seconds, boolean particles) {
        primed = false;
        for (Neighbor neighbor : neighbors.values()) bodiesDirty |= neighbor.prepare(now, seconds);
        for (int i = departing.size() - 1; i >= 0; i--) {
            Neighbor neighbor = departing.get(i);
            boolean returned = neighbors.containsKey(neighbor.source.id());
            if (returned || now >= neighbor.until) {
                if (particles && !returned && neighbor.death != 0) neighbor.poof(now);
                departing.remove(i).close();
                bodiesDirty = true;
            } else bodiesDirty |= neighbor.prepare(now, seconds);
        }
        boolean dirty = bodiesDirty;
        bodiesDirty = false;
        return dirty;
    }

    List<MinecraftScene.Node> bodies(MinecraftScene.Node subject) {
        if (neighbors.isEmpty() && departing.isEmpty()) return subject == null ? List.of() : List.of(subject);
        List<MinecraftScene.Node> bodies = new ArrayList<>(neighbors.size() + departing.size() + 1);
        if (subject != null) bodies.add(subject);
        for (Neighbor neighbor : neighbors.values()) if (neighbor.node != null) bodies.add(neighbor.node);
        for (Neighbor neighbor : departing) if (neighbor.node != null) bodies.add(neighbor.node);
        return bodies;
    }

    static float wrap(float angle) {
        return angle - 360 * (float) Math.floor((angle + 180) / 360);
    }

    static final class Position {
        private record Sample(float x, float y, float z, float yaw, float headYaw, float pitch, long start, long time) {}
        private final ArrayDeque<Sample> samples = new ArrayDeque<>();
        private Sample previous;
        private float velocityX, velocityZ;
        private boolean steady, projected;
        private long observed, presented;
        float x, y, z, yaw, headYaw, pitch;

        void preview(double x, double y, double z, Actor actor, long time) {
            Sample last = samples.isEmpty() ? previous : samples.getLast();
            if (last == null || time <= last.time || Math.abs(x - last.x) + Math.abs(y - last.y) + Math.abs(z - last.z) > 5) return;
            move(x, y, z, actor, time, false);
        }

        void move(double x, double y, double z, Actor actor, long time, boolean reset) {
            Sample last = samples.isEmpty() ? previous : samples.getLast();
            float yaw = actor == null ? 0 : actor.yaw(), head = actor == null ? 0 : actor.headYaw(), pitch = actor == null ? 0 : actor.pitch();
            if (!reset && last != null) {
                if (time < observed) return;
                if (!projected && last.x == (float) x && last.y == (float) y && last.z == (float) z && last.yaw == yaw && last.headYaw == head && last.pitch == pitch) {
                    observed = time;
                    return;
                }
            }
            long start = last != null && time == last.time ? last.start : observed;
            if (!reset && samples.isEmpty() && start < presented && time > presented && (projected || time - start <= 2 * CONTROL_TICK + CONTROL_TICK / 2)) {
                if (projected) previous = new Sample(this.x, this.y, this.z, 0, 0, 0, presented, presented);
                start = presented;
            }
            projected = false;
            Sample next = new Sample((float) x, (float) y, (float) z, yaw, head, pitch, start, time);
            observed = time;
            if (reset || last == null || Math.abs(next.x - last.x) + Math.abs(next.y - last.y) + Math.abs(next.z - last.z) > (actor != null && actor.tag().containsKey("age") ? 16 : 5)) {
                samples.clear();
                presented = time;
                previous = next;
                steady = false;
                velocityX = velocityZ = 0;
            } else {
                if (time == last.time && !samples.isEmpty()) samples.removeLast();
                if (samples.size() == 5) previous = samples.removeFirst();
                samples.addLast(next);
            }
        }

        void takeControl(long now) {
            steady = projected = false;
            velocityX = velocityZ = 0;
            observed = now;
            if (samples.isEmpty()) return;
            Sample latest = samples.getLast();
            samples.clear();
            previous = new Sample(x, y, z, 0, 0, 0, now, now);
            observed = now + CONTROL_TICK;
            samples.add(new Sample(latest.x, latest.y, latest.z, 0, 0, 0, now, observed));
        }

        boolean advance(long now) { return advance(now, 2 * CONTROL_TICK, false); }

        private void velocity(Sample next, long cadence) {
            long span = next.time - previous.time;
            if (span < cadence / 2 || span > cadence * 5 / 2 || next.start > previous.time || next.y != previous.y) {
                steady = false;
                velocityX = velocityZ = 0;
                return;
            }
            float scale = (float) CONTROL_TICK / span;
            float dx = (next.x - previous.x) * scale, dz = (next.z - previous.z) * scale;
            float speed = dx * dx + dz * dz;
            steady = speed > .001f && speed < 1 && Math.abs(velocityX - dx) + Math.abs(velocityZ - dz) < .025f;
            velocityX = dx;
            velocityZ = dz;
        }

        boolean advance(long now, long cadence, boolean live) {
            presented = now;
            while (!samples.isEmpty() && samples.getFirst().time <= now) {
                Sample sample = samples.removeFirst();
                if (live) velocity(sample, cadence);
                previous = sample;
            }
            Sample next = samples.peekFirst();
            float nx = previous.x, ny = previous.y, nz = previous.z, angle = previous.yaw;
            headYaw = previous.headYaw;
            pitch = previous.pitch;
            if (next != null) {
                long span = next.time - next.start;
                if (span > 2 * cadence + CONTROL_TICK / 2) span = cadence;
                float t = span <= 0 ? 1 : Math.clamp(1f - (float) (next.time - now) / span, 0, 1);
                nx += (next.x - nx) * t;
                ny += (next.y - ny) * t;
                nz += (next.z - nz) * t;
                angle += wrap(next.yaw - angle) * t;
                headYaw += wrap(next.headYaw - headYaw) * t;
                pitch += (next.pitch - pitch) * t;
            } else if (live && steady && observed == previous.time && now > observed) {
                float lead = Math.min(.5f, (float) (now - observed) / CONTROL_TICK);
                nx += velocityX * lead;
                nz += velocityZ * lead;
                projected = true;
            }
            if (x == nx && y == ny && z == nz && yaw == angle) return false;
            x = nx;
            y = ny;
            z = nz;
            yaw = angle;
            return true;
        }
    }

    final class Neighbor {
        Actor source;
        final boolean object;
        private final long appeared;
        private final String id;
        private final int initialAge;
        long hit, death, until, landed;
        final Position position = new Position();
        private final MinecraftPlayerAnimation.View view = new MinecraftPlayerAnimation.View();
        private final MinecraftPlayerAnimation animation = new MinecraftPlayerAnimation(0, 6, false, false, null, null, view);
        private float walk;
        private float speed;
        private final PlayerSkins.Entry skin;
        private final Matrix4f rotation = new Matrix4f();
        private float yaw = Float.NaN;
        private MinecraftScene.Body body;
        MinecraftScene.Node node;

        Neighbor(Actor source, long time) {
            this.source = source;
            appeared = time;
            id = playerId == null ? source.id().toString() : "$neighbor";
            object = source.tag().containsKey("age");
            initialAge = source.tag().get("age") instanceof Number age ? age.intValue() : 0;
            skin = "minecraft:player".equals(source.type()) ? PlayerSkins.acquire(PlayerSkins.identity(source.name(), source.id())) : null;
        }

        boolean matches(Actor actor) {
            return source.type().equals(actor.type()) && source.name().equals(actor.name())
                    && (!source.tag().containsKey("fuse") || Objects.equals(source.tag().get("fuse"), actor.tag().get("fuse")));
        }

        void move(Actor actor, long time) {
            if (source.baby() != actor.baby() || !source.tag().equals(actor.tag())) {
                if (object && !Objects.equals(source.tag().get("inGround"), actor.tag().get("inGround")))
                    landed = Boolean.TRUE.equals(actor.tag().get("inGround")) ? time : 0;
                body = null;
            }
            source = actor;
            position.move(actor.x() - originX, actor.y() - originY, actor.z() - originZ, actor, time, false);
        }

        boolean prepare(long now, float seconds) {
            float x = position.x, z = position.z;
            if (object && now < appeared) return false;
            boolean moved = position.advance(now, cadence, false);
            if (object) {
                float shake = landed == 0 || now < landed ? 0 : Math.max(0, 7 - (now - landed) / 50_000_000f);
                float age = initialAge + (now - appeared) / 50_000_000f;
                if (age <= PlayerSceneView.DEFAULT_TNT_FUSE && source.tag().containsKey("fuse")) primed = true;
                view.setObject(position.yaw, position.pitch, age, shake);
            } else animate(now, seconds, x, z, moved);
            Identifier image = skin == null ? null : skin.image();
            if (body == null || !Objects.equals(body.entity().skin(), image)) {
                body = new MinecraftScene.Body(new MinecraftRenderEntity(source.type(), source.name(), null, image, false, source.baby(), source.tag(), animation), playerId == null && !object);
                node = null;
            }
            if (!moved && node != null) return false;
            if (!object && yaw != position.yaw) {
                yaw = position.yaw;
                rotation.identity().rotateY((float) Math.toRadians(180 - yaw));
            }
            node = new MinecraftScene.Node(id, body, rotation, "fixed", false, 0, position.x, position.y, position.z);
            return true;
        }

        private void animate(long now, float seconds, float x, float z, boolean moved) {
            if (node != null && seconds > 0 && (moved || speed > 0)) {
                float distance = (float) Math.hypot(position.x - x, position.z - z);
                float target = distance > 5 ? 0 : Math.min(1, distance / (seconds * 5));
                speed += (target - speed) * (1 - (float) Math.exp(-10 * seconds));
                if (speed < .0001f) speed = 0;
                walk += speed * 20 * seconds;
            }
            view.set(0, position.pitch, position.headYaw, 180);
            view.setMotion(walk, speed, 0, 0);
            if (hit != 0 || death != 0) {
                float hurt = hit == 0 || now < hit ? 0 : Math.max(0, 10 - (now - hit) / 50_000_000f);
                float elapsed = death == 0 || now < death ? 0 : Math.min(20, (now - death) / 50_000_000f);
                view.setDamage(hurt, elapsed);
                if (now - hit >= 500_000_000L) hit = 0;
            }
        }

        void poof(long now) {
            position.advance(now);
            float scale = source.baby() ? .5f : 1;
            scene.particles().emit("poof", position.x, position.y + .5f * scale, position.z, .35f * scale, .3f * scale, .35f * scale,
                    .02f, 20, -1, null, (death + 1_000_000_000L) / 50_000_000d);
        }

        void close() {
            if (skin != null) skin.close();
        }
    }
}
