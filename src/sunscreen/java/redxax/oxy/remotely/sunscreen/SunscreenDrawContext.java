package redxax.oxy.remotely.sunscreen;

import redxax.oxy.remotely.sunscreen.SunscreenAssets.Region;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.Clip;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.Geometry;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.Kind;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.Interaction;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.ColorRole;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.Motion;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.HintBox;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.PaintPair;
import restudio.rescreen.config.Config;
import restudio.rescreen.ui.widgets.AnimatedWidget.PointerColors;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.Scroll;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.SelectionRow;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.Op;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.Quad;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.GlyphOption;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.GlyphOptions;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.ObfuscatedGlyph;
import redxax.restudio.Remodel.minecraft.MinecraftFont.Glyph;
import redxax.oxy.remotely.sunscreen.api.SunscreenMesh;
import redxax.restudio.Remodel.minecraft.MinecraftRenderer;
import redxax.restudio.Remodel.minecraft.MinecraftRenderEntity;
import redxax.restudio.Remodel.minecraft.MinecraftScene;
import restudio.rescreen.game.tooltip.MinecraftTooltip;
import restudio.rescreen.game.tooltip.MinecraftTooltipText;
import restudio.rescreen.platform.ClipRect;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.IMatrixStack;
import restudio.rescreen.platform.ImageOpacity;
import restudio.rescreen.platform.WorldHover;
import restudio.rescreen.platform.WorldViewport;
import restudio.rescreen.platform.assets.DrawImageOptions;
import restudio.rescreen.platform.assets.ImageAsset;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.render.PaintFragment;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.AnimatedWidget.LayoutPaint;
import restudio.rescreen.ui.core.IControlledScroll;
import restudio.rescreen.ui.core.ScrollController;
import restudio.rescreen.ui.core.Widget;
import restudio.rescreen.ui.widgets.DropDownWidget;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.ui.widgets.ToggleWidget;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.screens.PopupOverlay;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.rescreen.ScreenSelection;
import restudio.rescreen.ui.rescreen.TabsManager;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.Notification;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

public final class SunscreenDrawContext implements IDrawContext {
    private static final Identifier PENDING_FOLDER = Identifier.icon("reload.png");
    private final int width;
    private final int height;
    private final SunscreenMatrices matrices = new SunscreenMatrices();
    private final ImageOpacity opacity = new ImageOpacity();
    private final SunscreenAssets assets;
    private final SunscreenText text;
    private final List<Op> operations = new ArrayList<>();
    private final List<Op> overlays = new ArrayList<>();
    private final ArrayDeque<Scissor> savedScissors = new ArrayDeque<>();
    private final Scissor viewport;
    private Scissor scissor;
    private List<Op> target = operations;
    private final PopupOverlay modal;
    private static final Clip NO_HIT = new Clip(0, 0, 0, 0);
    private AnimatedWidget menuClose;
    private AnimatedWidget menuFiles;
    private Clip menuCloseHit = NO_HIT;
    private Clip menuFilesHit = NO_HIT;
    private SunscreenFrame.MenuPending menuPending;
    private int menuView;
    private int menuViewKey;
    private int menuDestination;
    private int menuTargetKey;
    private boolean alternate;
    private int pointerPaintDepth;
    private boolean notice;
    private final Set<Integer> layoutScopes = new HashSet<>();
    private final Map<List<Glyph>, GlyphOptions> glyphOptions = new IdentityHashMap<>();
    private final Map<ScrollController, Integer> scrollOwners = new IdentityHashMap<>();
    private int scrollMargin;
    private WorldPaint worldPaint;

    private record Scissor(Clip clip, Scissor parent) {
    }

    private static final class WorldPaint {
        final WorldViewport viewport;
        final Clip bounds;
        final Clip resident;
        final List<Op> parent;
        final List<Op> terrain = new ArrayList<>();
        final List<SunscreenFrame.MapMarker> markers = new ArrayList<>();
        WorldHover hover;
        List<Op> marker;
        float markerX;
        float markerY;
        String markerName;
        float markerRadius;

        WorldPaint(WorldViewport viewport, Clip bounds, Clip resident, List<Op> parent) {
            this.viewport = viewport;
            this.bounds = bounds;
            this.resident = resident;
            this.parent = parent;
        }
    }

    public SunscreenDrawContext(int width, int height, SunscreenAssets assets, SunscreenText text) {
        this.width = width;
        this.height = height;
        this.assets = assets;
        this.text = text;
        PopupOverlay popup = ScreenManager.getInstance().peekPopupOverlay();
        modal = popup != null && popup.hasBlockingPopups() ? popup : null;
        viewport = new Scissor(new Clip(0, 0, width, height), null);
        scissor = viewport;
        assets.beginFrame();
        text.context(this);
    }

    @Override
    public void close() {
        text.context(null);
    }

    public SunscreenFrame finish() {
        close();
        if (menuView != 0) operations.add(new SunscreenFrame.MenuClose(menuView, menuViewKey, menuDestination, menuTargetKey, menuCloseHit, menuFilesHit, menuPending));
        if (overlays.isEmpty()) return new SunscreenFrame(width, height, operations);
        List<Op> ordered = new ArrayList<>(operations.size() + overlays.size());
        ordered.addAll(operations);
        ordered.addAll(overlays);
        return new SunscreenFrame(width, height, ordered);
    }

    List<Op> captureCursorPart(Runnable draw) {
        List<Op> previous = target;
        List<Op> part = new ArrayList<>();
        target = part;
        pushScissorState();
        try {
            clearScissor();
            draw.run();
            return part;
        } finally {
            popScissorState();
            target = previous;
        }
    }

    void cursor(SunscreenFrame.Cursor cursor) {
        operations.add(cursor);
    }

    @Override public boolean retainsPointerPaint() { return !notice; }
    @Override public boolean retainsWidgetEntrance() { return !notice; }

    @Override public boolean retainsLayoutMotion() { return !notice; }

    @Override
    public void drawLayoutMotion(LayoutPaint layout, Consumer<IDrawContext> paint) {
        if (!retainsLayoutMotion() || !layoutScopes.add(layout.identity())) {
            paint.accept(this);
            return;
        }
        List<Op> parent = target;
        List<Op> content = new ArrayList<>();
        target = content;
        try {
            paint.accept(this);
        } finally {
            target = parent;
            layoutScopes.remove(layout.identity());
        }
        if (!content.isEmpty()) parent.add(layoutMotion(layout, content));
    }

