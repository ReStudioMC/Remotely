package redxax.oxy.remotely.util;

import net.minecraft.client.gui.components.AbstractButton;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.network.chat.Component;
//#if MC >= 1.19.4
import net.minecraft.network.chat.contents.TranslatableContents;
//#endif
import redxax.oxy.remotely.DesktopRemotelyPaths;
import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.adapters.ICustomWidgetHolder;
import redxax.oxy.remotely.mixin.accessor.ScreenAccessor;
import redxax.oxy.remotely.quickserver.QuickServerManager;
import restudio.rescreen.ui.core.Widget;
import restudio.rescreen.ui.widgets.AnimatedButton;
import restudio.rescreen.ui.widgets.SquareButtonWidget;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.WeakHashMap;
import java.util.function.Consumer;

import static redxax.oxy.remotely.config.Config.mainMenuStyle;

public final class ScreenInitHelper {
    private static final int MARGIN = 6;
    private static final int CLEARANCE = 3;
    private static final WeakHashMap<Screen, Menu> menus = new WeakHashMap<>();

    private ScreenInitHelper() { }

    public static void resetMenu(Screen screen) {
        Menu menu = menus.remove(screen);
        if (menu == null) return;
        for (Control control : menu.layout.controls) control.detach(screen);
    }

    public static void ensureMenuButtons(Screen screen) {
        if (!(screen instanceof TitleScreen || screen instanceof PauseScreen)) return;
        Menu menu = menus.get(screen);
        if (menu == null || !menu.style.equals(mainMenuStyle)) {
            resetMenu(screen);
            menu = createMenu(screen, mainMenuStyle);
            if (menu == null) return;
            menus.put(screen, menu);
        }
        menu.layout.update(screen);
    }

    static Layout statusLayout(AbstractButton button) {
        return new Layout(List.of(new Control(button, null, 200, 20)), 0, 5, true);
    }

    private static Menu createMenu(Screen screen, String style) {
        if (!(screen instanceof ICustomWidgetHolder)) return null;
        WeakReference<Screen> parent = new WeakReference<>(screen);
        List<Control> controls = new ArrayList<>();
        boolean minimal = "Minimal".equals(style);
        boolean vanilla = "Vanilla".equals(style);
        if (!minimal && !vanilla && !"Normal".equals(style)) return null;

        controls.add(control(style, parent, "Servers", "manager.png", minimal ? 18 : 50, ScreenInitHelper::openServerManagerScreen));
        Control terminal = control(style, parent, "Terminal", "terminal.png", minimal ? 18 : 50, ScreenInitHelper::openMultiTerminalScreen);
        Control explorer = control(style, parent, "File Explorer", "explorer.png", minimal ? 18 : 90, ScreenInitHelper::openFileExplorerScreen);
        controls.add(minimal ? terminal : explorer);
        controls.add(minimal ? explorer : terminal);
        if (screen instanceof PauseScreen && QuickServerManager.shouldShowGameButton()) {
            String label = QuickServerManager.isInQuickServer() ? "Terminal" : "Quick Server";
            controls.add(control(style, parent, label, "duplicate.png", minimal ? 18 : 100, QuickServerManager::activateGameButton));
        }
        return new Menu(style, new Layout(List.copyOf(controls), vanilla ? 0 : 1, minimal ? 4 : 5, false));
    }

    private static Control control(String style, WeakReference<Screen> parent, String label, String icon, int width, Consumer<Screen> action) {
        Runnable click = () -> {
            Screen screen = parent.get();
            if (screen != null) action.accept(screen);
        };
        return switch (style) {
            case "Minimal" -> new Control(null, new SquareButtonWidget.Builder().entranceAnimation(false).imagePath(icon).hint(label).onClick(click).build(), width, 18);
            case "Normal" -> new Control(null, new AnimatedButton.Builder().entranceAnimation(false).label(label).onClick(click).size(width, 18).build(), width, 18);
            default -> {
                //#if MC >= 1.19.4
                AbstractButton button = Button.builder(Component.literal(label), ignored -> click.run()).bounds(0, 0, width, 20).build();
                //#else
                //$$ AbstractButton button = new Button(0, 0, width, 20, Component.literal(label), ignored -> click.run());
                //#endif
                yield new Control(button, null, width, 20);
            }
        };
    }

