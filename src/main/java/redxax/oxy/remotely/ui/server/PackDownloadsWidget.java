package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.ui.widgets.InstanceResourceWidget;
import restudio.rebase.content.ContentModels.PackResourceProgress;
import restudio.rebase.content.ContentModels.PackResourceState;
import restudio.rebase.resource.ResourceType;
import restudio.rebase.ui.screens.resources.ResourceContainerItem;
import restudio.rebase.util.FileTransferProgress;
import restudio.rescreen.platform.FadeMask;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.ITextRenderer;
import restudio.rescreen.render.TextRenderer;
import restudio.rescreen.theme.ThemeColor;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.rescreen.Container;
import restudio.rescreen.ui.rescreen.layout.ManagedLayout;
import restudio.rescreen.ui.widgets.VirtualizedListWidget;
import restudio.rescreen.util.Identifier;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static restudio.rescreen.config.Config.shadow;

final class PackDownloadsWidget extends Container {
    private static final int PADDING = 8;
    private static final int HEADER_HEIGHT = 24;
    private static final int CARD_HEIGHT = 30;
    private static final Identifier RESOURCE_ICON = Identifier.icon("resources.png");
    private static final Identifier ARCHIVE_ICON = Identifier.icon("zip.png");
    private final VirtualizedListWidget cards = new VirtualizedListWidget(CARD_HEIGHT, 4, 2, scrollController());
    private List<PackResourceProgress> snapshot = List.of();
    private Map<String, PackResourceProgress> entries = Map.of();
    private String status = "";
    private String summary = "";
    private long revision;

    PackDownloadsWidget() {
        super("pack-downloads", 0, 0, 1, 1);
        layout(new ManagedLayout()).padding(PADDING).backgroundDrawing(false).contentFade(true).scrollbarInside(true);
        cards.setAnimateLayout(false);
        addWidget(cards);
    }

    void update(String status, List<PackResourceProgress> resources) {
        boolean changed = snapshot != resources && !snapshot.equals(resources);
        if (!changed && this.status.equals(status)) return;
        this.status = status;
        if (changed) {
            snapshot = resources;
            Map<String, PackResourceProgress> next = new LinkedHashMap<>();
            for (PackResourceProgress progress : resources) next.put(progress.path(), progress);
            List<String> removed = entries.keySet().stream().filter(path -> !next.containsKey(path)).toList();
            if (!removed.isEmpty()) cards.removeItems(removed);
            List<VirtualizedListWidget.RetainedItem> added = new ArrayList<>();
            int complete = 0;
            for (PackResourceProgress progress : next.values()) {
                PackResourceProgress previous = entries.get(progress.path());
                if (previous == null) added.add(card(progress));
                else if (!previous.equals(progress)) cards.updateItem(card(progress));
                if (progress.state() == PackResourceState.COMPLETE) complete++;
            }
            if (!added.isEmpty()) cards.appendItems(added);
            entries = next;
            summary = complete + " / " + entries.size() + " Complete";
        }
        invalidatePaint();
    }

    private VirtualizedListWidget.RetainedItem card(PackResourceProgress progress) {
        return new VirtualizedListWidget.RetainedItem(progress.path(), ++revision, CARD_HEIGHT, () -> {
            InstanceResourceWidget widget = InstanceResourceWidget.download(resource(progress));
            widget.setHeight(CARD_HEIGHT);
            return widget;
        }, widget -> ((InstanceResourceWidget) widget).updateDownload(resource(progress), status(progress), percentage(progress)));
    }

    private static ResourceContainerItem resource(PackResourceProgress progress) {
        String path = progress.path();
        boolean archive = path.startsWith("/");
        String file = path.substring(path.lastIndexOf('/') + 1);
        ResourceContainerItem item = new ResourceContainerItem(path, archive ? ResourceType.MODPACK : ResourceType.MOD, file, true);
        item.setName(progress.name());
        item.setDescription(transfer(progress));
        item.setIconId(archive ? ARCHIVE_ICON : RESOURCE_ICON);
        item.setIconUrl(progress.icon());
        return item;
    }

    private static String status(PackResourceProgress progress) {
        return switch (progress.state()) {
            case QUEUED -> "Queued";
            case DOWNLOADING -> "Downloading";
            case VERIFYING -> "Verifying";
            case MANUAL -> "Browser Download Required";
            case COMPLETE -> "Complete";
            case SKIPPED -> "Skipped";
            case FAILED -> "Failed";
            case PAUSED -> "Paused";
        };
    }

    private static String transfer(PackResourceProgress progress) {
        if (progress.state() == PackResourceState.COMPLETE) return FileTransferProgress.formatSize(progress.bytes());
        String total = progress.total() < 0 ? "Size Unknown" : FileTransferProgress.formatSize(progress.total());
        if (progress.state() == PackResourceState.QUEUED || progress.state() == PackResourceState.MANUAL || progress.state() == PackResourceState.SKIPPED) return total;
        String bytes = FileTransferProgress.formatSize(progress.bytes());
        String size = progress.total() < 0 ? bytes + " Received · " + total : bytes + " / " + total;
        return progress.state() == PackResourceState.DOWNLOADING && progress.bytesPerSecond() >= 0
                ? size + " · " + FileTransferProgress.formatSize(progress.bytesPerSecond()) + "/s" : size;
    }

    private static float percentage(PackResourceProgress progress) {
        return switch (progress.state()) {
            case COMPLETE -> 100;
            case VERIFYING -> progress.total() < 0 ? -1 : 100;
            case DOWNLOADING, PAUSED -> progress.total() > 0 ? (float) Math.clamp(progress.bytes() * 100.0 / progress.total(), 0, 100) : -1;
            default -> -1;
        };
    }

    @Override public int getContentTop() { return super.getContentTop() + HEADER_HEIGHT; }
    @Override public int getContentHeight() { return Math.max(0, super.getContentHeight() - HEADER_HEIGHT); }

    @Override
    protected void drawContent(IDrawContext context, int mouseX, int mouseY) {
        super.drawContent(context, mouseX, mouseY);
        int right = getX() + getEffectiveWidth() - PADDING;
        int left = getX() + PADDING;
        int y = getY() + PADDING;
        int summaryWidth = entries.isEmpty() || getWidth() < 260 ? 0 : TextRenderer.cachedWidth(summary);
        text(context, status, left, y, right - left - (summaryWidth > 0 ? summaryWidth + PADDING : 0), ThemeColor.text);
        if (summaryWidth > 0) text(context, summary, right - summaryWidth, y, summaryWidth, ThemeColor.textDark);
    }

    private static void text(IDrawContext context, String text, int x, int y, int width, ThemeColor color) {
        if (width <= 0 || text.isEmpty()) return;
        int measured = TextRenderer.cachedWidth(text);
        int foreground = ThemeManager.getColor(color);
        if (measured <= width) context.drawText(text, x, y, foreground, shadow);
        else context.renderFaded(FadeMask.text(x, y - 1, width, ITextRenderer.fontHeight + 2, x, measured, 12,
                ThemeManager.getColor(ThemeColor.innerBackground)), () -> context.drawText(text, x, y, foreground, shadow));
    }

    @Override
    public void cleanup() {
        cards.cleanup();
        super.cleanup();
    }
}
