package redxax.oxy.remotely.ui.server;

import org.junit.jupiter.api.Test;
import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.RemotelyComposition;
import redxax.oxy.remotely.host.ApplicationHost;
import restudio.rescreen.game.MinecraftGameAssets;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.desktop.StartCatalog;
import restudio.rescreen.ui.desktop.StartMenuWidget;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StartSourcesTest {
    @Test
    void unchangedNotificationsRetainPublishedSearchUntilMetadataChanges() {
        TestHost host = new TestHost();
        RemotelyClient client = new RemotelyClient(RemotelyComposition.browser(host).scheduler(TaskScheduler.unavailable()).build());
        StartCatalog catalog = new StartCatalog();
        try (StartSources sources = new StartSources(client, catalog)) {
            sources.query(new StartMenuWidget.Search("", List.of(), null, null, true, List.of()));
            drain();
            sources.refresh();
            drain();
            StartCatalog.Snapshot initial = catalog.snapshot();
            assertTrue(initial.entries().stream().anyMatch(entry -> entry.id().equals("settings:global")));
            var matches = catalog.search("settings", null, null, 16);

            sources.changed();
            drain();
            sources.refresh();
            assertSame(initial, catalog.snapshot());
            assertSame(matches, catalog.search("settings", null, null, 16));

            host.tabs = List.of("Connections");
            sources.changed();
            drain();
            assertTrue(catalog.snapshot().revision() > initial.revision());
            assertTrue(catalog.snapshot().entries().stream().anyMatch(entry -> entry.id().equals("settings:global:Connections")));
        }
        drain();
        assertEquals(List.of(), catalog.snapshot().entries());
    }

    private static void drain() {
        for (int frame = 0; frame < 16; frame++) ScreenManager.getInstance().processTasks();
    }

    private static final class TestHost implements ApplicationHost, ServerScreenHost {
        private List<String> tabs = List.of();

        @Override
        public ApplicationHost application() { return this; }
        @Override
        public ServerScreenHost serverScreenHost(RemotelyClient client) { return this; }
        @Override
        public boolean authenticated() { return false; }
        @Override
        public void signIn(Screen current) {}
        @Override
        public void signOut(Screen current) {}
        @Override
        public boolean supports(Action action) { return action == Action.HOST_SETTINGS; }
        @Override
        public List<String> extraGlobalSettingTabs() { return tabs; }
        @Override
        public void setScreen(Screen screen) {}
        @Override
        public Screen getCurrentScreen() { return null; }
        @Override
        public void ensureTextRenderer() {}
        @Override
        public MinecraftGameAssets getGameAssets() { return null; }
        @Override
        public Object getFontIdentifier(String namespace, String path) { return null; }
        @Override
        public void openParentScreen(Screen current, Object parent) {}
        @Override
        public void setClipboard(String text) {}
        @Override
        public boolean shouldCloseRootScreen() { return false; }
        @Override
        public String getGameVersion() { return ""; }
        @Override
        public String getGameUserName() { return ""; }
        @Override
        public String getGameUUID() { return ""; }
    }
}