    private record Menu(String style, Layout layout) { }

    private record Control(AbstractButton button, Widget widget, int width, int height) {
        boolean attach(Screen screen) {
            if (button != null) {
                if (screen.children().contains(button)) return false;
                ((ScreenAccessor) screen).remotely$addRenderableWidget(button);
            } else {
                ICustomWidgetHolder holder = (ICustomWidgetHolder) screen;
                if (holder.remotely$getWidgets().contains(widget)) return false;
                holder.remotely$addWidget(widget);
            }
            return true;
        }

        void detach(Screen screen) {
            if (button != null) ((ScreenAccessor) screen).remotely$removeWidget(button);
            else ((ICustomWidgetHolder) screen).remotely$getWidgets().remove(widget);
        }

        void place(Point position, int width) {
            if (button != null) {
                //#if MC26_4 >= 2
                //$$ button.setVisible(position != null);
                //#else
                button.visible = position != null;
                //#endif
                if (position == null) return;
                //#if MC >= 1.19.4
                button.setPosition(position.x, position.y);
                //#else
                //$$ button.x = position.x;
                //$$ button.y = position.y;
                //#endif
                button.setWidth(width);
            } else {
                widget.setVisible(position != null);
                if (position != null) widget.setPosition(position.x, position.y);
            }
        }
    }

    static final class Layout {
        private final List<Control> controls;
        private final int inset;
        private final int gap;
        private final boolean status;
        private List<Box> occupied = List.of();
        private int nativeCount;
        private int screenWidth = -1;
        private int screenHeight = -1;

        private Layout(List<Control> controls, int inset, int gap, boolean status) {
            this.controls = controls;
            this.inset = inset;
            this.gap = gap;
            this.status = status;
        }

        void update(Screen screen) {
            boolean attached = false;
            for (Control control : controls) attached |= control.attach(screen);
            if (!attached && screen.width == screenWidth && screen.height == screenHeight && matches(screen)) return;
            screenWidth = screen.width;
            screenHeight = screen.height;

            List<Box> nativeBounds = new ArrayList<>();
            Box anchor = null;
            Box fallback = null;
            boolean title = screen instanceof TitleScreen;
            for (Object child : screen.children()) {
                if (!(child instanceof AbstractWidget widget) || !obstacle(widget)) continue;
                Box bounds = Box.of(widget);
                nativeBounds.add(bounds);
                if (widget instanceof AbstractButton button && anchor == null && isAnchor(button, title)) anchor = bounds;
                if (bounds.height >= 18 && bounds.width >= 48 && (fallback == null || bounds.y > fallback.y)) fallback = bounds;
            }
            nativeCount = nativeBounds.size();
            if (title) nativeBounds.add(new Box(screen.width / 2 - 128, 30, 256, 51));
            occupied = nativeBounds;
            if (anchor == null) anchor = fallback;
            if (anchor == null) {
                for (Control control : controls) control.place(null, control.width);
                return;
            }

            int count = controls.size();
            int height = controls.get(0).height;
            int[] widths = new int[count];
            for (int i = 0; i < count; i++) widths[i] = status ? Math.min(controls.get(i).width, screenWidth - 2 * MARGIN) : controls.get(i).width;
            for (int columns = count; columns > 0; columns--) {
                int rowWidth = 0;
                int width = 0;
                for (int i = 0; i < count; i++) {
                    if (i % columns == 0) rowWidth = widths[i];
                    else rowWidth += gap + widths[i];
                    width = Math.max(width, rowWidth);
                }
                int rows = (count + columns - 1) / columns;
                Point origin = find(anchor, width, rows * (height + gap) - gap);
                if (origin == null) continue;
                int x = origin.x;
                for (int i = 0; i < count; i++) {
                    controls.get(i).place(new Point(x, origin.y + i / columns * (height + gap)), widths[i]);
                    x = (i + 1) % columns == 0 ? origin.x : x + widths[i] + gap;
                }
                return;
            }
            for (Control control : controls) control.place(null, control.width);
        }

