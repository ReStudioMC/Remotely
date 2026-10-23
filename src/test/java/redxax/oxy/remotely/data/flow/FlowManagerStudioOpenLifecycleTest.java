package redxax.oxy.remotely.data.flow;

import org.junit.jupiter.api.Test;
import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.RemotelyComposition;
import redxax.oxy.remotely.flow.data.FlowGraph;
import redxax.oxy.remotely.flow.ui.FlowEditorScreen;
import redxax.oxy.remotely.flow.ui.ReSyncProvisioningService;
import redxax.oxy.remotely.host.ApplicationHost;
import redxax.oxy.remotely.host.ApplicationHostRegistry;
import redxax.oxy.remotely.test.TestDrawContext;
import restudio.rebase.restudio.api.models.ServerModels.ClientServerView;
import restudio.rescreen.game.MinecraftGameAssets;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.Clock;
import restudio.rebase.platform.jvm.JvmTaskScheduler;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;

import java.time.Duration;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;

final class FlowManagerStudioOpenLifecycleTest {
    @Test
    void completingPreparationStillOpensStudioAfterTheLaunchingSurfaceChanges() {
        ApplicationHost previousHost = ApplicationHostRegistry.current();
        RemotelyClient previousClient = RemotelyClient.INSTANCE;
        TestHost host = new TestHost();
        RemotelyClient client = new RemotelyClient(RemotelyComposition.browser(host).build());
        FlowManager manager = new FlowManager(client, null);
        manager.install();
        ApplicationHostRegistry.install(host);
        RemotelyClient.INSTANCE = client;
        Screen launchSurface = new Screen();
        Screen settledSurface = new Screen();
        ClientServerView server = new ClientServerView();
        server.identifier = "instance-id";
        server.name = "Test Server";
        host.screen = launchSurface;

        try {
            manager.openReSyncStudio(server.identifier, server, "fabric", server.name);
            host.screen = settledSurface;
            host.preparation.complete(new ReSyncProvisioningService.StartupProbeResult(
                ReSyncProvisioningService.StartupStatus.READY, false, false));
            ScreenManager.getInstance().processTasks();
            ScreenManager.getInstance().processTasks();

            FlowEditorScreen studio = assertInstanceOf(FlowEditorScreen.class, host.screen);
            assertNotSame(settledSurface, studio);
            assertEquals(server.identifier, studio.getServerId());
        } finally {
            manager.shutdown();
            ApplicationHostRegistry.install(previousHost);
            RemotelyClient.INSTANCE = previousClient;
        }
    }