    private SunscreenFrame.LayoutMotion layoutMotion(LayoutPaint layout, List<Op> content) {
        var drag = layout.drag();
        SunscreenFrame.LayoutDrag input = null;
        if (drag != null) {
            Geometry range = drag.horizontal() ? matrices.quad(drag.minimum(), 0, drag.maximum() - drag.minimum(), 1, 0)
                    : matrices.quad(0, drag.minimum(), 1, drag.maximum() - drag.minimum(), 0);
            Geometry position = drag.horizontal() ? matrices.quad(drag.position(), 0, 0, 0, 0) : matrices.quad(0, drag.position(), 0, 0, 0);
            float minimum = drag.horizontal() ? range.x() : range.y();
            float maximum = minimum + (drag.horizontal() ? range.edgeXX() : range.edgeYY());
            if (maximum > minimum && modal == null) {
                input = new SunscreenFrame.LayoutDrag(mapped(drag.hit()), drag.horizontal() ? position.x() : position.y(), minimum, maximum, drag.horizontal());
            }
        }
        return new SunscreenFrame.LayoutMotion(layout.identity(), mapped(layout.source()), mapped(layout.start()), mapped(layout.target()),
                layout.movement(), layout.expansion(), input, content);
    }
    @Override public boolean retainsTabClosing() { return !notice && !alternate; }

    @Override
    public void drawTabClosing(TabsManager.TabPaint tab, Runnable paint) {
        if (!retainsTabClosing()) {
            if (!tab.closing()) paint.run();
            return;
        }
        Clip hit = modal == null || ScreenManager.getInstance().getRenderingScreen() == modal ? mapped(tab.hit()) : new Clip(0, 0, 0, 0);
        Geometry anchor = matrices.quad(tab.anchorX(), tab.anchorY(), 0, 0, 0);
        List<Op> parent = target;
        List<Op> content = new ArrayList<>();
        target = content;
        try {
            paint.run();
        } finally {
            target = parent;
        }
        if (!content.isEmpty()) parent.add(new SunscreenFrame.TabClosing(tab.identity(), tab.attempt(), mapped(tab.bounds()), hit, anchor.x(), anchor.y(), tab.speed(), tab.closing(), content));
    }

    @Override public int worldViewportMargin() { return Math.min(width, height) / 3; }

    @Override
    public void beginWorldViewport(WorldViewport viewport) {
        if (worldPaint != null) throw new IllegalStateException("World Viewport Is Already Open");
        Clip bounds = mapped(viewport.bounds());
        int margin = worldViewportMargin();
        Clip resident = new Clip(bounds.left() - margin, bounds.top() - margin, bounds.right() + margin, bounds.bottom() + margin);
        worldPaint = new WorldPaint(viewport, bounds, resident, target);
        target = worldPaint.terrain;
        pushScissorState();
        scissor = new Scissor(resident, null);
    }

    @Override
    public void endWorldViewport() {
        WorldPaint paint = worldPaint;
        if (paint == null) return;
        worldPaint = null;
        target = paint.parent;
        popScissorState();
        var viewport = paint.viewport;
        boolean interactive = modal == null;
        var hover = interactive && paint.hover != null ? text.mapHover(paint.hover, paint.markers) : null;
        target.add(new SunscreenFrame.MapViewport(viewport.identity(), paint.bounds, paint.resident, viewport.centerX(), viewport.centerY(), viewport.zoom(),
                viewport.targetX(), viewport.targetY(), viewport.targetZoom(), viewport.minimumZoom(), viewport.maximumZoom(), viewport.zoomRate(), viewport.panRate(),
                viewport.wheelScale(), viewport.controlScale(), interactive && viewport.pan(), interactive && viewport.wheel(),
                viewport.controls().stream().map(this::mapped).toList(), quads(paint.terrain), paint.markers, hover));
    }

    @Override public boolean retainsWorldHover() { return true; }
    @Override public void drawWorldHover(WorldHover hover) { if (worldPaint != null) worldPaint.hover = hover; }

    @Override
    public void beginWorldMarker(float x, float y) {
        beginWorldMarker(x, y, null, 0);
    }

    @Override
    public void beginWorldMarker(float x, float y, String name, float radius) {
        if (worldPaint == null) return;
        Geometry point = matrices.quad(x, y, 0, 0, 0);
        worldPaint.markerX = point.x();
        worldPaint.markerY = point.y();
        worldPaint.markerName = name;
        worldPaint.markerRadius = radius;
        worldPaint.marker = new ArrayList<>();
        target = worldPaint.marker;
    }

    @Override
    public void endWorldMarker() {
        if (worldPaint == null || worldPaint.marker == null) return;
        worldPaint.markers.add(new SunscreenFrame.MapMarker(worldPaint.markerX, worldPaint.markerY, quads(worldPaint.marker),
                worldPaint.markerName, worldPaint.markerRadius));
        worldPaint.marker = null;
        target = worldPaint.terrain;
    }

    private static List<Quad> quads(List<Op> paint) {
        return paint.stream().filter(Quad.class::isInstance).map(Quad.class::cast).toList();
    }
    @Override public boolean retainsPopupMotion() { return !notice; }
    @Override public boolean retainsDropdowns() { return !notice; }
    @Override public boolean retainsDropdown(DropDownWidget<?> menu) { return retainsDropdowns() && allowsPointer(menu); }

    @Override
    public void drawDropdown(DropDownWidget.Presentation menu) {
        if (!allowsPointer(menu.widget())) return;
        Clip header = mapped(menu.header());
        Clip panel = mapped(menu.panel());
        float factor = (panel.bottom() - panel.top()) / (float) (menu.panel().bottom() - menu.panel().top());
        if (factor <= 0f || header.left() >= header.right() || header.top() >= header.bottom()) return;
        Geometry point = matrices.quad((float) menu.panel().left() + menu.contentWidth(), (float) menu.panel().top(), 0, 0, 0);
        Geometry geometry = matrices.quad((float) menu.panel().left(), menu.paintTop(), 1, 1, 0);
        Geometry pivot = matrices.quad(menu.chevron().x(), menu.chevron().y(), 0, 0, 0);
        Geometry line = matrices.quad(menu.lineStart(), menu.paintTop(), menu.lineWidth(), 0, 0);
        List<Op> shell, chevron;
        List<SunscreenFrame.DropdownOption> options = new ArrayList<>(menu.options().size());
        pushScissorState();
        clearScissor();
        try {
            shell = dropdownPaint(menu.shell());
            chevron = dropdownPaint(menu.chevron().paint());
            for (var option : menu.options()) {
                options.add(new SunscreenFrame.DropdownOption(dropdownPaint(option.idle()), dropdownPaint(option.hover()), option.lineColor()));
            }
        } finally {
            popScissorState();
        }
        target.add(new SunscreenFrame.Dropdown(System.identityHashCode(menu.widget()), header, panel, point.x(), menu.itemHeight() * factor,
                menu.total(), menu.first(), menu.selected(), menu.offset() * factor, menu.scrollTarget() * factor, menu.openTarget() * factor,
                menu.above(), menu.open(), menu.multi(), menu.interactive(), menu.phase(), menu.expansionSpeed(), menu.scrollSpeed(), menu.colorSpeed(),
                menu.background(), dropdownScrollOwner(menu.widget()), geometry.y(), line.x(), line.edgeXX(), geometry.edgeXX(), geometry.edgeYY(),
                menu.lift() * factor, menu.movementSpeed(), new SunscreenFrame.DropdownChevron(pivot.x(), pivot.y(), chevron), menu.scrollbarColors().stream().map(c -> new SunscreenFrame.DropdownColor(c.background(), c.border())).toList(), shell, options));
    }

