package redxax.oxy.remotely.agent.ui;

import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.FadeMask;
import restudio.rescreen.platform.GalleryMediaProvider;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.ITextRenderer;
import restudio.rescreen.platform.input.ReMouseButton;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.render.TextRenderer;
import restudio.rescreen.theme.ThemeColor;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.core.WidgetCleanup;
import restudio.rescreen.ui.rescreen.GalleryContainer;
import restudio.rescreen.ui.rescreen.GalleryContainer.GalleryItem;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.util.GifPlayback;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.Notification;
import restudio.rescreen.util.ResourceManager;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

final class AgentGallery implements GalleryMediaProvider, WidgetCleanup {
    private static final int SIZE = 2048;
    private static final int MAX_RESIDENT = 8;
    private final ReScreen owner;
    private final BooleanSupplier active;
    private final GalleryContainer viewer = new GalleryContainer("regen-images", 0, 0, 1, 1, this).transientOverlay(true).showRelativeAge(true);
    private final Set<Thumbnail> thumbnails = new LinkedHashSet<>();
    private final Set<Thumbnail> resident = new LinkedHashSet<>();
    private Thumbnail standalone;
    private long frame;
    private boolean showing;
    private boolean disposed;

    AgentGallery(ReScreen owner, BooleanSupplier active) {
        this.owner = owner;
        this.active = active;
        viewer.setCollaborationEnabled(false);
    }

    Thumbnail thumbnail(String name, String mime, Supplier<Async<byte[]>> bytes, BooleanSupplier valid, BooleanSupplier interactive) {
        return new Thumbnail(name, mime, bytes, null, valid, interactive);
    }

    Thumbnail url(String name, String url, BooleanSupplier current) {
        return new Thumbnail(name, "", null, web(url), current, () -> true);
    }

    void open(String name, String mime, Supplier<Async<byte[]>> bytes, BooleanSupplier current) {
        show(thumbnail(name, mime, bytes, current, () -> true), true);
    }

    void openUrl(String name, String url, BooleanSupplier current) {
        show(url(name, url, current), true);
    }

