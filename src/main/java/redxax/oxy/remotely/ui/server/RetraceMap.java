package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import restudio.rebase.ui.worldmap.WorldMapScreen;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.resync.protocol.Retrace.Cut;

import java.util.Objects;
import java.util.function.BooleanSupplier;

final class RetraceMap extends WorldMapScreen {
    private final RecordedMap source;
    private final ReSyncFlowClient client;
    private final Cut initial, other;
    private final int x, z;
    private AutoCloseable watch;
    private IconButton label;
    private String warning;

    RetraceMap(Screen parent, ReSyncFlowClient client, Cut cut, Cut other, int x, int z, BooleanSupplier admitted) {
        this(parent, client, new RecordedMap(client, cut, admitted), cut, other, x, z);
    }

    private RetraceMap(Screen parent, ReSyncFlowClient client, RecordedMap source, Cut cut, Cut other, int x, int z) {
        super(parent, source, cut.dimension());
        this.source = source;
        this.client = client;
        initial = cut;
        this.other = other;
        this.x = x;
        this.z = z;
    }

    @Override public String getDesktopAppTitle() { return "Historical Map"; }

    @Override public void init() {
        if (watch == null) watch = client.watchServerSettings();
        if (source.cut == null) {
            source.switchTo(initial);
            reopenMap(source);
        }
        super.init();
        if (label != null) return;
        focusViewport(x + .5, z + .5, 8);
        label = new IconButton.Builder().imagePath("history.png").label(label()).size(18, 18).autoWidthOnTextChange(true)
            .hint(hint())
            .onClick(() -> {
                source.compare(alternative());
                label.setMessage(label());
                label.setActive(!source.comparing());
            }).build();
        addMapAction(label);
    }

    private String hint() {
        String action = "Switch Between Recorded Times";
        String details = "Each Chunk Uses Its Last Recorded Terrain And Lighting";
        return (warning == null ? "" : warning + "\n") + details + "\n" + action;
    }

    @Override protected String mapHint(int x, int z) { return source.hint(x, z); }

    private String visibleWarning() {
        double halfWidth = width * .5, halfHeight = height * .5;
        double centerX = halfWidth - panX, centerZ = halfHeight - panY;
        double scale = verticalScale();
        return source.warning((int) Math.floor(centerX - (halfWidth - getTotalLeftSidePanelWidth()) / zoomLevel) >> 4,
            (int) Math.floor(centerZ - (halfHeight - mapTop()) / scale) >> 4,
            (int) Math.floor(centerX + (halfWidth - getTotalRightSidePanelWidth() - 1) / zoomLevel) >> 4,
            (int) Math.floor(centerZ + (halfHeight - getTotalBottomSidePanelHeight() - 1) / scale) >> 4);
    }

    private Cut alternative() { return source.cut.equals(initial) ? other : initial; }

    private String label() {
        if (source.comparing()) return "Loading " + (source.cut.sequence() > alternative().sequence() ? "Before" : "After");
        String time = source.cut.sequence() > alternative().sequence() ? "After" : "Before";
        return warning == null ? time : time + " • " + warning;
    }

    @Override public void render(IDrawContext context, int mouseX, int mouseY, float delta) {
        if (!source.admitted.getAsBoolean()) {
            close();
            return;
        }
        String currentWarning = visibleWarning();
        if (!Objects.equals(warning, currentWarning)) {
            warning = currentWarning;
            label.setMessage(label());
            label.setHint(hint());
        }
        super.render(context, mouseX, mouseY, delta);
        source.flush();
        if (label.isActive() == source.comparing()) {
            label.setMessage(label());
            label.setActive(!source.comparing());
        }
    }

    @Override public void removed() {
        closeWatch();
        label = null;
        warning = null;
        source.switchTo(null);
        super.removed();
    }

    @Override public void onSuspended() {
        closeWatch();
        source.cancelRequests();
        super.onSuspended();
    }

    @Override public void onResumed() {
        super.onResumed();
        if (watch == null) watch = client.watchServerSettings();
    }

    private void closeWatch() {
        if (watch != null) try { watch.close(); } catch (Exception ignored) {}
        watch = null;
    }

}
