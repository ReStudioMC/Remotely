package redxax.oxy.remotely.ui.server;

import org.junit.jupiter.api.Test;
import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.RemotelyComposition;
import redxax.oxy.remotely.RemotelyServerApi;
import redxax.oxy.remotely.agent.ui.AgentComposer;
import redxax.oxy.remotely.config.RemotelyConfigStore;
import redxax.oxy.remotely.host.ApplicationHost;
import redxax.oxy.remotely.session.TerminalSessionManager;
import redxax.oxy.remotely.session.TerminalSessionManager.TargetStamp;
import redxax.oxy.remotely.session.TerminalSessionManager.TerminalPartition;
import redxax.oxy.remotely.session.TerminalSessionManager.ViewLease;
import redxax.oxy.remotely.session.TerminalObservation;
import redxax.oxy.remotely.settings.server.ServerSettingsRegistryStorage;
import redxax.oxy.remotely.util.TaskSchedulers;
import restudio.rebase.health.ServerHealth;
import restudio.rescreen.config.Config;
import restudio.rescreen.game.MinecraftGameAssets;
import restudio.rescreen.platform.ClipRect;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.IMatrixStack;
import restudio.rescreen.platform.ITextRenderer;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.render.TextRenderer;
import restudio.rescreen.text.StyledText;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.core.Widget;
import restudio.rescreen.ui.core.WidgetComposite;
import restudio.rescreen.ui.desktop.DesktopShellScreen;
import restudio.rescreen.ui.widgets.ScreenWindowWidget;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.RowWidget;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ServerDetailsTerminalStateTest {
    @Test
    void fifteenOverlappingTerminalWindowsKeepIdlePaintWhileEveryOwnerAdvances() {
        ScreenManager manager = ScreenManager.getInstance();
        ScreenManager.Snapshot snapshot = manager.snapshot();
        TaskScheduler previousScheduler = TaskSchedulers.current();
        TaskScheduler scheduler = TaskScheduler.direct();
        ITextRenderer renderer = TextRenderer.getTextRendererAdapter();
        boolean desktop = Config.desktopMode, animations = Config.animationsEnabled;
        float delta = Config.deltaTime, scale = manager.getGuiScale();
        int width = manager.getWindowWidth(), height = manager.getWindowHeight();
        List<RemotelyComposition> compositions = new ArrayList<>();
        List<ServerDetailsScreen> screens = new ArrayList<>();
        List<ScreenWindowWidget> windows = new ArrayList<>();
        List<CountingTerminal> terminals = new ArrayList<>();
        List<String> submitted = new ArrayList<>();
        try {
            TaskSchedulers.configure(scheduler);
            ThemeManager.initBrowserDefaults();
            Config.desktopMode = false;
            Config.animationsEnabled = false;
            Config.deltaTime = 1f / 60;
            TextRenderer.setTextRendererAdapter((ITextRenderer) Proxy.newProxyInstance(ITextRenderer.class.getClassLoader(),
                    new Class<?>[]{ITextRenderer.class}, (proxy, method, args) -> {
                        if (method.getName().equals("getWidth")) return ((String) args[0]).length() * 6;
                        if (method.getName().equals("trimToWidth")) {
                            String text = (String) args[0];
                            return text.substring(0, Math.min(text.length(), Math.max(0, (Integer) args[1] / 6)));
                        }
                        if (method.isDefault()) return InvocationHandler.invokeDefault(proxy, method, args);
                        return method.getReturnType() == boolean.class ? false : null;
                    }));
            manager.setGuiScale(2, false);
            manager.updateDimensions(1920, 1280);
            Config.desktopMode = true;
            manager.setDesktopSuperScreen(new DesktopShellScreen() {});
            ApplicationHost host = (ApplicationHost) Proxy.newProxyInstance(ApplicationHost.class.getClassLoader(),
                    new Class<?>[]{ApplicationHost.class}, (proxy, method, args) -> {
                        if (method.getName().equals("getGameAssets")) return MinecraftGameAssets.EMPTY;
                        if (method.getName().equals("serverScreenHost")) return new ServerScreenHost() {
                            @Override public ApplicationHost application() { return (ApplicationHost) proxy; }
                            @Override public Async<TerminalObservation.Admission> terminalAdmission(Object target) {
                                TargetStamp stamp = new TargetStamp(TerminalPartition.selected("test", List.of("local")), (String) target, "1");
                                return Async.completed(new TerminalObservation.Admission(stamp, () -> true, ignored -> () -> { }, ""));
                            }
                            @Override public CountingTerminal createLocalTerminal(String id, int x, int y, int w, int h, ViewLease lease) {
                                CountingTerminal terminal = new CountingTerminal(x, y, w, h);
                                terminals.add(terminal);
                                return terminal;
                            }
                        };
                        if (method.isDefault()) return InvocationHandler.invokeDefault(proxy, method, args);
                        if (method.getReturnType() == String.class) return "";
                        return method.getReturnType() == boolean.class ? false : null;
                    });
            RemotelyConfigStore config = (RemotelyConfigStore) Proxy.newProxyInstance(RemotelyConfigStore.class.getClassLoader(),
                    new Class<?>[]{RemotelyConfigStore.class}, (proxy, method, args) -> {
                        if (method.getName().equals("get")) return args[1];
                        if (method.getReturnType() == List.class) return List.of();
                        if (method.isDefault()) return InvocationHandler.invokeDefault(proxy, method, args);
                        return null;
                    });
            RemotelyServerApi api = (RemotelyServerApi) Proxy.newProxyInstance(RemotelyServerApi.class.getClassLoader(),
                    new Class<?>[]{RemotelyServerApi.class}, (proxy, method, args) -> {
                        if (method.isDefault()) return InvocationHandler.invokeDefault(proxy, method, args);
                        throw new AssertionError("Desktop rendering must not request a service: " + method.getName());
                    });
            for (int index = 0; index < 15; index++) {
                RemotelyComposition composition = RemotelyComposition.builder(host)
                        .environment(RemotelyComposition.Environment.DESKTOP).configManager(config)
                        .scheduler(scheduler).serverSettingsRegistryStorage(ignored -> ServerSettingsRegistryStorage.unavailable()).build();
                compositions.add(composition);
                TerminalSessionManager sessions = new TerminalSessionManager();
                RemotelyClient client = new RemotelyClient(composition) {
                    @Override public TerminalSessionManager getSessionManager() { return sessions; }
                    @Override public RemotelyServerApi getApiClient() { return api; }
                };
                ServerDetailsScreen screen = new ServerDetailsScreen(null, client);
                screens.add(screen);
                ScreenWindowWidget window = manager.getDesktopWindowsOverlay().openWindow(screen, "terminal-" + index, true);
                windows.add(window);
                window.setPosition(20 + index * 8, 20 + index * 6);
                window.setWidth(600);
                window.setHeight(420);
                window.snapLayout();
            }
            IMatrixStack matrices = (IMatrixStack) Proxy.newProxyInstance(IMatrixStack.class.getClassLoader(),
                    new Class<?>[]{IMatrixStack.class}, (proxy, method, args) -> null);
            IDrawContext context = (IDrawContext) Proxy.newProxyInstance(IDrawContext.class.getClassLoader(),
                    new Class<?>[]{IDrawContext.class}, (proxy, method, args) -> {
                        if (method.getName().equals("getMatrices")) return matrices;
                        if (method.getName().equals("visibleBounds")) return new ClipRect(0, 0, 960, 640);
                        if (method.getName().equals("scissorsContains")) return true;
                        if (method.getName().equals("drawText")) submitted.add((String) args[0]);
                        if (method.getName().equals("drawStyledText")) {
                            submitted.add(((StyledText) args[0]).text);
                            return null;
                        }
                        if (method.isDefault()) return InvocationHandler.invokeDefault(proxy, method, args);
                        return method.getReturnType() == boolean.class ? false : null;
                    });
            long readyDeadline = System.nanoTime() + 5_000_000_000L;
            while (terminals.size() < 15 && System.nanoTime() < readyDeadline) {
                manager.processTasks();
                manager.render(context, -9999, -9999, Config.deltaTime, ScreenManager.RenderMode.SCREEN, false);
            }
            for (int frame = 0; frame < 8; frame++) {
                manager.processTasks();
                manager.render(context, -9999, -9999, Config.deltaTime, ScreenManager.RenderMode.SCREEN, false);
            }
            assertEquals(15, terminals.size());
            assertTrue(submitted.stream().anyMatch(text -> text.contains("Ready When You Are")));
            AgentComposer composer = screens.getFirst().getSidePanels().stream()
                    .flatMap(panel -> panel.container().getWidgets().stream()).filter(AgentComposer.class::isInstance)
                    .map(AgentComposer.class::cast).findFirst().orElseThrow();
            Widget editor = composer.getChildWidgets().getFirst();
            int composerWidth = composer.getWidth(), editorX = editor.getX(), editorY = editor.getY();
            int editorWidth = editor.getWidth(), editorHeight = editor.getHeight();
            editor.setPosition(editorX + 3, editorY + 4);
            editor.setWidth(editorWidth + 5);
            editor.setHeight(editorHeight + 6);
            composer.setWidth(composerWidth);
            assertEquals(List.of(editorX, editorY, editorWidth, editorHeight),
                    List.of(editor.getX(), editor.getY(), editor.getWidth(), editor.getHeight()), "Same-width placement must repair changed child bounds");
            composer.setWidth(composerWidth + 20);
            assertTrue(editor.getWidth() > editorWidth, "A width change must update the real assistant editor immediately");
            composer.setWidth(200);
            composer.context("Short", null, "");
            WidgetComposite chips = (WidgetComposite) composer.getChildWidgets().get(2);
            IconButton chip = (IconButton) chips.getChildWidgets().iterator().next();
            int chipX = chip.getX(), chipY = chip.getY(), chipWidth = chip.getWidth(), chipHeight = chip.getHeight();
            chip.setPosition(chipX + 3, chipY + 4);
            chip.setWidth(chipWidth + 5);
            chip.setHeight(chipHeight + 6);
            composer.setWidth(200);
            assertEquals(List.of(chipX, chipY, chipWidth, chipHeight),
                    List.of(chip.getX(), chip.getY(), chip.getWidth(), chip.getHeight()), "Same-width placement must repair changed chip bounds");
            chip.setMessage("A Longer Context Label");
            composer.setWidth(200);
            assertTrue(chip.getWidth() > chipWidth, "Changed chip text must update its width immediately");
            composer.context("", null, "");
            composer.setWidth(composerWidth);
            int[] recordings = terminals.stream().mapToInt(terminal -> terminal.recordings).toArray();
            for (int frame = 0; frame < 5; frame++) {
                long[] owners = screens.stream().mapToLong(ServerDetailsScreen::ownerRevision).toArray();
                int[] preparations = terminals.stream().mapToInt(terminal -> terminal.preparations).toArray();
                submitted.clear();
                manager.render(context, -9999, -9999, Config.deltaTime, ScreenManager.RenderMode.SCREEN, false);
                for (int index = 0; index < 15; index++) {
                    assertEquals(owners[index] + 1, screens.get(index).ownerRevision(), "Every real terminal screen must advance once per frame");
                    assertTrue(terminals.get(index).preparations > preparations[index], "Covered terminals must retain their owner updates");
                }
                assertTrue(submitted.stream().anyMatch(text -> text.contains("Ready When You Are")), "Resident stopped presentation must still be submitted");
            }
            int[] idleRecordings = terminals.stream().mapToInt(terminal -> terminal.recordings).toArray();
            List<Widget> toolbarWidgets = new ArrayList<>(screens.getFirst().getSidePanels().stream()
                    .filter(panel -> panel.container().getWidgets().contains(composer)).findFirst().orElseThrow().toolbar().mountedWidgets);
            for (int index = 0; index < toolbarWidgets.size(); index++) {
                if (toolbarWidgets.get(index) instanceof WidgetComposite composite) toolbarWidgets.addAll(composite.getChildWidgets());
            }
            IconButton threads = toolbarWidgets.stream().filter(IconButton.class::isInstance).map(IconButton.class::cast)
                    .filter(button -> button.getHint().equals("Threads")).findFirst().orElseThrow();
            threads.onClick(threads.getX() + threads.getWidth() / 2.0, threads.getY() + threads.getHeight() / 2.0, 0);
            for (int frame = 0; frame < 2; frame++) {
                manager.render(context, -9999, -9999, Config.deltaTime, ScreenManager.RenderMode.SCREEN, false);
            }
            IconButton back = toolbarWidgets.stream().filter(IconButton.class::isInstance).map(IconButton.class::cast)
                    .filter(button -> button.getHint().equals("Back To Conversation")).findFirst().orElseThrow();
            assertTrue(back.isVisible(), "Threads navigation must be open through the real toolbar action");
            List<List<Object>> toolbarPresentation = toolbarWidgets.stream().map(widget -> List.<Object>of(widget.getX(), widget.getY(),
                    widget.getWidth(), widget.getHeight(), widget.getMessage(), widget.isVisible(), widget.isActive())).toList();
            long[] toolbarLayouts = toolbarWidgets.stream().mapToLong(Widget::layoutRevision).toArray();
            long[] toolbarPaints = toolbarWidgets.stream().mapToLong(Widget::paintRevision).toArray();
            for (int frame = 0; frame < 3; frame++) {
                long[] owners = screens.stream().mapToLong(ServerDetailsScreen::ownerRevision).toArray();
                int[] preparations = terminals.stream().mapToInt(terminal -> terminal.preparations).toArray();
                manager.render(context, -9999, -9999, Config.deltaTime, ScreenManager.RenderMode.SCREEN, false);
                for (int index = 0; index < 15; index++) {
                    assertEquals(owners[index] + 1, screens.get(index).ownerRevision(), "Threads must retain every terminal screen owner update");
                    assertTrue(terminals.get(index).preparations > preparations[index], "Threads must retain covered terminal preparation");
                }
                for (int index = 0; index < toolbarWidgets.size(); index++) {
                    Widget widget = toolbarWidgets.get(index);
                    assertEquals(toolbarPresentation.get(index), List.of(widget.getX(), widget.getY(), widget.getWidth(), widget.getHeight(),
                            widget.getMessage(), widget.isVisible(), widget.isActive()), "Idle Threads toolbar presentation must remain unchanged");
                    assertEquals(toolbarLayouts[index], widget.layoutRevision(), "Idle Threads toolbar descendant " + index + " must retain layout");
                    if (!(widget instanceof RowWidget)) {
                        assertEquals(toolbarPaints[index], widget.paintRevision(), "Idle Threads toolbar leaf " + index + " must retain paint");
                    }
                }
            }
            terminals.getFirst().appendOutput("One\r\nTwo\r\nThree\r\nFour\r\nFive\r\nChanged While Behind\r\n");
            manager.render(context, -9999, -9999, Config.deltaTime, ScreenManager.RenderMode.SCREEN, false);
            manager.getDesktopWindowsOverlay().bringToFront(windows.getFirst());
            submitted.clear();
            manager.render(context, -9999, -9999, Config.deltaTime, ScreenManager.RenderMode.SCREEN, false);
            assertTrue(submitted.stream().anyMatch(text -> text.contains("Changed While Behind")), "Raising a lower terminal must reveal current output");
            for (int index = 0; index < 15; index++) {
                assertEquals(recordings[index], idleRecordings[index],
                        "Unchanged terminal " + index + " recorded its content again across five idle desktop frames");
            }
        } finally {
            try {
                manager.clearDesktopWindows();
                terminals.forEach(CountingTerminal::shutdown);
                compositions.forEach(RemotelyComposition::closeResources);
                manager.restore(snapshot);
                manager.setGuiScale(scale, false);
                manager.updateDimensions(width, height);
                TextRenderer.restoreTextRendererAdapter(renderer);
                Config.desktopMode = desktop;
                Config.animationsEnabled = animations;
                Config.deltaTime = delta;
            } finally {
                TaskSchedulers.configure(previousScheduler);
            }
        }
    }

    private static final class CountingTerminal extends ServerTerminal {
        private int preparations, recordings;

        CountingTerminal(int x, int y, int width, int height) {
            super(x, y, width, height, size -> { throw new AssertionError("Test terminal must never open a process"); });
            retainStoppedPaint();
        }

        @Override public void start() { }

        @Override protected void prepareContent(int mouseX, int mouseY) {
            preparations++;
            super.prepareContent(mouseX, mouseY);
        }

        @Override protected void drawContent(IDrawContext context, int mouseX, int mouseY) {
            recordings++;
            super.drawContent(context, mouseX, mouseY);
        }
    }

    @Test
    void desktopTerminalTargetRemainsLocalUuid() {
        Object target = NewTerminalTargetProvider.local().newTarget(List.of()).join();

        assertTrue(target instanceof String);
        assertNotNull(UUID.fromString((String) target));
    }

    @Test
    void staleMetricsRequestCannotFinishNewerRequest() {
        ServerDetailsScreen.MetricsRequestGate gate = new ServerDetailsScreen.MetricsRequestGate();
        ServerDetailsScreen.MetricsRequest first = gate.tryStart(1_000);

        assertNotNull(first);
        assertNull(gate.tryStart(2_000));
        ServerDetailsScreen.MetricsRequest second = gate.tryStart(6_001);
        assertNotNull(second);
        assertFalse(gate.current(first));
        assertTrue(gate.current(second));

        gate.finish(first);
        assertTrue(gate.current(second));
        gate.transition(ServerScreenHost.ServerState.RUNNING);
        assertFalse(gate.current(second));
    }

    @Test
    void idleGenericHealthCheckIsNotRepairing() {
        assertFalse(ServerDetailsScreen.healthRepairing(ServerDetailsScreen.ServerHealthRepair.NONE,
                ServerDetailsScreen.ServerHealthRepair.NONE));
        assertTrue(ServerDetailsScreen.healthRepairing(ServerDetailsScreen.ServerHealthRepair.EULA,
                ServerDetailsScreen.ServerHealthRepair.EULA));
        assertFalse(ServerDetailsScreen.healthRepairing(ServerDetailsScreen.ServerHealthRepair.EULA,
                ServerDetailsScreen.ServerHealthRepair.SERVER_JAR));
    }

    @Test
    void staleRepairCompletionCannotFinishNewerSameServerRepair() {
        ServerDetailsScreen.HealthRepairRequestGate gate = new ServerDetailsScreen.HealthRepairRequestGate();
        Object firstPopup = new Object();
        Object secondPopup = new Object();
        Object context = new Object();
        ServerDetailsScreen.HealthRepairRequest first = gate.tryStart("server", "subject:account", 4, context, firstPopup);

        assertNotNull(first);
        assertNull(gate.tryStart("server", "subject:account", 4, context, secondPopup));
        gate.invalidatePopup(firstPopup);
        ServerDetailsScreen.HealthRepairRequest second = gate.tryStart("server", "subject:account", 4, context, secondPopup);

        assertNotNull(second);
        assertTrue(second.requestGeneration() > first.requestGeneration());
        assertFalse(gate.current(second, "subject:account", 5, context, secondPopup));
        assertFalse(gate.current(second, "subject:account", 4, context, firstPopup));
        assertTrue(gate.current(second, "subject:account", 4, context, secondPopup));

        gate.finish(first);
        assertTrue(gate.current(second, "subject:account", 4, context, secondPopup));
    }

    @Test
    void hostedHealthAllowsOnlyAvailableVerifiedOrNotApplicableChecks() {
        ServerHealth hosted = health(ServerHealth.LaunchAvailability.AVAILABLE, ServerHealth.CheckState.NOT_APPLICABLE,
                ServerHealth.CheckState.VERIFIED, true);
        ServerHealth failed = health(ServerHealth.LaunchAvailability.AVAILABLE, ServerHealth.CheckState.NOT_APPLICABLE,
                ServerHealth.CheckState.FAILED, true);
        ServerHealth unknown = health(ServerHealth.LaunchAvailability.AVAILABLE, ServerHealth.CheckState.NOT_APPLICABLE,
                ServerHealth.CheckState.UNAVAILABLE, true);
        ServerHealth unsupported = health(ServerHealth.LaunchAvailability.UNSUPPORTED, ServerHealth.CheckState.VERIFIED,
                ServerHealth.CheckState.VERIFIED, true);

        assertTrue(hosted.healthy());
        assertFalse(failed.healthy());
        assertFalse(unknown.healthy());
        assertFalse(unsupported.healthy());
    }

    private static ServerHealth health(ServerHealth.LaunchAvailability availability, ServerHealth.CheckState first,
                                       ServerHealth.CheckState second, boolean healthy) {
        return new ServerHealth("server", "game:test", availability, List.of(
                new ServerHealth.LaunchCheck("first", "First", first),
                new ServerHealth.LaunchCheck("second", "Second", second)), healthy);
    }

    @Test
    void explicitBrowserCloseClearsOnlyDurableDetailState() {
        assertTrue(ServerDetailsScreen.shouldClearBrowserDetailState(true, true, true));
        assertFalse(ServerDetailsScreen.shouldClearBrowserDetailState(false, true, true));
        assertFalse(ServerDetailsScreen.shouldClearBrowserDetailState(true, false, true));
        assertFalse(ServerDetailsScreen.shouldClearBrowserDetailState(true, true, false));
    }

    @Test
    void localTerminalWaitsForObservedControllerState() {
        assertFalse(DesktopServerTerminalPlatform.canStartTerminalFromInstanceState(true));
        assertTrue(DesktopServerTerminalPlatform.canStartTerminalFromInstanceState(false));
    }

    @Test
    void healthRepairsAreOnlyMappedForKnownMinecraftChecks() {
        assertEquals("eula", ServerDetailsScreen.healthRepairAction(ServerHealth.MINECRAFT_JAVA, "minecraft:eula"));
        assertEquals("server-jar", ServerDetailsScreen.healthRepairAction(ServerHealth.MINECRAFT_JAVA, "minecraft:server-jar"));
        assertEquals("start-script", ServerDetailsScreen.healthRepairAction(ServerHealth.MINECRAFT_JAVA, "startup"));
        assertEquals("", ServerDetailsScreen.healthRepairAction("process:generic", "startup"));
        assertEquals("", ServerDetailsScreen.healthRepairAction(ServerHealth.MINECRAFT_JAVA, "other"));
    }
}