    private static String web(String value) {
        if (value == null) return null;
        try {
            URI uri = URI.create(value);
            if (("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null && uri.getRawUserInfo() == null) return value;
        } catch (IllegalArgumentException ignored) {}
        return null;
    }

    private static String imageType(byte[] data, String mime) {
        if (mime != null && !mime.isBlank()) return mime;
        if (data == null || data.length < 6) return "";
        if (data[0] == (byte) 0x89 && data[1] == 'P' && data[2] == 'N' && data[3] == 'G') return "image/png";
        if (data[0] == (byte) 0xff && data[1] == (byte) 0xd8 && data[2] == (byte) 0xff) return "image/jpeg";
        if (data[0] == 'G' && data[1] == 'I' && data[2] == 'F' && data[3] == '8') return "image/gif";
        if (data[0] == 'B' && data[1] == 'M') return "image/bmp";
        if (data[0] == 0 && data[1] == 0 && data[2] == 1 && data[3] == 0) return "image/x-icon";
        if (data.length < 12) return "";
        if (data[0] == 'R' && data[1] == 'I' && data[2] == 'F' && data[3] == 'F'
                && data[8] == 'W' && data[9] == 'E' && data[10] == 'B' && data[11] == 'P') return "image/webp";
        if (data[4] == 'f' && data[5] == 't' && data[6] == 'y' && data[7] == 'p'
                && data[8] == 'a' && data[9] == 'v' && data[10] == 'i' && data[11] == 'f') return "image/avif";
        return "";
    }

    private void show(Thumbnail selected, boolean single) {
        if (!selected.current()) {
            if (single) selected.cleanup();
            return;
        }
        close();
        List<GalleryItem> items = new ArrayList<>();
        GalleryItem initial = null;
        for (Thumbnail thumbnail : single ? List.of(selected) : thumbnails) {
            if (!thumbnail.current()) continue;
            GalleryItem item = new GalleryItem(null, null, thumbnail.name, "", null, thumbnail);
            if (thumbnail == selected) initial = item;
            items.add(item);
        }
        if (initial == null) {
            if (single) selected.cleanup();
            return;
        }
        if (single) standalone = selected;
        showing = true;
        viewer.setItems(items);
        viewer.openOverlay(owner, initial);
        owner.setFocusedWidget(viewer);
    }

    private Thumbnail selected() {
        GalleryItem item = viewer.getOverlayItem();
        return item != null && item.origin instanceof Thumbnail thumbnail ? thumbnail : null;
    }

    void tick() {
        frame++;
        if (!showing) return;
        Thumbnail selected = selected();
        if (selected == null || !selected.current()) close();
        else viewer.tick();
    }

    void close() {
        if (!showing) return;
        showing = false;
        viewer.clearWidgets();
        if (owner.getFocusedWidget() == viewer) owner.setFocusedWidget(null);
        if (standalone != null) {
            standalone.cleanup();
            standalone = null;
        }
    }

    @Override public void cleanup() {
        disposed = true;
        close();
        for (Thumbnail thumbnail : List.copyOf(thumbnails)) thumbnail.cleanup();
        viewer.cleanup();
    }

    @Override public void load(String source, Object origin, int maxWidth, int maxHeight, Consumer<Media> completed) {
        if (!(origin instanceof Thumbnail thumbnail) || thumbnail != selected() || !thumbnail.current()) {
            completed.accept(null);
            return;
        }
        GalleryItem requested = viewer.getOverlayItem();
        thumbnail.read().whenComplete((media, failure) -> {
            if (requested != viewer.getOverlayItem() || !thumbnail.current()) {
                completed.accept(null);
                return;
            }
            if (media == null) {
                completed.accept(null);
                new Notification("Image Unavailable", thumbnail.name, Notification.Type.INFO);
                close();
                return;
            }
            if (media.image() != null && media.gif() == null) ScreenManager.getInstance().imageAssets().retainImage(media.image());
            completed.accept(media);
        });
    }

    @Override public void copy(String source, Identifier image, Object origin, Consumer<Boolean> completed) {
        if (!(origin instanceof Thumbnail thumbnail) || thumbnail != selected() || !thumbnail.current()) {
            completed.accept(false);
            return;
        }
        ScreenManager.getInstance().galleryMedia().copy(null, image, null, completed);
    }

    private void touch(Thumbnail thumbnail) {
        resident.remove(thumbnail);
        resident.add(thumbnail);
        if (resident.size() <= MAX_RESIDENT) return;
        var entries = resident.iterator();
        while (resident.size() > MAX_RESIDENT && entries.hasNext()) {
            Thumbnail other = entries.next();
            if (other != thumbnail && other != selected() && (frame - other.lastVisible > 1 || !other.inView())) {
                entries.remove();
                other.release();
            }
        }
    }

    final class Thumbnail extends AnimatedWidget implements WidgetCleanup {
        private static final int PAD = 3;
        private final String name;
        private final String mime;
        private final Supplier<Async<byte[]>> bytes;
        private final String url;
        private final BooleanSupplier valid;
        private final BooleanSupplier interactive;
        private ResourceManager.ImageSize dimensions;
        private Async<Media> pending;
        private Media media;
        private GifPlayback playback;
        private long lastVisible;
        private boolean failed;
        private boolean released;

        private Thumbnail(String name, String mime, Supplier<Async<byte[]>> bytes, String url, BooleanSupplier valid, BooleanSupplier interactive) {
            super(0, 0, 180, 104, "");
            this.name = name == null || name.isBlank() ? "Image" : name;
            this.mime = mime;
            this.bytes = bytes;
            this.url = url;
            this.valid = valid;
            this.interactive = interactive;
            setCollaborationEnabled(false);
            setAnimateLayout(false);
            setAnimateElevation(false);
            setRoundedCorners(false);
            entranceAnimationEnabled = false;
            setHint(this.name);
            if (!disposed) thumbnails.add(this);
        }

        private boolean current() {
            return paintable() && interactive.getAsBoolean();
        }

        private boolean paintable() {
            return !released && !disposed && AgentGallery.this.active.getAsBoolean() && valid.getAsBoolean();
        }

        void fit(int maxWidth, int maxHeight) {
            if (dimensions == null && media != null) {
                var size = playback == null ? ResourceManager.getInstance().imageSize(media.image()) : playback.imageSize();
                if (size != null && size.width() > 0 && size.height() > 0) dimensions = size;
            }
            int width = maxWidth;
            int height = maxHeight;
            if (dimensions != null && maxWidth > PAD * 2 && maxHeight > PAD * 2) {
                double scale = Math.min((double) (maxWidth - PAD * 2) / dimensions.width(), (double) (maxHeight - PAD * 2) / dimensions.height());
                width = PAD * 2 + Math.max(1, (int) Math.round(scale * dimensions.width()));
                height = PAD * 2 + Math.max(1, (int) Math.round(scale * dimensions.height()));
            } else height = Math.min(maxHeight, Math.max(64, maxWidth * 2 / 3));
            if (getWidth() != width || getHeight() != height) setSize(width, height);
        }

        private boolean inView() {
            return isVisible() && getY() < owner.height && getY() + getHeight() > 0 && !pointerBounds(0).isEmpty();
        }

        private Async<Media> read() {
            if (!current()) return Async.completed(null);
            if (media != null) return Async.completed(media);
            if (pending != null) return pending;
            Async<Media> request = Async.pending();
            pending = request;
            ScreenManager manager = ScreenManager.getInstance();
            Consumer<Media> finish = loaded -> manager.execute(() -> {
                if (pending != request || !current()) {
                    if (loaded != null && loaded.image() != null) manager.imageAssets().releaseImage(loaded.image());
                    if (pending == request) pending = null;
                    request.complete(null);
                    return;
                }
                pending = null;
                media = loaded;
                dimensions = null;
                failed = loaded == null || loaded.image() == null && loaded.gif() == null;
                if (failed) media = null;
                else {
                    if (loaded.gif() != null) playback = new GifPlayback(loaded.gif());
                    touch(this);
                }
                invalidatePaint();
                request.complete(media);
            });
            try {
                if (url != null) manager.galleryMedia().load(url, null, SIZE, SIZE, finish);
                else if (bytes != null) bytes.get().whenComplete((value, error) -> manager.execute(() -> {
                    String type = imageType(value, mime);
                    if (pending != request || !current() || error != null || !GalleryMediaProvider.validBytes(value, type, SIZE, SIZE)) {
                        finish.accept(null);
                        return;
                    }
                    try { manager.galleryMedia().loadBytes(value, type, SIZE, SIZE, finish); }
                    catch (RuntimeException failure) { finish.accept(null); }
                }));
                else finish.accept(null);
            } catch (RuntimeException failure) { finish.accept(null); }
            return request;
        }

        void open() { show(this, false); }

        @Override protected void advanceContent(int mouseX, int mouseY) {
            if (!paintable() || !inView()) return;
            lastVisible = frame;
            if (media == null) {
                if (!failed && pending == null && interactive.getAsBoolean()) read();
            } else if (media.advanceFrame() != null && media.advanceFrame().getAsBoolean()) invalidatePaint();
        }

        @Override protected void drawContent(IDrawContext context, int mouseX, int mouseY) {
            if (!paintable()) return;
            int width = getWidth() - PAD * 2;
            int height = getHeight() - PAD * 2;
            if (width <= 0 || height <= 0) return;
            if (media != null && dimensions != null) {
                int x = getX() + PAD;
                int y = getY() + PAD;
                if (playback == null) context.drawBufferedImage(media.image(), x, y, width, height);
                else playback.draw(context, x, y, width, height, false);
                return;
            }
            int top = getY() + (getHeight() - ITextRenderer.fontHeight) / 2;
            if (height >= 28) {
                label(context, failed ? "Image Unavailable" : "Loading Image", top - 7, ThemeColor.textDark);
                top += 7;
            }
            label(context, name, top, ThemeColor.text);
        }

        private void label(IDrawContext context, String text, int y, ThemeColor color) {
            int x = getX() + 4;
            FadeMask mask = FadeMask.text(x, y - 1, getWidth() - 8, ITextRenderer.fontHeight + 2, x, TextRenderer.cachedWidth(text), 8, bgColor);
            context.renderFaded(mask, () -> context.drawText(text, x, y, ThemeManager.getColor(color), false));
        }

        @Override public boolean mouseClicked(ReMouseEvent event) {
            if (event.button() != ReMouseButton.LEFT || !isMouseOver(event.x(), event.y()) || !current()) return false;
            open();
            return event.finish(true);
        }

        private void release() {
            if (playback != null) playback.close();
            playback = null;
            if (media != null && media.image() != null) ScreenManager.getInstance().imageAssets().releaseImage(media.image());
            media = null;
            invalidatePaint();
        }

        @Override public void cleanup() {
            if (released) return;
            released = true;
            if (selected() == this) close();
            thumbnails.remove(this);
            resident.remove(this);
            pending = null;
            release();
        }
    }
}
