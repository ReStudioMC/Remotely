package redxax.oxy.remotely.ui.settings.controllers;

import com.google.gson.JsonObject;
import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import redxax.oxy.remotely.ui.widgets.management.CaptureSettingsEditor;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.settings.Setting;
import restudio.rescreen.ui.settings.SettingsScreen;
import restudio.rescreen.ui.widgets.MountableButtonWidget;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

public final class ReSyncSettingsController implements AutoCloseable {
    private static final String TAB = "ReSync";
    private final Supplier<ReSyncFlowClient> source;
    private final UUID player;
    private SettingsScreen screen;
    private ReSyncFlowClient client;
    private AutoCloseable watch;
    private CaptureSettingsEditor capture;
    private JsonObject capabilities;
    private Setting controls;
    private boolean standalone;

    public ReSyncSettingsController(Supplier<ReSyncFlowClient> source, UUID player) {
        this.source = source;
        this.player = player;
    }

    public void open(ReScreen parent) {
        standalone = true;
        var settings = new SettingsScreen(parent, "ReSync Settings", Map.of(TAB, this::settings), null, this::close, TAB) {
            { enableLegacyPaintCaching(); }

            @Override public void init() {
                ReSyncSettingsController.this.attach(this);
                super.init();
            }

            @Override public void tick() {
                super.tick();
                ReSyncSettingsController.this.update();
            }

            @Override public void removed() {
                ReSyncSettingsController.this.close();
                super.removed();
            }
        };
        ScreenManager.getInstance().navigate(parent, settings);
    }

    public void attach(SettingsScreen screen) {
        this.screen = screen;
        update();
    }

    public void update() {
        if (screen == null) return;
        var next = source.get();
        if (client != next) {
            releaseWatch();
            client = next;
            if (client != null) watch = client.watchServerSettings();
        }
        var advertised = client == null ? null : client.getPlayerControlCapabilities();
        if (advertised == capabilities && (capture == null || capture.current(client))) return;
        boolean connected = capabilities != null;
        capabilities = advertised;
        boolean available = CaptureSettingsEditor.available(client);
        if (capture != null && (!available || !capture.current(client))) {
            capture.close();
            capture = null;
        }
        if (available && capture == null) capture = new CaptureSettingsEditor(client, player, () -> screen.refreshTab(TAB));
        if (standalone) screen.refreshTab(TAB);
        else if (capabilities == null) screen.removeCategory(TAB);
        else if (!connected) screen.registerCategory(TAB, this::settings);
        else screen.refreshTab(TAB);
    }

    private List<Setting> settings() {
        var sections = new ArrayList<Setting>();
        if (capture != null) sections.addAll(capture.settings());
        else sections.add(new Setting.Builder(TAB).addRow("", new MountableButtonWidget.Builder("Capture Settings Unavailable")
            .description("Connect To ReSync With Capture Management Access").build()).build());
        if (!standalone) {
            if (controls == null) {
                var links = new Setting.Builder("Server Controls");
                link(links, "Live Settings", "Change Game Rules And Live Server Values");
                link(links, "Player Actions", "Configure Actions In Player Management");
                controls = links.build();
            }
            if (!controls.getRows().isEmpty()) sections.add(controls);
        }
        return sections;
    }

    private void link(Setting.Builder group, String tab, String description) {
        if (screen.tabs().getTabs().stream().noneMatch(entry -> tab.equals(entry.getName()))) return;
        group.addRow("", new MountableButtonWidget.Builder(tab).description(description)
            .onClick(() -> screen.navigateRoute(tab)).build());
    }

    private void releaseWatch() {
        if (watch != null) {
            try { watch.close(); } catch (Exception ignored) {}
            watch = null;
        }
    }

    @Override public void close() {
        screen = null;
        releaseWatch();
        client = null;
        capabilities = null;
        controls = null;
        if (capture != null) capture.close();
        capture = null;
    }
}
