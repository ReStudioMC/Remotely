package redxax.oxy.remotely.android;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import redxax.oxy.remotely.data.player.model.PlayerAvatarUrl;
import redxax.oxy.remotely.data.player.model.PlayerHead;
import redxax.oxy.remotely.ui.server.ServerIconProvider;
import redxax.oxy.remotely.ui.widgets.ServerPlayerEvents.Event;
import restudio.rebase.restudio.api.models.ServerModels.ClientServerView;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.platform.android.AndroidImages;
import restudio.rescreen.platform.assets.ImageAsset;
import restudio.rescreen.util.Identifier;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

final class AndroidNoticeArtwork implements AutoCloseable {
    record Artwork(Bitmap image, Bitmap chipIcon) { }

    private static final Artwork EMPTY = new Artwork(null, null);
    private record Source(String identifier, String software, String loader, String shared) { }
    private record Image(Identifier id, long revision) { }
    private record Badge(UUID player, String name, boolean joined, long created, Image image) { }
    private record Stamp(Image server, List<Event> events, List<Badge> badges, Event chip, int join, int leave) { }
    private record Pixels(ImageAsset server, List<ImageAsset> heads, List<Boolean> joined, ImageAsset chip, boolean chipJoined, int join, int leave) { }

    private final AndroidImages images;
    private final ServerIconProvider provider;
    private final TaskScheduler scheduler;
    private final Consumer<Runnable> dispatch;
    private final BooleanSupplier current;
    private final Runnable changed;
    private final Map<UUID, Face> faces = new LinkedHashMap<>(8, 0.75f, true);
    private Source source;
    private Identifier icon;
    private boolean retained;
    private long iconGeneration;
    private Async<ImageAsset> iconPreparation;
    private Async<Artwork> rendering;
    private TaskScheduler.ScheduledTask retry;
    private long retryUntil;
    private Stamp requested;
    private Stamp admitted;
    private Artwork artwork = EMPTY;
    private List<Event> events = List.of();
    private Event chip;
    private int join;
    private int leave;
    private volatile boolean closed;

    AndroidNoticeArtwork(AndroidImages images, ServerIconProvider provider, TaskScheduler scheduler, Consumer<Runnable> dispatch,
                         BooleanSupplier current, Runnable changed) {
        this.images = images;
        this.provider = provider;
        this.scheduler = scheduler;
        this.dispatch = dispatch;
        this.current = current;
        this.changed = changed;
    }

    Artwork image(ClientServerView server, List<Event> recent, Event currentEvent, int joinColor, int leaveColor) {
        if (closed || !current.getAsBoolean() || server == null) return EMPTY;
        events = List.copyOf(recent);
        chip = currentEvent;
        join = joinColor;
        leave = leaveColor;
        Source selected = new Source(server.identifier, server.software, server.loader,
                server.environment == null ? null : server.environment.get("collaboration.icon"));
        Identifier available = provider.getIconId(server);
        if (!selected.equals(source) || !Objects.equals(icon, available)) {
            source = selected;
            long expected = ++iconGeneration;
            if (iconPreparation != null) iconPreparation.cancel();
            iconPreparation = null;
            replaceIcon(available);
            retryUntil = System.currentTimeMillis() + 30_000;
            provider.loadIconIdAsync(server, value -> dispatch.accept(() -> {
                if (!valid() || iconGeneration != expected) return;
                replaceIcon(value);
                changed.run();
            }));
            if (selected.shared() != null && selected.shared().startsWith("data:image/png;base64,")) {
                Async<ImageAsset> preparation = images.prepareRemoteImage(selected.shared());
                iconPreparation = preparation;
                preparation.whenComplete((value, failure) -> dispatch.accept(() -> {
                    if (iconPreparation != preparation || !valid() || iconGeneration != expected) return;
                    iconPreparation = null;
                    changed.run();
                }));
            }
        }
        prepare();
        return admitted != null && admitted.equals(requested) ? artwork : EMPTY;
    }

    private boolean valid() { return !closed && current.getAsBoolean(); }

    private void replaceIcon(Identifier value) {
        if (Objects.equals(icon, value)) return;
        if (retained) images.releaseImage(icon);
        retained = false;
        icon = value;
        artwork = EMPTY;
        admitted = null;
        requested = null;
        if (rendering != null) rendering.cancel();
        rendering = null;
    }