    private int dropdownScrollOwner(Widget widget) {
        for (Widget parent = widget.paintParent(); parent != null; parent = parent.paintParent()) {
            if (parent instanceof IControlledScroll owner) {
                Integer id = scrollOwners.get(owner.scrollController());
                if (id != null) return id;
            }
        }
        return 0;
    }

    private List<Op> dropdownPaint(Consumer<IDrawContext> painter) {
        List<Op> previous = target;
        List<Op> content = new ArrayList<>();
        target = content;
        try {
            painter.accept(this);
        } finally {
            target = previous;
        }
        return content;
    }

    @Override public boolean retainsNotifications() { return true; }

    void menuNavigation(int view, int viewKey, int destination, int targetKey, AnimatedWidget close, AnimatedWidget files) {
        if (modal != null) return;
        menuView = view;
        menuViewKey = viewKey;
        menuDestination = destination;
        menuTargetKey = targetKey;
        menuClose = close;
        menuFiles = files;
    }

    @Override
    public void drawNotification(Notification.PresentationState state, Runnable paint) {
        List<Op> previous = target;
        List<Op> content = new ArrayList<>();
        target = content;
        notice = true;
        try {
            paint.run();
        } finally {
            notice = false;
            target = previous;
        }
        Geometry box = matrices.quad(state.x(), state.y(), state.width(), state.height(), 0);
        Clip bounds = new Clip(left(box), top(box), right(box), bottom(box));
        target.add(new SunscreenFrame.Notice(state.identity(), state.timer(), bounds, state.seconds(), state.entranceSpeed(),
                state.entranceHeight(), state.exitSpeed(), state.leaving(), state.paused(), state.actionDismiss(), state.swipe(), state.closeInset(),
                state.closeWidth(), state.closeHeight(), state.gap(), content));
    }

    @Override
    public void drawNotificationImage(Identifier id, float x, float y, float size, int frameWidth, int count, int millis) {
        if (!notice) {
            IDrawContext.super.drawNotificationImage(id, x, y, size, frameWidth, count, millis);
            return;
        }
        int start = target.size();
        drawImageRegion(id, x, y, size, size, 0, 0, frameWidth, frameWidth, true, 1f);
        if (target.size() > start && target.get(start) instanceof Quad first) target.set(start, new SunscreenFrame.NoticeImage(first, count, millis));
    }

    @Override
    public void drawTextRows(PaintFragment fragment, int x, int y, int firstLine, int rowCount, float top, float lineHeight) {
        Geometry bounds = matrices.quad(0, top, 1, lineHeight, 0);
        if (alternate || notice || bounds.edgeYY() <= 0 || bounds.edgeYX() != 0 || bounds.edgeXY() != 0) {
            fragment.replay(this, x, y);
            return;
        }
        List<Op> parent = target;
        List<Op> rows = new ArrayList<>();
        target = rows;
        try {
            fragment.replay(this, x, y);
        } finally {
            target = parent;
        }
        parent.add(new SunscreenFrame.TextRows(firstLine, rowCount, bounds.y(), bounds.edgeYY(), scissor.clip(), rows));
    }

    @Override
    public void drawFragment(PaintFragment fragment, int x, int y, IDrawContext replay) {
        if (!notice && fragment.widget() instanceof PopupWidget popup) {
            PopupOverlay overlay = ScreenManager.getInstance().peekPopupOverlay();
            var motion = popup.presentationMotion(overlay != null && popup == overlay.getActivePopup());
            if (motion != null) {
                Clip close = motion.close() == null ? NO_HIT : mapped(motion.close());
                var window = new SunscreenFrame.PopupMotion(mapped(motion.bounds()), mapped(motion.start()), close,
                        motion.movementRate(), motion.expansionRate(), motion.closeRate(), motion.closing());
                List<Op> parent = target;
                List<Op> content = new ArrayList<>();
                target = content;
                try { drawFragmentPaint(fragment, x, y, replay); }
                finally { target = parent; }
                if (!content.isEmpty()) parent.add(new SunscreenFrame.Entrance(motion.identity(), 0, 0, 0, 0, window, content));
                return;
            }
        }
        if (!notice && !fragment.scrolling() && fragment.widget() instanceof AnimatedWidget widget) {
            var layout = widget.layoutPaint();
            if (layout != null && layoutScopes.contains(layout.identity())) layout = null;
            var knob = widget.paintParent() instanceof ToggleWidget toggle && allowsPointer(toggle) ? toggle.knobPaint(widget) : null;
            var entrance = widget.entrancePaint();
            if (entrance != null || layout != null || knob != null) {
                List<Op> parent = target;
                List<Op> content = new ArrayList<>();
                target = content;
                try { drawFragmentPaint(fragment, x, y, replay); }
                finally { target = parent; }
                if (content.isEmpty()) return;
                if (entrance != null) {
                    Geometry movement = matrices.quad(0, 0, 1, entrance.elevation(), 0);
                    content = List.of(new SunscreenFrame.Entrance(entrance.identity(), entrance.delay(), entrance.rate(), movement.edgeYX(), movement.edgeYY(), content));
                }
                float dx = x - widget.getX(), dy = y - widget.getY();
                if (layout != null) {
                    content = List.of(layoutMotion(layout.offset(dx, dy), content));
                }
                if (knob != null) {
                    Clip hit = mapped(knob.hit().offset(dx, dy));
                    Clip viewport = scissor.clip();
                    hit = new Clip(Math.max(hit.left(), viewport.left()), Math.max(hit.top(), viewport.top()),
                            Math.min(hit.right(), viewport.right()), Math.min(hit.bottom(), viewport.bottom()));
                    Geometry travel = matrices.quad(0, 0, knob.travel(), 1, 0);
                    if (travel.edgeXX() > 0 && travel.edgeXY() == 0) {
                        content = List.of(new SunscreenFrame.ToggleKnob(knob.identity(), hit, knob.position(), travel.edgeXX(), knob.speed(), knob.on(), content));
                    }
                }
                parent.addAll(content);
                return;
            }
        }
        drawFragmentPaint(fragment, x, y, replay);
    }