    @Test
    void sharedStudioOpensWhileItsHandshakeIsStillPending() {
        ApplicationHost previousHost = ApplicationHostRegistry.current();
        RemotelyClient previousClient = RemotelyClient.INSTANCE;
        TestHost host = new TestHost();
        RemotelyClient client = new RemotelyClient(RemotelyComposition.browser(host).build());
        JvmTaskScheduler scheduler = new JvmTaskScheduler();
        ReSyncFlowClientFactory factory = (id, api, url, key, transport, context) -> new ReSyncFlowClient(id, transport, key,
                ReSyncFlowClientContext.defaults(), scheduler, Clock.system(), null, ReSyncCredentialProvider.apiKey());
        FlowManager manager = new FlowManager(client, null, factory, scheduler, Clock.system(), null);
        ConnectingTransport transport = new ConnectingTransport();
        ScreenManager screens = ScreenManager.getInstance();
        var runtime = screens.runtime();
        screens.restoreRuntimeReference(null);
        ApplicationHostRegistry.install(host);
        RemotelyClient.INSTANCE = client;
        manager.install();
        try {
            Async<Void> connection = manager.connectNetworkReSync("abcdefab-cdef-4abc-8def-abcdefabcdef", "relay-credential", transport, () -> true);
            assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
                while (!connection.isDone()) {
                    screens.processTasks();
                    Thread.sleep(5L);
                }
                connection.join();
            });
            assertNull(host.screen);
            var owner = manager.ensureReSyncFlowClient("abcdefab-cdef-4abc-8def-abcdefabcdef");
            Async<Void> opening = manager.openNetworkReSyncStudio("abcdefab-cdef-4abc-8def-abcdefabcdef", "Shared Server", transport, () -> true);
            assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
                while (!opening.isDone()) {
                    screens.processTasks();
                    Thread.sleep(5L);
                }
                opening.join();
            });
            FlowEditorScreen studio = assertInstanceOf(FlowEditorScreen.class, host.screen);
            assertEquals("abcdefab-cdef-4abc-8def-abcdefabcdef", studio.getServerId());
            assertTrue(transport.isOpen());
            assertTrue(owner == manager.ensureReSyncFlowClient(studio.getServerId()));
            assertEquals(ReSyncFlowClient.ConnectionState.CONNECTING, manager.getFlowClientConnectionState(studio.getServerId()));
        } finally {
            if (host.screen != null) host.screen.removed();
            manager.shutdown();
            scheduler.close();
            screens.restoreRuntimeReference(runtime);
            ApplicationHostRegistry.install(previousHost);
            RemotelyClient.INSTANCE = previousClient;
        }
    }

    @Test
    void disconnectedFullEditorClosesFromTheLoadingSurface() {
        ThemeManager.initBrowserDefaults();
        ApplicationHost previousHost = ApplicationHostRegistry.current();
        RemotelyClient previousClient = RemotelyClient.INSTANCE;
        TestHost host = new TestHost();
        RemotelyClient client = new RemotelyClient(RemotelyComposition.browser(host).build());
        FlowManager manager = new FlowManager(client, null);
        manager.install();
        ApplicationHostRegistry.install(host);
        RemotelyClient.INSTANCE = client;
        FlowEditorScreen studio = new FlowEditorScreen(new FlowGraph(), "disconnected-studio", null) {
            @Override
            public void tick() {
            }
        }.enableStudioMode();
        studio.setLiveStudioFullEditorMode(true);
        host.screen = studio;

        try {
            studio.close();
            studio.renderHandler(new TestDrawContext(), 0, 0, 0.05f);
            ScreenManager.getInstance().processTasks();

            assertNull(host.screen);
            assertNull(FlowEditorScreen.getStudioScreen("disconnected-studio"));
        } finally {
            studio.removed();
            manager.shutdown();
            ApplicationHostRegistry.install(previousHost);
            RemotelyClient.INSTANCE = previousClient;
        }
    }

    private static final class ConnectingTransport implements ReSyncFrameTransport {
        private Runnable opened = () -> {};
        private Runnable closed = () -> {};
        private State state = State.NEW;
        @Override public void setFrameHandler(Consumer<byte[]> handler) { }
        @Override public void setOpenHandler(Runnable handler) { opened = handler; }
        @Override public void setCloseHandler(Runnable handler) { closed = handler; }
        @Override public void connect() { state = State.OPEN; opened.run(); }
        @Override public void send(byte[] frame) { }
        @Override public void close() { state = State.CLOSED; closed.run(); }
        @Override public boolean isOpen() { return state == State.OPEN; }
        @Override public State state() { return state; }
    }

    private static final class TestHost implements ApplicationHost {
        private final Async<ReSyncProvisioningService.StartupProbeResult> preparation = Async.pending();
        private Screen screen;

        @Override
        public void setScreen(Screen screen) {
            this.screen = screen;
        }

        @Override
        public Screen getCurrentScreen() {
            return screen;
        }

        @Override
        public Async<ReSyncProvisioningService.StartupProbeResult> prepareReSyncServerContextAsync(
                String serverId, ClientServerView server, String loaderHint) {
            return preparation;
        }

        @Override
        public void ensureTextRenderer() {
        }

        @Override
        public MinecraftGameAssets getGameAssets() {
            return null;
        }

        @Override
        public Object getFontIdentifier(String namespace, String path) {
            return null;
        }

        @Override
        public void openParentScreen(Screen currentScreen, Object parent) {
            screen = parent instanceof Screen next ? next : null;
        }

        @Override
        public void setClipboard(String text) {
        }

        @Override
        public boolean shouldCloseRootScreen() {
            return false;
        }

        @Override
        public String getGameVersion() {
            return "";
        }

        @Override
        public String getGameUserName() {
            return "";
        }

        @Override
        public String getGameUUID() {
            return "";
        }
    }
}
