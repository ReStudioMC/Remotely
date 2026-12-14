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
    private final long moment;
    private AutoCloseable watch;
    private IconButton label;
    private String warning;

    RetraceMap(Screen parent, ReSyncFlowClient client, Cut cut, Cut other, int x, int z, BooleanSupplier admitted) {
        this(parent, client, cut, other, x, z, admitted, 0);
    }

    RetraceMap(Screen parent, ReSyncFlowClient client, Cut cut, Cut other, int x, int z, BooleanSupplier admitted, long moment) {
        this(parent, client, new RecordedMap(client, cut, admitted), cut, other, x, z, moment);
    }

    private RetraceMap(Screen parent, ReSyncFlowClient client, RecordedMap source, Cut cut, Cut other, int x, int z, long moment) {
        super(parent, source, cut.dimension());
        this.moment = moment;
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
                if (other == null) {
                    centerOn(x + .5, z + .5);
                    return;
                }
                source.compare(alternative());
                label.setMessage(label());
                label.setActive(!source.comparing());
            }).build();
        addMapAction(label);
    }

    private String hint() {
        String action = other == null ? "Center On " + x + ", " + z : "Switch Between Recorded Times";
        return warning == null ? action : warning + "\n" + action;
    }

    private Cut alternative() { return source.cut.equals(initial) ? other : initial; }

    private String label() {
        String time;
        if (source.comparing()) return "Loading " + (source.cut.sequence() > alternative().sequence() ? "Before" : "After");
        if (moment > 0) time = RetraceScreen.when(moment);
        else if (other != null) time = source.cut.sequence() > alternative().sequence() ? "After" : "Before";
        else time = "Historical Map";
        return warning == null ? time : time + " • Incomplete";
    }

    @Override public void render(IDrawContext context, int mouseX, int mouseY, float delta) {
        if (!source.admitted.getAsBoolean()) {
            close();
            return;
        }
        if (!Objects.equals(warning, source.coverage)) {
            warning = source.coverage;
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