    private void drawFragmentPaint(PaintFragment fragment, int x, int y, IDrawContext replay) {
        if (notice) {
            fragment.replay(replay, x, y);
            return;
        }
        if (fragment.scrolling() && fragment.widget() instanceof IControlledScroll scroll) {
            scroll(fragment, scroll, x, y, replay);
            return;
        }
        if (!(fragment.widget() instanceof AnimatedWidget widget) || !widget.hasPointerPaint(true) || !allowsPointer(widget)) {
            fragment.replay(replay, x, y);
            return;
        }
        if (alternate) {
            widget.pointerPaint(this, fragment, false).replay(replay, x, y);
            return;
        }
        ClipRect bounds = widget.pointerBounds(scrollMargin);
        Geometry area = matrices.quad((float) bounds.left() + x - widget.getX(), (float) bounds.top() + y - widget.getY(),
                (float) (bounds.right() - bounds.left()), (float) (bounds.bottom() - bounds.top()), 0);
        Clip clip = scissor.clip();
        Clip hit = new Clip(Math.max(clip.left(), left(area)), Math.max(clip.top(), top(area)),
                Math.min(clip.right(), right(area)), Math.min(clip.bottom(), bottom(area)));
        if (hit.right() <= hit.left() || hit.bottom() <= hit.top()) {
            fragment.replay(replay, x, y);
            return;
        }
        ScreenSelection.Row selection = widget.paintOwner() instanceof ReScreen screen ? screen.selection().row(screen.activeContainer, widget) : null;
        SelectionRow row = null;
        List<Op> parent = target;
        List<Op> normal = new ArrayList<>();
        List<Op> hover = new ArrayList<>();
        List<Op> hint = new ArrayList<>();
        HintBox hintBox = null;
        try {
            pointerPaintDepth++;
            target = normal;
            widget.pointerPaint(this, fragment, false).replay(replay, x, y);
            alternate = true;
            target = hover;
            widget.pointerPaint(this, fragment, true).replay(replay, x, y);
            if (!widget.getHint().isEmpty()) {
                target = hint;
                Geometry anchor = matrices.quad(x, y, widget.getWidth(), widget.getHeight(), 0);
                matrices.pushIdentity();
                try {
                    int[] body = {0};
                    var layout = widget.drawPointerHint(this, left(anchor), top(anchor), right(anchor) - left(anchor), bottom(anchor) - top(anchor),
                            () -> body[0] = hint.size());
                    if (layout != null) hintBox = new HintBox(layout.x(), layout.y(), layout.width(), layout.height(), layout.below(), body[0], layout.lineHeight(), layout.lines());
                } finally {
                    matrices.pop();
                }
            }
            if (selection != null) {
                boolean other = !selection.selected();
                List<Op> otherNormal = new ArrayList<>(), otherHover = new ArrayList<>();
                target = otherNormal;
                alternate = false;
                widget.pointerPaint(this, fragment, false, other).replay(replay, x, y);
                target = otherHover;
                alternate = true;
                widget.pointerPaint(this, fragment, true, other).replay(replay, x, y);
                Clip rowBounds = mapped(selection.bounds().offset(x - widget.getX(), y - widget.getY()));
                row = new SelectionRow(selection.area(), selection.order(), rowBounds, selection.selected(), selection.baseline(), otherNormal, otherHover,
                        pairPaint(otherNormal, otherHover, widget.pointerColors(false, other), widget.pointerColors(true, other)));
            }
        } finally {
            target = parent;
            alternate = false;
            pointerPaintDepth--;
        }
        Motion timing = Config.animationsEnabled ? new Motion(Config.globalMovementSpeed, Config.colorTransitionSpeed, Config.globalExpandSpeed, hintBox) : new Motion(0, 0, 0, hintBox);
        parent.add(new Interaction(Math.toIntExact(fragment.id()), hit, widget.hintDelay, normal, hover, hint, timing,
                pairPaint(normal, hover, widget.pointerColors(false), widget.pointerColors(true)), row));
        if (widget == menuClose && widget.isActive() && widget.isVisible()) menuCloseHit = hit;
        if (widget == menuFiles && widget.isActive() && widget.isVisible()) {
            menuFilesHit = hit;
            PointerColors hot = widget.pointerColors(true);
            Region icon = assets.image(PENDING_FOLDER);
            if (hot != null && icon != null) menuPending = new SunscreenFrame.MenuPending(icon.x(), icon.y(), icon.width(), icon.height(), hot.background());
        }
    }

    private static List<PaintPair> pairPaint(List<Op> normal, List<Op> hover, PointerColors idle, PointerColors hot) {
        List<PaintPair> pairs = new ArrayList<>();
        int next = 0;
        for (int i = 0; i < normal.size() && next < hover.size(); i++) {
            Op entry = normal.get(i);
            if (entry instanceof Interaction child) {
                next = Math.min(hover.size(), next + plainSize(child.normal()));
                continue;
            }
            if (!(entry instanceof Quad a)) continue;
            for (int j = next; j < Math.min(next + 24, hover.size()); j++) {
                if (!(hover.get(j) instanceof Quad b) || !matchesPaint(a, b)) continue;
                pairs.add(new PaintPair(i, j, colorRole(a.color(), b.color(), idle, hot), colorRole(a.endColor(), b.endColor(), idle, hot)));
                next = j + 1;
                break;
            }
        }
        return pairs;
    }

    private static int plainSize(List<Op> operations) {
        int count = 0;
        for (Op op : operations) count += op instanceof Interaction child ? plainSize(child.normal()) : 1;
        return count;
    }

    private static boolean matchesPaint(Quad a, Quad b) {
        Geometry x = a.geometry(), y = b.geometry();
        boolean expandingGradient = a.kind() == Kind.GRADIENT_X && (a.color() | a.endColor()) >>> 24 == 0
                && x.x() == y.x() && x.edgeXX() > 0 && y.edgeXX() > x.edgeXX() && x.edgeXY() == 0 && x.edgeYX() == 0;
        return a.kind() != Kind.CORNER_GRADIENT && a.kind() == b.kind() && a.page() == b.page() && a.u() == b.u() && a.v() == b.v()
                && a.uWidth() == b.uWidth() && a.vHeight() == b.vHeight()
                && Math.abs(x.x() - y.x()) <= 2.01f && Math.abs(x.y() - y.y()) <= 4.01f
                && (x.edgeXX() == y.edgeXX() || expandingGradient) && x.edgeXY() == y.edgeXY() && x.edgeYX() == y.edgeYX() && x.edgeYY() == y.edgeYY();
    }

