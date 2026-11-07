package redxax.oxy.remotely.util;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractButton;
import net.minecraft.client.gui.components.Button;
//#if MC >= 1.19.4
import net.minecraft.client.gui.components.Tooltip;
//#endif
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.network.chat.Component;
import org.apache.logging.log4j.LogManager;
import redxax.oxy.remotely.DesktopRemotelyComposition;
import redxax.oxy.remotely.DesktopRemotelyPaths;
import redxax.oxy.remotely.RemotelyApplication;
import redxax.oxy.remotely.RemotelyInit;
import redxax.oxy.remotely.RemotelySession;
import redxax.oxy.remotely.host.MinecraftApplicationHost;
import redxax.oxy.remotely.logging.MinecraftLogConsole;
import redxax.oxy.remotely.mixin.accessor.ScreenAccessor;
import redxax.oxy.remotely.quickserver.QuickServerManager;
import redxax.oxy.remotely.servers.ReProxyManager;
import restudio.rescreen.platform.Async;
import restudio.rescreen.ui.MouseCursor;
import restudio.rescreen.util.UiTasks;

public final class InitializationManager {
    private enum State { WAITING, PREPARING, PREPARED, READY, FAILED, CLOSED }

    private record Startup(State state, MinecraftApplicationHost host, RemotelySession session) { }

    private static volatile Startup startup = new Startup(State.WAITING, null, null);
    private static Async<Void> preparation;
    private static Async<Void> closing;
    private static volatile boolean stopping;
    private static long startAfter;
    private static boolean openRequested;
    private static Screen openParent;
    private static Screen statusScreen;
    private static AbstractButton statusButton;
    private static boolean statusFailed;

    private InitializationManager() {
    }

    public static boolean isReady() {
        return startup.state() == State.READY;
    }

    public static void ensureInitialized() {
        if (!stopping && startup.state() == State.WAITING) startAfter = System.nanoTime();
    }

    public static void menuRendered(Screen screen) {
        if (screen instanceof TitleScreen || screen instanceof PauseScreen) rendered();
    }

    public static void gameRendered() {
        if (Minecraft.getInstance().player != null) rendered();
    }

    private static void rendered() {
        if (startAfter == 0) startAfter = System.nanoTime() + 1_000_000_000L;
    }

    public static void resetMenu(Screen screen) {
        if (statusScreen == screen) clearStatus();
        if (isReady()) ScreenInitHelper.resetMenu(screen);
    }

    public static void openServerManager() {
        if (stopping || startup.state() == State.FAILED) return;
        openParent = currentScreen();
        openRequested = true;
        ensureInitialized();
    }

    public static boolean tick() {
        if (stopping) return false;
        Startup current = startup;
        if (current.state() == State.WAITING && hasOverlay()) startAfter = 0;
        if (current.state() == State.WAITING && startAfter != 0 && System.nanoTime() - startAfter >= 0) {
            preparation = Async.pending();
            startup = new Startup(State.PREPARING, null, null);
            UiTasks.setUiThreadChecker(Minecraft.getInstance()::isSameThread);
            try {
                startWorker("Remotely Mod Startup", InitializationManager::prepare);
            } catch (RuntimeException | Error failure) {
                fail(null, null, failure);
                preparation.complete(null);
            }
        } else if (current.state() == State.PREPARED && !hasOverlay()) {
            try {
                current.host().installRuntime();
                RemotelyInit.installCommon();
                current.session().install();
                MouseCursor.reset(false);
                startup = new Startup(State.READY, current.host(), current.session());
                DesktopRemotelyPaths.migrateLegacyAppDataAsync();
            } catch (RuntimeException | Error failure) {
                fail(current.host(), current.session(), failure);
            }
        }
        if (startup.state() == State.FAILED && closing == null && preparation != null && preparation.isDone()) {
            openRequested = false;
            openParent = null;
            closeServices().whenComplete((ignored, failure) -> {
                if (failure != null) LogManager.getLogger("Remotely").error("Could not close Remotely after startup failed", failure);
            });
        }
        Screen screen = currentScreen();
        if (openRequested && screen != openParent) {
            openRequested = false;
            openParent = null;
        }
        if (isReady()) {
            clearStatus();
            ScreenInitHelper.ensureMenuButtons(screen);
            if (openRequested) {
                Screen parent = openParent;
                openRequested = false;
                openParent = null;
                if (screen == parent) startup.session().client().openServerManager(parent);
            }
        } else {
            updateStatus(screen);
        }
        return isReady();
    }