        private boolean obstacle(AbstractWidget widget) {
            //#if MC26_4 >= 2
            //$$ if (!widget.isVisible() || widget.getWidth() <= 0 || widget.getHeight() <= 0) return false;
            //#else
            if (!widget.visible || widget.getWidth() <= 0 || widget.getHeight() <= 0) return false;
            //#endif
            for (Control control : controls) if (control.button == widget) return false;
            return true;
        }

        private boolean matches(Screen screen) {
            int index = 0;
            for (Object child : screen.children()) {
                if (!(child instanceof AbstractWidget widget) || !obstacle(widget)) continue;
                if (index >= nativeCount || !occupied.get(index++).matches(widget)) return false;
            }
            return index == nativeCount;
        }

        private Point find(Box anchor, int width, int height) {
            int maxX = screenWidth - MARGIN - width;
            int maxY = screenHeight - MARGIN - height;
            if (width <= 0 || maxX < MARGIN || maxY < MARGIN) return null;
            int alignedX = Math.max(MARGIN, Math.min(maxX, anchor.x + inset));
            int below = anchor.bottom() + gap;
            if (fits(alignedX, below, width, height)) return new Point(alignedX, below);

            List<Integer> candidatesX = new ArrayList<>(List.of(alignedX, MARGIN, maxX));
            List<Integer> candidatesY = new ArrayList<>(List.of(Math.max(MARGIN, Math.min(maxY, below)), MARGIN, maxY));
            for (Box box : occupied) {
                candidatesX.add(box.right() + CLEARANCE);
                candidatesX.add(box.x - CLEARANCE - width);
                candidatesY.add(box.bottom() + CLEARANCE);
                candidatesY.add(box.y - CLEARANCE - height);
            }
            Point best = null;
            int distance = Integer.MAX_VALUE;
            for (int y : candidatesY) {
                if (y < MARGIN || y > maxY) continue;
                for (int x : candidatesX) {
                    int score = Math.abs(x - alignedX) + Math.abs(y - below);
                    if (score >= distance || !fits(x, y, width, height)) continue;
                    best = new Point(x, y);
                    distance = score;
                }
            }
            return best;
        }

        private boolean fits(int x, int y, int width, int height) {
            int right = x + width;
            int bottom = y + height;
            if (x < MARGIN || y < MARGIN || right > screenWidth - MARGIN || bottom > screenHeight - MARGIN) return false;
            for (Box box : occupied) {
                if (x < box.right() + CLEARANCE && right + CLEARANCE > box.x && y < box.bottom() + CLEARANCE && bottom + CLEARANCE > box.y) return false;
            }
            return true;
        }
    }

    private static boolean isAnchor(AbstractButton button, boolean title) {
        String primary = title ? "menu.options" : "menu.returnToMenu";
        //#if MC >= 1.19.4
        if (button.getMessage().getContents() instanceof TranslatableContents contents) {
            return contents.getKey().equals(primary) || !title && contents.getKey().equals("menu.disconnect");
        }
        //#endif
        String text = button.getMessage().getString();
        return text.equals(I18n.get(primary)) || !title && text.equals(I18n.get("menu.disconnect"));
    }

    private record Point(int x, int y) { }

    private record Box(int x, int y, int width, int height) {
        static Box of(AbstractWidget widget) {
            //#if MC >= 1.19.4
            return new Box(widget.getX(), widget.getY(), widget.getWidth(), widget.getHeight());
            //#else
            //$$ return new Box(widget.x, widget.y, widget.getWidth(), widget.getHeight());
            //#endif
        }

        boolean matches(AbstractWidget widget) {
            //#if MC >= 1.19.4
            return x == widget.getX() && y == widget.getY() && width == widget.getWidth() && height == widget.getHeight();
            //#else
            //$$ return x == widget.x && y == widget.y && width == widget.getWidth() && height == widget.getHeight();
            //#endif
        }

        int right() { return x + width; }
        int bottom() { return y + height; }
    }

    private static void openServerManagerScreen(Screen screen) {
        RemotelyClient.INSTANCE.openServerManager(screen);
    }

    private static void openMultiTerminalScreen(Screen screen) {
        RemotelyClient.INSTANCE.openMultiTerminal(screen);
    }

    private static void openFileExplorerScreen(Screen screen) {
        RemotelyClient.INSTANCE.openFileExplorer(screen, DesktopRemotelyPaths.appDir());
    }
}