    private static ColorRole colorRole(int a, int b, PointerColors idle, PointerColors hot) {
        if (a == b || idle == null || hot == null) return ColorRole.FIXED;
        if (matchesColor(a, b, idle.text(), hot.text()) || matchesColor(a, b, shadow(idle.text()), shadow(hot.text()))) return ColorRole.TEXT;
        if (matchesColor(a, b, idle.border(), hot.border()) || matchesColor(a, b, idle.outer(), hot.outer())) return ColorRole.BORDER;
        if (matchesColor(a, b, idle.background(), hot.background()) || matchesColor(a, b, idle.bottom(), hot.bottom())) return ColorRole.SURFACE;
        if (((a ^ b) & 0xFFFFFF) == 0 && (a >>> 24 == 0 || b >>> 24 == 0)) return ColorRole.TEXT;
        return ColorRole.FIXED;
    }

    private static boolean matchesColor(int a, int b, int idle, int hot) {
        return ((a ^ idle) & 0x00ffffff) == 0 && ((b ^ hot) & 0x00ffffff) == 0;
    }

    private static int shadow(int color) { return color & 0xff000000 | (color & 0xfcfcfc) >> 2; }

    private Clip mapped(ClipRect bounds) {
        Geometry quad = matrices.quad((float) bounds.left(), (float) bounds.top(), (float) (bounds.right() - bounds.left()), (float) (bounds.bottom() - bounds.top()), 0);
        return new Clip(left(quad), top(quad), right(quad), bottom(quad));
    }

    @Override
    public void drawAreaSelection(PaintFragment.NativeDraw.AreaSelection selection) {
        Clip box = mapped(selection.viewport());
        float scale = (float) ((box.bottom() - box.top()) / Math.max(1, selection.viewport().bottom() - selection.viewport().top()));
        Geometry start = matrices.quad(selection.startX(), selection.startY(), 0, 0, 0);
        Geometry current = matrices.quad(selection.currentX(), selection.currentY(), 0, 0, 0);
        boolean interactive = selection.interactive() && (modal == null || ScreenManager.getInstance().getRenderingScreen() == modal);
        target.add(new SunscreenFrame.AreaSelection(selection.identity(), box, selection.scrollbar() == null ? null : mapped(selection.scrollbar()),
                selection.offset() * scale, interactive, selection.linked(), selection.threshold() * scale, selection.fill(), selection.border(),
                selection.prepared(), selection.active(), start.x(), start.y(), selection.startContentY() * scale, current.x(), current.y(), selection.mode(), selection.lastSelectedIndex()));
    }

    @Override
    public void drawTextRange(PaintFragment.NativeDraw.TextRange range) {
        ClipRect bounds = range.viewport();
        Geometry area = matrices.quad((float) bounds.left(), (float) bounds.top(), (float) (bounds.right() - bounds.left()), (float) (bounds.bottom() - bounds.top()), 0);
        Clip current = scissor.clip();
        Clip hit = new Clip(Math.max(current.left(), left(area)), Math.max(current.top(), top(area)),
                Math.min(current.right(), right(area)), Math.min(current.bottom(), bottom(area)));
        if (hit.right() <= hit.left() || hit.bottom() <= hit.top()) return;
        Geometry origin = matrices.quad(range.originX(), range.originY(), range.cellWidth(), range.lineHeight(), 0);
        Geometry paint = matrices.quad(range.originX(), range.paintY(), 0, 0, 0);
        List<Float> stops = range.stops().isEmpty() ? List.of() : range.stops().stream().map(x -> matrices.quad(x, range.originY(), 0, 0, 0).x()).toList();
        List<SunscreenFrame.TextRow> rows = range.rows().stream().map(row -> {
            Geometry position = matrices.quad(row.x(), row.y(), row.step(), 0, 0);
            List<Float> columns = row.stops().stream().map(x -> matrices.quad(x, row.y(), 0, 0, 0).x()).toList();
            return new SunscreenFrame.TextRow(row.row(), position.x(), position.y(), row.firstColumn(), row.lastColumn(), position.edgeXX(), columns);
        }).toList();
        boolean interactive = range.interactive() && (modal == null || ScreenManager.getInstance().getRenderingScreen() == modal);
        target.add(new SunscreenFrame.TextRange(range.identity(), hit, origin.x(), origin.y(), paint.y(), origin.edgeXX(), origin.edgeYY(),
                range.columns(), range.minRow(), range.maxRow(), range.anchorColumn(), range.anchorRow(), range.focusColumn(), range.focusRow(),
                range.firstColumn(), stops, interactive, rows));
    }

    @Override
    public void drawCaret(PaintFragment.NativeDraw.Caret caret) {
        Geometry position = matrices.quad(caret.x(), caret.y(), 1, caret.height(), 0);
        target.add(new SunscreenFrame.Caret(caret.identity(), caret.reset(), scissor.clip(), position.x(), position.y(), position.edgeYY(), caret.color(), caret.animated()));
    }

    private boolean allowsPointer(Widget widget) {
        return (modal == null || widget.paintOwner() == modal) && (widget.paintOwner() == null || widget.paintOwner().interactive());
    }

    @Override
    public void drawScrollbar(PaintFragment.NativeDraw.Scrollbar bar) {
        Integer owner = scrollOwners.get(bar.owner());
        if (owner == null || alternate || scrollMargin != 0) {
            IDrawContext.super.drawScrollbar(bar);
            return;
        }
        ClipRect bounds = bar.track();
        float trackWidth = (float) (bounds.right() - bounds.left()), trackHeight = (float) (bounds.bottom() - bounds.top());
        Geometry track = matrices.quad((float) bounds.left(), (float) bounds.top(), trackWidth, trackHeight, 0);
        Geometry thumb = matrices.quad(bar.x(), bar.y() + bar.residual(), bar.width(), bar.height(), 0);
        List<Op> parent = target;
        List<Op> paint = new ArrayList<>();
        try {
            target = paint;
            IDrawContext.super.drawScrollbar(bar);
        } finally {
            target = parent;
        }
        float scale = bar.horizontal() ? track.edgeXX() / Math.max(1f, trackWidth) : track.edgeYY() / Math.max(1f, trackHeight);
        float start = bar.horizontal() ? left(thumb) : top(thumb);
        float size = bar.horizontal() ? right(thumb) - start : bottom(thumb) - start;
        float dragAnchor = Float.isFinite(bar.dragAnchor())
                ? top(matrices.quad(bar.x(), bar.dragAnchor(), 1, 1, 0)) : Float.NaN;
        parent.add(new SunscreenFrame.Scrollbar(owner, new Clip(left(track), top(track), right(track), bottom(track)),
                start, size, bar.maximum() * scale, dragAnchor, bar.dragOffset() * scale, paint));
    }