    private static void prepare() {
        MinecraftApplicationHost host = null;
        RemotelySession session = null;
        try {
            RemotelyInit.warmClient();
            RemotelyInit.prepareCommon(RemotelyApplication.MOD, MinecraftLogConsole.get());
            if (stopping) return;
            host = new MinecraftApplicationHost();
            session = new RemotelySession(DesktopRemotelyComposition.create(host).application(RemotelyApplication.MOD).build());
            startup = new Startup(State.PREPARING, host, session);
            session.prepare();
            startup = new Startup(State.PREPARED, host, session);
        } catch (RuntimeException | Error failure) {
            fail(host, session, failure);
        } finally {
            preparation.complete(null);
        }
    }

    private static void fail(MinecraftApplicationHost host, RemotelySession session, Throwable failure) {
        startup = new Startup(State.FAILED, host, session);
        LogManager.getLogger("Remotely").error("Remotely could not start. Restart Minecraft to try again", failure);
    }

    public static Async<Void> stop() {
        stopping = true;
        openRequested = false;
        openParent = null;
        clearStatus();
        return closeServices();
    }

    private static Async<Void> closeServices() {
        if (preparation == null) return Async.completed(null);
        if (closing != null && (!closing.isDone() || closing.failure() == null)) return closing;
        closing = preparation.thenCompose(ignored -> startup.state() == State.READY ? background(() -> {
            QuickServerManager.shutdownAll();
            ReProxyManager.stopAll();
        }) : Async.completed(null)).thenCompose(ignored -> {
            Async<Void> services = RemotelyInit.drainCommon();
            RemotelySession session = startup.session();
            return session == null ? services : session.drainedClose(services);
        }).thenCompose(ignored -> background(() -> {
            RemotelyInit.closeCommon();
            State state = startup.state() == State.FAILED ? State.FAILED : State.CLOSED;
            startup = new Startup(state, null, null);
        }));
        return closing;
    }

    private static void startWorker(String name, Runnable action) {
        Thread worker = new Thread(action, name);
        worker.setDaemon(true);
        worker.setPriority(Thread.MIN_PRIORITY);
        worker.start();
    }

    private static Async<Void> background(Runnable action) {
        Async<Void> result = Async.pending();
        startWorker("Remotely Mod Cleanup", () -> {
            try {
                action.run();
                result.complete(null);
            } catch (RuntimeException | Error failure) {
                result.fail(failure);
            }
        });
        return result;
    }

    private static void updateStatus(Screen screen) {
        if (!(screen instanceof TitleScreen) && !(screen instanceof PauseScreen)) {
            clearStatus();
            return;
        }
        if (statusScreen != screen) {
            clearStatus();
            statusScreen = screen;
            String options = I18n.get(screen instanceof TitleScreen ? "menu.options" : "menu.returnToMenu");
            String disconnect = I18n.get("menu.disconnect");
            AbstractButton anchor = screen.children().stream().filter(AbstractButton.class::isInstance).map(AbstractButton.class::cast)
                    .filter(button -> button.getMessage().getString().equals(options) || screen instanceof PauseScreen && button.getMessage().getString().equals(disconnect))
                    .findFirst().orElse(null);
            if (anchor == null) return;
            //#if MC >= 1.19.4
            int x = anchor.getX();
            int y = anchor.getY();
            //#else
            //$$ int x = anchor.x;
            //$$ int y = anchor.y;
            //#endif
            int below = y + anchor.getHeight() + 5;
            int buttonY = below + 20 <= screen.height - 6 ? below : Math.max(6, y - 25);
            //#if MC >= 1.19.4
            statusButton = Button.builder(Component.literal("Starting Remotely"), button -> {}).bounds(x, buttonY, 200, 20).build();
            //#else
            //$$ statusButton = new Button(x, buttonY, 200, 20, Component.literal("Starting Remotely"), button -> {});
            //#endif
            statusButton.active = false;
            statusFailed = false;
            ((ScreenAccessor) screen).remotely$addRenderableWidget(statusButton);
        }
        if (statusButton == null) return;
        if (!statusFailed && startup.state() == State.FAILED) {
            statusFailed = true;
            statusButton.setMessage(Component.literal("Remotely Could Not Start"));
            //#if MC >= 1.19.4
            statusButton.setTooltip(Tooltip.create(Component.literal("Restart Minecraft To Try Again. Details Are In The Log")));
            //#endif
        }
    }

    private static void clearStatus() {
        if (statusScreen != null && statusButton != null) ((ScreenAccessor) statusScreen).remotely$removeWidget(statusButton);
        statusScreen = null;
        statusButton = null;
    }

    private static Screen currentScreen() {
        //#if MC >= 26.2
        return Minecraft.getInstance().gui.screen();
        //#else
        //$$ return Minecraft.getInstance().screen;
        //#endif
    }

    private static boolean hasOverlay() {
        //#if MC >= 26.2
        return Minecraft.getInstance().gui.overlay() != null;
        //#else
        //$$ return Minecraft.getInstance().getOverlay() != null;
        //#endif
    }
}
