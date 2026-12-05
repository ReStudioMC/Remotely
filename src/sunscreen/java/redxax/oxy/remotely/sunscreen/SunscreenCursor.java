package redxax.oxy.remotely.sunscreen;

import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.Cursor;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.Geometry;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.Quad;
import restudio.rescreen.theme.Accent;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.MouseCursor;

import java.util.ArrayList;
import java.util.List;

final class SunscreenCursor {
    private static final int ORIGIN = 32;
    private MouseCursor.Presentation style;
    private long revision = -1;
    private Accent accent;
    private Cursor draw;

    Cursor paint(SunscreenDrawContext context) {
        var current = MouseCursor.presentation();
        var catalog = ThemeManager.catalog();
        var currentAccent = ThemeManager.getDefaultAccent();
        if (style != null && style.equals(current) && revision == catalog.revision() && accent == currentAccent
                && catalog.selected().isBuiltIn()) return draw;

        style = current;
        revision = catalog.revision();
        accent = currentAccent;
        draw = new Cursor(style.bodySize(), style.tailSize(), style.followRate(), style.turnRate(), style.pressRate(),
                style.exchangeRate(), style.colorRate(), style.hoverLift(), style.animated(),
                part(context, true, false), part(context, true, true), part(context, false, true));
        return draw;
    }

    private static List<Quad> part(SunscreenDrawContext context, boolean body, boolean hovered) {
        var quads = new ArrayList<Quad>();
        context.captureCursorPart(() -> MouseCursor.paintPresentationPart(context, ORIGIN, body, hovered)).forEach(op -> {
            if (op instanceof Quad q) {
                var g = q.geometry();
                quads.add(new Quad(q.kind(), new Geometry(
                        g.x() - ORIGIN, g.y() - ORIGIN, g.edgeXX(), g.edgeXY(), g.edgeYX(), g.edgeYY()), q.clip(),
                        q.color(), q.endColor(), q.radiusX(), q.radiusY(), q.page(), q.u(), q.v(), q.uWidth(), q.vHeight()));
            }
        });
        return quads;
    }
}