    private void scroll(PaintFragment fragment, IControlledScroll owner, int x, int y, IDrawContext replay) {
        Widget widget = fragment.widget();
        boolean horizontal = fragment.horizontalScroll();
        ClipRect bounds = horizontal ? owner.scrollViewportBounds() : owner.presentationScrollBounds();
        float left = (float) bounds.left() + x - widget.getX();
        float top = (float) bounds.top() + y - widget.getY();
        Geometry area = matrices.quad(left, top, (float) (bounds.right() - bounds.left()), (float) (bounds.bottom() - bounds.top()), 0);
        Clip parentClip = scissor.clip();
        Clip hit = new Clip(Math.max(parentClip.left(), left(area)), Math.max(parentClip.top(), top(area)),
                Math.min(parentClip.right(), right(area)), Math.min(parentClip.bottom(), bottom(area)));
        if (hit.right() <= hit.left() || hit.bottom() <= hit.top()) return;
        float scale = horizontal ? area.edgeXX() / Math.max(1f, (float) (bounds.right() - bounds.left()))
                : area.edgeYY() / Math.max(1f, (float) (bounds.bottom() - bounds.top()));
        int margin = owner.scrollOverscan();
        boolean available = !alternate && (horizontal || scrollMargin == 0) && scale > 0 && allowsPointer(widget);
        Scissor previousClip = scissor;
        List<Op> parent = target;
        List<Op> content = available ? new ArrayList<>() : target;
        int previousMargin = scrollMargin;
        try {
            target = content;
            if (horizontal) {
                float xMargin = available ? margin * scale : 0f;
                scissor = new Scissor(new Clip(hit.left() - xMargin, parentClip.top(), hit.right() + xMargin, parentClip.bottom()), null);
            } else {
                scrollMargin = available ? margin : 0;
                scissor = new Scissor(new Clip(hit.left(), hit.top() - scrollMargin * scale, hit.right(), hit.bottom() + scrollMargin * scale), null);
            }
            fragment.replay(replay, x, y);
        } finally {
            scissor = previousClip;
            target = parent;
            scrollMargin = previousMargin;
        }
        if (available) {
            ScrollController controller = horizontal ? owner.horizontalScrollController() : owner.scrollController();
            float offset = controller.offset(), targetOffset = controller.target();
            float minimum = Math.max(0, offset - margin);
            float maximum = Math.min(controller.maximum(), offset + margin);
            int identity = Math.toIntExact(fragment.id());
            scrollOwners.put(controller, identity);
            parent.add(new Scroll(identity, hit, offset * scale, targetOffset * scale,
                    Math.min(offset, minimum) * scale, Math.max(offset, maximum) * scale, owner.wheelStep() * scale,
                    owner.presentationScrollSpeed(), owner.presentationVerticalWheelWithShift(), horizontal, controller.maximum() * scale, content));
        }
    }

    int width() { return width; }
    int height() { return height; }

    void mesh(SunscreenMesh mesh) {
        target.add(mesh.placed(matrices.quad(0, 0, 1, 1, 0), scissor.clip(), opacity.value()));
    }

    private void model(boolean animate, Consumer<MinecraftRenderer> action) {
        if (animate) FrameSchedule.animate();
        assets.models().draw(this, width, height, action);
    }

    @Override
    public void drawItem(Object item, int x, int y, int z) {
        if (item instanceof Identifier id) drawPixelArt(id, x, y, 16, 16);
        else if (item instanceof ImageAsset image) drawImageAsset(image, x, y, 16, 16, true);
        else model(false, renderer -> renderer.drawItem(item, x, y, z));
    }

    @Override
    public void drawItemPreview(Object item, int x, int y, int z, float scale, float rotationX, float rotationY, boolean paused) {
        model(!paused, renderer -> renderer.items().drawItemPreview(item, x, y, z, scale, rotationX, rotationY));
    }

    @Override
    public void drawEntity(Object entity, int x, int y, int z, int size) {
        model(true, renderer -> renderer.drawEntity(entity, x, y, z, size));
    }

    @Override
    public void drawPlayer(Object player, int x, int y, int z, int size) {
        model(true, renderer -> renderer.entities().drawPlayer(player, x, y, z, size));
    }

    @Override
    public void drawEntityPreview(Object entity, int x, int y, int z, int size, float yaw, float pitch, boolean paused) {
        model(!paused, renderer -> renderer.entities().drawEntityPreview(entity, x, y, z, size, yaw, pitch, paused));
    }

    @Override
    public void drawPlayerPreview(Object player, int x, int y, int z, int size, float yaw, float pitch, boolean paused) {
        model(!paused, renderer -> renderer.entities().drawPlayerPreview(player, x, y, z, size, yaw, pitch, paused));
    }

    @Override
    public void drawEntityRelativeMousePreview(Object entity, int x, int y, int z, int size, float mx, float my, boolean paused) {
        model(!paused, renderer -> renderer.entities().drawEntityRelativeMousePreview(entity, x, y, z, size, mx, my, paused));
    }

    @Override
    public void drawPlayerRelativeMousePreview(Object player, int x, int y, int z, int size, float mx, float my, boolean paused) {
        model(!paused, renderer -> renderer.entities().drawPlayerRelativeMousePreview(player, x, y, z, size, mx, my, paused));
    }

    @Override
    public void drawTrackedModel(MinecraftRenderEntity entity, ModelPointer view) {
        Geometry pose = matrices.quad(0, 0, 1, 1, 0);
        if (entity.animation() != null || pose.edgeXY() != 0 || pose.edgeYX() != 0 || pose.edgeXX() <= 0 || pose.edgeYY() <= 0
                || modal != null && modal != ScreenManager.getInstance().getRenderingScreen()) {
            IDrawContext.super.drawTrackedModel(entity, view);
            return;
        }
        if (!Float.isFinite(view.size()) || view.size() <= 0) return;
        if (!view.paused()) FrameSchedule.animate();
        float scale = view.size() / 128f;
        var orbit = new SunscreenModels.Orbit((view.anchorX() - view.x()) / scale, (view.anchorY() - view.y()) / scale);
        matrices.push();
        try {
            matrices.translate(view.x(), view.y(), 0);
            matrices.scale(scale, scale, 1);
            assets.models().draw(this, width, height, orbit,
                    renderer -> renderer.entities().drawOrbitPreview(entity, 0, 0, view.z(), 128, view.paused(), orbit::distance));
        } finally {
            matrices.pop();
        }
    }

    @Override
    public void drawMinecraftScene(MinecraftScene scene, int x, int y, int width, int height) {
        model(true, renderer -> renderer.drawScene(scene, x, y, width, height));
    }

    @Override
    public void drawModelPreview(Runnable draw) {
        model(true, renderer -> draw.run());
    }

    @Override public IMatrixStack getMatrices() { return matrices; }
    @Override public float imageOpacity() { return opacity.value(); }
    @Override public int imageOpacityDepth() { return opacity.depth(); }
    @Override public void pushImageOpacity(float alpha) { opacity.push(alpha); }
    @Override public void popImageOpacity() { opacity.pop(); }
    @Override public boolean scissorFollowsMatrices() { return true; }
    @Override public void pushScissorState() { savedScissors.push(scissor); }
    @Override public void popScissorState() { scissor = savedScissors.pop(); }
    @Override public void clearScissor() { scissor = viewport; }

