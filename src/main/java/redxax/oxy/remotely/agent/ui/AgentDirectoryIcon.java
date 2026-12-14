package redxax.oxy.remotely.agent.ui;

import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.MarkdownImage;
import restudio.rescreen.platform.MarkdownMedia;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.widgets.MountableButtonWidget;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

final class AgentDirectoryIcon extends MountableButtonWidget {
    private static final int SIZE = 22;
    private final Cache cache;
    private String source = "";
    private String stamp = "";

    AgentDirectoryIcon(Cache cache, Runnable click) {
        super("", "", "", new ArrayList<>(), click);
        this.cache = cache;
        xOffset = 26;
    }

    void bindIcon(String source, String stamp) {
        if (this.source.equals(source) && this.stamp.equals(stamp)) return;
        this.source = source;
        this.stamp = stamp;
        cache.admit(source, stamp, pixels());
        invalidatePaint();
    }

    private static int pixels() {
        return Math.max(SIZE, Math.round(SIZE * ScreenManager.getInstance().getGuiScale()));
    }

    @Override protected void drawContent(IDrawContext context, int mouseX, int mouseY) {
        super.drawContent(context, mouseX, mouseY);
        if (source.isBlank()) return;
        MarkdownImage image = cache.image(source, stamp, pixels());
        if (image == null || image.failed() || image.width() <= 0 || image.height() <= 0) return;
        int x = getX() + 3;
        int y = getY() + (getHeight() - SIZE) / 2;
        float scale = (float) SIZE / Math.max(image.width(), image.height());
        float width = image.width() * scale;
        float height = image.height() * scale;
        image.draw(context, x + (SIZE - width) / 2, y + (SIZE - height) / 2, width, height);
    }

    static final class Cache {
        private static final Cache SHARED = new Cache();
        private record Key(String source, String stamp, int pixels) { }
        private static final class Entry {
            private final MarkdownMedia media;
            private MarkdownImage image;
            private Entry(MarkdownMedia media) { this.media = media; }
            private void release() { if (image != null) media.release(image); }
        }
        private final Map<Key, Entry> entries = new LinkedHashMap<>(512, 0.75f, true);

        static Cache shared() { return SHARED; }

        void admit(String source, String stamp, int pixels) {
            if (source.isBlank()) return;
            Key key = new Key(source, stamp, pixels);
            if (entries.containsKey(key)) return;
            MarkdownMedia media = ScreenManager.getInstance().runtime().markdownMedia();
            Entry entry = new Entry(media);
            entries.put(key, entry);
            while (entries.size() > 512) {
                Key oldest = entries.keySet().iterator().next();
                entries.remove(oldest).release();
            }
            media.loadIcon(source + "#registry=" + stamp, pixels, image -> {
                if (image != null) media.retain(image);
                ScreenManager.getInstance().execute(() -> {
                    if (!Objects.equals(entries.get(key), entry)) {
                        if (image != null) media.release(image);
                        return;
                    }
                    entry.image = image;
                });
            });
        }

        MarkdownImage image(String source, String stamp, int pixels) {
            Key key = new Key(source, stamp, pixels);
            Entry entry = entries.get(key);
            if (entry == null) {
                admit(source, stamp, pixels);
                return null;
            }
            return entry.image;
        }
    }
}
