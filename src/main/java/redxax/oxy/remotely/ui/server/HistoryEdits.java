package redxax.oxy.remotely.ui.server;

import restudio.rebase.ui.worldmap.WorldMapRenderer;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.input.ReScrollEvent;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.rescreen.ScreenSelection;
import restudio.rescreen.ui.widgets.ContextMenuWidget;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.ui.widgets.RowWidget;
import restudio.rescreen.ui.widgets.SquareButtonWidget;
import restudio.rescreen.util.Notification;
import restudio.resync.protocol.Retrace.Action;
import restudio.resync.protocol.Retrace.Bounds;
import restudio.resync.protocol.Retrace.Change;
import restudio.resync.protocol.Retrace.Cut;
import restudio.resync.protocol.Retrace.Dimension;
import restudio.resync.protocol.Retrace.Filter;
import restudio.resync.protocol.Retrace.RepairJob;
import restudio.resync.protocol.Retrace.Request;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

final class HistoryEdits {
    private final HistoryMap owner;
    private final MapAnnotations annotations;
    private final LinkedHashMap<UUID, MapAnnotations.Preview> others = new LinkedHashMap<>();
    private List<MapAnnotations.Preview> remote = List.of();
    private boolean publishing = true;
    HistoryEdits(HistoryMap owner, MapAnnotations annotations) {
        this.owner = owner;
        this.annotations = annotations;
    }
}