    @Override
    public void enableScissor(float x1, float y1, float x2, float y2) {
        Geometry box = matrices.quad(x1, y1, x2 - x1, y2 - y1, 0);
        Clip parent = scissor.clip();
        float left = Math.max(parent.left(), left(box));
        float top = Math.max(parent.top(), top(box));
        float right = Math.max(left, Math.min(parent.right(), right(box)));
        float bottom = Math.max(top, Math.min(parent.bottom(), bottom(box)));
        scissor = new Scissor(new Clip(left, top, right, bottom), scissor);
    }

    @Override
    public void disableScissor() {
        if (scissor.parent() != null) scissor = scissor.parent();
    }

    @Override
    public boolean scissorsContains(int x, int y) {
        Clip clip = scissor.clip();
        return x >= clip.left() && y >= clip.top() && x < clip.right() && y < clip.bottom();
    }

    @Override
    public ClipRect visibleBounds() {
        return matrices.localBounds(scissor.clip());
    }

    @Override
    public void drawCursorOverlay(Runnable draw) {
        List<Op> previous = target;
        target = overlays;
        matrices.push();
        pushScissorState();
        try {
            draw.run();
        } finally {
            popScissorState();
            matrices.pop();
            target = previous;
        }
    }

    @Override public boolean advanceRenderLayer() { return true; }
    @Override public boolean canSkipLayer() { return true; }

    @Override
    public void fill(int x1, int y1, int x2, int y2, int argb) {
        shape(Kind.FILL, x1, y1, (float) x2 - x1, (float) y2 - y1, argb, argb, 0);
    }

    @Override
    public void fillGradient(int x1, int y1, int x2, int y2, int color1, int color2) {
        fillGradient(x1, y1, x2, y2, color1, color2, false);
    }

    @Override
    public void fillGradient(int x1, int y1, int x2, int y2, int color1, int color2, boolean horizontal) {
        shape(horizontal ? Kind.GRADIENT_X : Kind.GRADIENT_Y, x1, y1, (float) x2 - x1, (float) y2 - y1, color1, color2, 0);
    }

    @Override
    public void fillRoundedRectWithBorders(int x, int y, int width, int height, float radius, int fill, int border, int outer) {
        if (width <= 0 || height <= 0) return;
        shape(Kind.ROUNDED, x - 1f, y - 1f, width + 2f, height + 2f, outer, outer, radius + 1);
        shape(Kind.ROUNDED, x, y, width, height, border, border, radius);
        if (width > 2 && height > 2) shape(Kind.ROUNDED, x + 1f, y + 1f, width - 2f, height - 2f, fill, fill, radius - 1);
    }

    @Override
    public void drawAnimatedCornerGradient(float x, float y, float width, float height, int color) {
        if (width <= 0 || height <= 0) return;
        Geometry box = matrices.quad(x, y, width, height, 0);
        if (!visible(box)) return;
        target.add(new Quad(Kind.CORNER_GRADIENT, box, scissor.clip(), color & 0xFFFFFF | 0x60000000, 0, width, height, 0, 0, 0, 0, 0));
    }

    @Override
    public void drawInvertedRect(float x1, float y1, float x2, float y2) {
        shape(Kind.INVERT, x1, y1, x2 - x1, y2 - y1, -1, -1, 0);
    }

    private void shape(Kind kind, float x, float y, float width, float height, int color, int endColor, float radius) {
        if ((color | endColor) >>> 24 == 0 && !admitsTransparentPaint() || width == 0 || height == 0) return;
        Geometry geometry = matrices.quad(x, y, width, height, 0);
        if (!visible(geometry)) return;
        float normalized = Math.max(0, Math.min(radius, Math.min(Math.abs(width), Math.abs(height)) / 2));
        target.add(new Quad(kind, geometry, scissor.clip(), color, endColor, normalized / width, normalized / height, 0, 0, 0, 0, 0));
    }

    private boolean visible(Geometry geometry) {
        Clip clip = scissor.clip();
        return clip.right() > clip.left() && clip.bottom() > clip.top() && right(geometry) > clip.left() && left(geometry) < clip.right()
                && bottom(geometry) > clip.top() && top(geometry) < clip.bottom();
    }

    private static float left(Geometry g) { return g.x() + Math.min(0, g.edgeXX()) + Math.min(0, g.edgeYX()); }
    private static float right(Geometry g) { return g.x() + Math.max(0, g.edgeXX()) + Math.max(0, g.edgeYX()); }
    private static float top(Geometry g) { return g.y() + Math.min(0, g.edgeXY()) + Math.min(0, g.edgeYY()); }
    private static float bottom(Geometry g) { return g.y() + Math.max(0, g.edgeXY()) + Math.max(0, g.edgeYY()); }

    @Override
    public void drawText(String value, int x, int y, int color, boolean shadow) {
        text.draw(this, value, x, y, color, shadow);
    }

    @Override
    public void drawStyledText(Object value, int x, int y, int color, boolean shadow) {
        text.drawStyled(this, value, x, y, color, shadow);
    }

    void obfuscated(List<Glyph> choices, float x, float y, int tint, int seed, int style) {
        GlyphOptions options = glyphOptions.computeIfAbsent(choices, this::glyphOptions);
        Clip bounds = options.bounds();
        Geometry box = matrices.quad(x + bounds.left(), y + bounds.top(), bounds.right() - bounds.left(), bounds.bottom() - bounds.top(), 0);
        if (options.choices().isEmpty() || !visible(box)) return;
        Quad surface = new Quad(Kind.OBFUSCATED, box, scissor.clip(), tint, tint, 0, 0, 0, 0, 0, 0, 0);
        target.add(new ObfuscatedGlyph(surface, options, seed, style));
    }

    private GlyphOptions glyphOptions(List<Glyph> glyphs) {
        List<GlyphOption> choices = new ArrayList<>();
        float left = 0, top = 0, right = 0, bottom = 0;
        for (Glyph glyph : glyphs) {
            Region region = assets.glyph(glyph);
            if (region == null || glyph.width() <= 0 || glyph.height() <= 0) continue;
            choices.add(new GlyphOption(region.x(), region.y(), region.width(), region.height(), glyph.width(), glyph.height(), glyph.top(), glyph.boldOffset()));
            left = Math.min(left, -glyph.height() * 0.125f);
            right = Math.max(right, glyph.width() + glyph.height() * 0.125f + 2 * glyph.boldOffset());
            top = Math.min(top, glyph.top());
            bottom = Math.max(bottom, glyph.top() + glyph.height() + glyph.boldOffset());
        }
        return new GlyphOptions(choices, new Clip(left, top, right, bottom));
    }