    private void prepare() {
        if (!valid()) return;
        ImageAsset server = icon == null ? null : images.resolveImage(icon);
        if (icon != null && !retained) {
            images.retainImage(icon);
            retained = true;
        }
        boolean waiting = icon != null && server == null && iconPreparation == null;
        if (server == images.missingImage()) server = null;
        List<Badge> badges = new ArrayList<>();
        List<ImageAsset> heads = new ArrayList<>();
        List<Boolean> joined = new ArrayList<>();
        ImageAsset chipHead = null;
        for (Event event : events) {
            if (event.playerId() == null) continue;
            Face face = faces.get(event.playerId());
            if (face == null || !Objects.equals(face.name, event.name())) {
                if (face != null) face.close();
                face = new Face(event);
                faces.put(event.playerId(), face);
                retryUntil = System.currentTimeMillis() + 30_000;
            }
            Identifier id = face.head.image();
            ImageAsset asset = id == null || id.equals(Identifier.icon("steve.png")) ? null : images.resolveImage(id);
            if (asset == null) continue;
            if (asset == images.missingImage()) continue;
            badges.add(new Badge(event.playerId(), event.name(), event.joined(), event.createdAt(), new Image(id, images.imageRevision(id))));
            heads.add(asset);
            joined.add(event.joined());
            if (event.equals(chip)) chipHead = asset;
        }
        while (faces.size() > 8) faces.remove(faces.keySet().iterator().next()).close();
        if (waiting) retry();
        Stamp stamp = new Stamp(server == null ? null : new Image(icon, images.imageRevision(icon)), events, List.copyOf(badges), chip, join, leave);
        if (stamp.equals(admitted)) {
            if (rendering != null) rendering.cancel();
            rendering = null;
            requested = stamp;
            return;
        }
        if (stamp.equals(requested)) return;
        if (rendering != null) rendering.cancel();
        requested = stamp;
        Pixels pixels = new Pixels(server, List.copyOf(heads), List.copyOf(joined), chipHead, chip != null && chip.joined(), join, leave);
        Async<Artwork> request;
        try { request = Async.supplyAsync(() -> render(pixels)); }
        catch (RuntimeException busy) {
            requested = null;
            retry();
            return;
        }
        rendering = request;
        request.whenComplete((result, failure) -> dispatch.accept(() -> {
            if (rendering != request || !valid() || !stamp.equals(requested) || !events.equals(stamp.events()) || !Objects.equals(chip, stamp.chip())) return;
            rendering = null;
            boolean stale = failure != null || result == null
                    || stamp.server() != null && images.imageRevision(stamp.server().id()) != stamp.server().revision();
            for (Badge badge : stamp.badges()) stale |= images.imageRevision(badge.image().id()) != badge.image().revision();
            if (stale) {
                requested = null;
                retry();
                return;
            }
            artwork = result;
            admitted = stamp;
            changed.run();
        }));
    }

    private void retry() {
        if (retry != null || System.currentTimeMillis() >= retryUntil) return;
        retry = scheduler.schedule(() -> dispatch.accept(() -> {
            retry = null;
            if (valid()) changed.run();
        }), Duration.ofMillis(250));
    }

    private Artwork render(Pixels pixels) {
        Bitmap chipIcon = null;
        if (pixels.chip() != null) {
            chipIcon = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888);
            chipIcon.setDensity(Bitmap.DENSITY_NONE);
            Canvas canvas = new Canvas(chipIcon);
            Paint paint = new Paint();
            paint.setFilterBitmap(false);
            canvas.drawBitmap(images.bitmap(pixels.chip()), null, new Rect(0, 0, 80, 80), paint);
            paint.setColor(pixels.chipJoined() ? pixels.join() : pixels.leave());
            canvas.drawRect(56, 56, 96, 96, paint);
            paint.setColor(0xFF18232D);
            canvas.drawRect(64, 73, 88, 79, paint);
            if (pixels.chipJoined()) canvas.drawRect(73, 64, 79, 88, paint);
        }
        return new Artwork(renderImage(pixels), chipIcon);
    }

    private Bitmap renderImage(Pixels pixels) {
        if (pixels.server() == null) return null;
        Bitmap output = Bitmap.createBitmap(192, 192, Bitmap.Config.ARGB_8888);
        output.setDensity(Bitmap.DENSITY_NONE);
        Canvas canvas = new Canvas(output);
        Paint paint = new Paint();
        paint.setFilterBitmap(false);
        int edge = pixels.heads().isEmpty() ? 192 : 160;
        canvas.drawBitmap(images.bitmap(pixels.server()), null, new Rect(0, 0, edge, edge), paint);
        for (int index = 0; index < pixels.heads().size(); index++) {
            int left = 120 - index * 76;
            paint.setColor(0xFF18232D);
            canvas.drawRect(left - 5, 115, left + 69, 189, paint);
            canvas.drawBitmap(images.bitmap(pixels.heads().get(index)), null, new Rect(left, 120, left + 64, 184), paint);
            paint.setColor(pixels.joined().get(index) ? pixels.join() : pixels.leave());
            canvas.drawRect(left + 46, 166, left + 70, 190, paint);
            paint.setColor(0xFF18232D);
            canvas.drawRect(left + 51, 176, left + 65, 180, paint);
            if (pixels.joined().get(index)) canvas.drawRect(left + 56, 171, left + 60, 185, paint);
        }
        return output;
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        iconGeneration++;
        if (retry != null) retry.cancel();
        if (rendering != null) rendering.cancel();
        if (iconPreparation != null) iconPreparation.cancel();
        if (retained) images.releaseImage(icon);
        faces.values().forEach(Face::close);
        faces.clear();
        artwork = EMPTY;
    }

    private final class Face implements AutoCloseable {
        private final String name;
        private final PlayerHead head = new PlayerHead(images, 64);
        private final Async<ImageAsset> preparation;

        private Face(Event event) {
            name = event.name();
            head.update(name, event.playerId());
            head.image();
            preparation = images.prepareRemoteImage(PlayerAvatarUrl.resolve(name, event.playerId(), 64));
            preparation.whenComplete((value, failure) -> dispatch.accept(() -> {
                if (valid() && faces.get(event.playerId()) == this && events.stream().anyMatch(active -> event.playerId().equals(active.playerId())
                        && Objects.equals(name, active.name()))) changed.run();
            }));
        }

        @Override public void close() { preparation.cancel(); head.close(); }
    }
}
