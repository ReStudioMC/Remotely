package redxax.oxy.remotely.agent.ui;

import redxax.oxy.remotely.data.flow.ReSyncResourceType;
import restudio.rescreen.config.Config;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.platform.input.ReScrollEvent;
import restudio.rescreen.ui.core.Widget;
import restudio.rescreen.ui.core.WidgetCleanup;
import restudio.rescreen.ui.core.WidgetComposite;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.util.Identifier;

import java.util.List;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.function.BooleanSupplier;

public interface AgentEmbeds {
    AgentEmbeds CARDS = (screen, embed) -> {
        Slot slot = new Slot();
        MountableButtonWidget card = card(embed.label().isBlank() ? embed.kind() : embed.label(), icon(embed.kind()), "This Content Is Unavailable. Check The Server And Content Type");
        card.setActive(false);
        slot.unresolved(true);
        slot.show(card);
        return slot;
    };

    Slot create(ReScreen screen, AgentEmbed embed);

    static boolean reSync(String kind) {
        ReSyncResourceType type = ReSyncResourceType.byTypeId(kind.replace('-', '_'));
        return kind.equals("resync") || type != null && type.enabled() && type != ReSyncResourceType.PROJECT_METADATA;
    }

    static String icon(String kind) {
        if (ReSyncResourceType.byTypeId(kind.replace('-', '_')) != null || kind.equals("resync")) return "ReSync.png";
        return switch (kind) {
            case "player" -> "steve.png";
            case "resource", "plugin", "mod" -> "resources.png";
            case "server", "instance" -> "server.png";
            case "file" -> "file.png";
            case "folder" -> "folder.png";
            case "flow", "function", "command" -> "ReSync.png";
            case "backup" -> "backup.png";
            case "schedule" -> "history.png";
            case "java", "runtime" -> "java.png";
            case "rewind" -> "Rewind.png";
            case "job" -> "terminal.png";
            case "network" -> "reverse.png";
            case "world", "worldgen" -> "minecraft.png";
            default -> "restudio.png";
        };
    }

    static MountableButtonWidget card(String title, String icon, String detail) {
        MountableButtonWidget card = new MountableButtonWidget.Builder(title).description(detail).iconPath(icon).build();
        card.setHeight(30);
        card.setEnableHoverColors(true);
        card.setCursorHoverReactive(false);
        card.entranceAnimationEnabled = false;
        card.setAnimateLayout(false);
        card.setAnimateElevation(false);
        card.setCollaborationEnabled(false);
        return card;
    }

    final class Slot extends AnimatedWidget implements WidgetComposite, WidgetCleanup {
        private AnimatedWidget child;
        private List<Widget> children = List.of();
        private final Set<Widget> styled = Collections.newSetFromMap(new IdentityHashMap<>());
        private Runnable ticker = () -> {};
        private Runnable release = () -> {};
        private boolean retired;
        private boolean stale;
        private boolean unresolved;
        private BooleanSupplier current = () -> true;

        public Slot() {
            super(0, 0, 200, 30, "");
            transparent = true;
            entranceAnimationEnabled = false;
            setAnimateLayout(false);
            setAnimateElevation(false);
            setEnableHoverColors(false);
            setCursorHoverReactive(false);
        }

        public AnimatedWidget child() { return child; }
        boolean unresolved() { return unresolved; }
        void unresolved(boolean value) { unresolved = value; }
        public void current(BooleanSupplier value) {
            BooleanSupplier previous = current;
            current = () -> previous.getAsBoolean() && value.getAsBoolean();
        }
        boolean available() { return !retired && !stale && current.getAsBoolean(); }
        public void ticker(Runnable value) { ticker = value; }
        public void release(Runnable value) { release = value; }

        public void show(AnimatedWidget next) {
            if (child == next || retired) return;
            child = next;
            child.entranceAnimationEnabled = false;
            child.setAnimateLayout(false);
            child.setCollaborationEnabled(false);
            children = List.of(child);
            styled.clear();
            style(child);
            place(getX(), getY(), getWidth());
        }

        private void style(Widget widget) {
            if (styled.add(widget) && widget instanceof AnimatedWidget animated) {
                animated.setAnimateElevation(false);
                animated.setEnableHoverColors(true);
            }
            if (widget instanceof WidgetComposite composite) for (Widget nested : composite.getChildWidgets()) style(nested);
        }

        public void place(int x, int y, int width) {
            setPosition(x, y);
            setWidth(width);
            if (child == null) return;
            if (child instanceof Slot slot) slot.place(x, y, width);
            else {
                child.setPosition(x, y);
                child.setWidth(width);
            }
            if (getHeight() != child.getHeight()) setHeight(child.getHeight());
        }

        @Override public void setScissorRegion(int left, int top, int right, int bottom) {
            super.setScissorRegion(left, top, right, bottom);
            if (child != null) child.setScissorRegion(left, top, right, bottom);
        }

        @Override public void tick() {
            super.tick();
            if (retired) return;
            if (!stale && !current.getAsBoolean()) {
                stale = true;
                release.run();
                release = () -> {};
                ticker = () -> {};
                if (child != null) WidgetCleanup.cleanup(child);
                child = card("Content Unavailable", "Regen.png", "Waiting For The Server Connection");
                child.setActive(false);
                children = List.of(child);
                place(getX(), getY(), getWidth());
            }
            ticker.run();
            if (child == null) return;
            child.tick();
            style(child);
            if (getHeight() != child.getHeight()) setHeight(child.getHeight());
        }

        @Override protected void drawContent(IDrawContext context, int mouseX, int mouseY) {
            if (child != null) child.renderPrepared(context, mouseX, mouseY, Config.deltaTime);
        }

        @Override public void renderHintOverlay(IDrawContext context) {
            if (child != null) child.renderHintOverlay(context);
        }

        @Override public List<Widget> getChildWidgets() { return children; }
        @Override public boolean mouseClicked(ReMouseEvent event) { return available() && child != null && child.isMouseOver(event.x(), event.y()) && Widget.dispatchMouseClicked(child, event); }
        @Override public boolean mouseReleased(ReMouseEvent event) { return child != null && child.mouseReleased(event); }
        @Override public boolean mouseDragged(ReMouseEvent event) { return available() && child != null && child.mouseDragged(event); }
        @Override public boolean mouseScrolled(ReScrollEvent event) { return available() && child != null && child.isMouseOver(event.x(), event.y()) && child.mouseScrolled(event); }
        @Override public void mouseMoved(ReMouseEvent event) { if (child != null) child.mouseMoved(event); }

        @Override public void cleanup() {
            if (retired) return;
            retired = true;
            release.run();
            if (child != null) WidgetCleanup.cleanup(child);
            child = null;
            children = List.of();
            styled.clear();
        }
    }
}