    void glyph(Region region, float x, float y, float width, float height, int argb, boolean italic) {
        float slant = italic ? height * 0.25f : 0;
        sprite(region, matrices.quad(x + slant * 0.5f, y, width, height, -slant), 0, 0, region.width(), region.height(), true, argb);
    }

    @Override public boolean imageReady(Identifier id) { return assets.ready(id); }
    @Override public boolean imageReady(ImageAsset image) { return assets.ready(image); }

    @Override
    public void drawBufferedImage(Identifier id, float x, float y, float width, float height) {
        drawImage(id, DrawImageOptions.smooth(x, y, width, height));
    }

    @Override
    public void drawPixelArt(Identifier id, float x, float y, float width, float height) {
        drawImage(id, DrawImageOptions.pixelated(x, y, width, height));
    }

    @Override
    public boolean drawImageAsset(ImageAsset image, float x, float y, float width, float height, boolean pixelated) {
        Region region = assets.image(image);
        if (region == null) return false;
        sprite(region, matrices.quad(x, y, width, height, 0), 0, 0, region.width(), region.height(), pixelated, opacity.apply(-1));
        return true;
    }

    @Override
    public void drawImage(Identifier id, DrawImageOptions options) {
        Region region = assets.image(id);
        if (region == null) return;
        Geometry geometry = matrices.quad(options.x(), options.y(), options.width(), options.height(), 0);
        sprite(region, geometry, 0, 0, region.width(), region.height(), options.pixelated(), tint(options.alpha(), -1));
    }

    @Override
    public void drawImageRegion(Identifier id, float x, float y, float width, float height, float sx, float sy, float sw, float sh, boolean pixelated, float alpha) {
        drawImageRegion(id, x, y, width, height, sx, sy, sw, sh, pixelated, alpha, -1);
    }

    @Override
    public void drawImageRegion(Identifier id, float x, float y, float width, float height, float sx, float sy, float sw, float sh, boolean pixelated, float alpha, int tint) {
        Region region = assets.image(id);
        if (region != null) imageRegion(region, x, y, width, height, sx, sy, sw, sh, region.sourceWidth(), region.sourceHeight(), pixelated, tint(alpha, tint));
    }

    @Override
    public void drawTiledImageRegion(Identifier id, float x, float y, float width, float height, int sx, int sy, int sw, int sh, boolean pixelated, float alpha, int visibleRegions) {
        Geometry geometry = matrices.quad(x, y, width, height, 0);
        if (!visible(geometry) || alpha <= 0) return;
        Region region = assets.imageRegion(id, sx, sy, sw, sh, visibleRegions);
        if (region != null) sprite(region, geometry, 0, 0, region.width(), region.height(), pixelated, tint(alpha, -1));
    }

    @Override
    public boolean drawNativeTexture(Object texture, float x, float y, float width, float height, float u, float v, float sw, float sh, float tw, float th) {
        return drawNativeTexture(texture, x, y, width, height, u, v, sw, sh, tw, th, -1);
    }

    @Override
    public boolean drawNativeTexture(Object texture, float x, float y, float width, float height, float u, float v, float sw, float sh, float tw, float th, int color) {
        Region region = texture instanceof Identifier id ? assets.image(id) : texture instanceof ImageAsset image ? assets.image(image) : null;
        if (region == null) return false;
        imageRegion(region, x, y, width, height, u, v, sw, sh, tw, th, true, opacity.apply(color));
        return true;
    }

    private int tint(float alpha, int tint) {
        return Math.round(opacity.apply(alpha) * 255) << 24 | tint & 0xFFFFFF;
    }

    private void imageRegion(Region region, float x, float y, float width, float height, float sx, float sy, float sw, float sh, float tw, float th, boolean pixelated, int color) {
        if (tw <= 0 || th <= 0 || sw <= 0 || sh <= 0) return;
        float u = Math.max(0, sx), v = Math.max(0, sy);
        float right = Math.min(tw, sx + sw), bottom = Math.min(th, sy + sh);
        if (right <= u || bottom <= v) return;
        Geometry geometry = matrices.quad(x + (u - sx) * width / sw, y + (v - sy) * height / sh, width * (right - u) / sw, height * (bottom - v) / sh, 0);
        float us = region.width() / tw, vs = region.height() / th;
        sprite(region, geometry, u * us, v * vs, (right - u) * us, (bottom - v) * vs, pixelated, color);
    }

    private void sprite(Region region, Geometry geometry, float u, float v, float uWidth, float vHeight, boolean pixelated, int color) {
        if (color >>> 24 == 0 && !admitsTransparentPaint() || !visible(geometry)) return;
        target.add(new Quad(pixelated ? Kind.SPRITE : Kind.SPRITE_LINEAR, geometry, scissor.clip(), color, color, 0, 0,
                region.page(), region.x() + u, region.y() + v, uWidth, vHeight));
    }

    boolean admitsTransparentPaint() { return pointerPaintDepth > 0; }

    @Override
    public void drawMinecraftTooltip(MinecraftTooltip tooltip, int mouseX, int mouseY, int screenWidth, int screenHeight) {
        if (tooltip == null || tooltip.isEmpty()) return;
        drawCursorOverlay(() -> {
            List<MinecraftTooltipText.Line> lines = new ArrayList<>(tooltip.lines().size());
            int width = 0, height = 0;
            for (var entry : tooltip.lines()) {
                boolean lore = !lines.isEmpty();
                MinecraftTooltipText.Line line = MinecraftTooltipText.line(entry.component(), lore ? 0xFFAAAAAA : -1, lore);
                lines.add(line);
                width = Math.max(width, line.width());
                height += Math.max(line.height(), !lore && tooltip.lines().size() > 1 ? 12 : 10);
            }
            width = Math.min(240, width);
            height = Math.max(9, height - 1);
            int x = mouseX + 12, y = mouseY - 12;
            if (x + width + 6 > screenWidth) x = Math.max(4, mouseX - width - 16);
            if (y + height + 6 > screenHeight) y = Math.max(4, screenHeight - height - 6);
            clearScissor();
            fill(x - 3, y - 3, x + width + 3, y + height + 3, 0xF0100010);
            fillGradient(x - 3, y - 2, x - 2, y + height + 2, 0x505000FF, 0x5028007F);
            fillGradient(x + width + 2, y - 2, x + width + 3, y + height + 2, 0x505000FF, 0x5028007F);
            fill(x - 2, y - 3, x + width + 2, y - 2, 0x505000FF);
            fill(x - 2, y + height + 2, x + width + 2, y + height + 3, 0x5028007F);
            enableScissor(x - 2, y - 4, x + width + 2, y + height + 2);
            for (int i = 0; i < lines.size(); i++) {
                MinecraftTooltipText.Line line = lines.get(i);
                line.draw(this, x, y);
                y += Math.max(line.height(), i == 0 && lines.size() > 1 ? 12 : 10);
            }
        });
    }
}
