package redxax.oxy.remotely.ui.settings.controllers;

import redxax.oxy.remotely.servers.ReProxyTarget;
import restudio.rebase.reproxy.ReProxyModels.Connection;
import restudio.rescreen.platform.Async;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.settings.Setting;
import restudio.rescreen.ui.settings.SettingsScreen;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.ScreenWindowWidget;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

public class ReProxySettingsController {
    private static final String TAB = "ReProxy";

    private final ReProxySettingsCapability capability;
    private final ReProxyAccountSettings account;
    private final MountableButtonWidget notice = new MountableButtonWidget.Builder("ReProxy Unavailable").build();
    private final Setting unavailable;

    public ReProxySettingsController(ReProxySettingsCapability capability) {
        this(capability, null);
    }

    public ReProxySettingsController(ReProxySettingsCapability capability, ReProxyTarget target) {
        this.capability = capability == null ? ReProxySettingsCapability.unavailable(false, "ReProxy Is Unavailable") : capability;
        account = this.capability.client() == null ? null : new ReProxyAccountSettings(this.capability, this::refresh, target);
        notice.setEnableHoverColors(false);
        notice.setCursorHoverReactive(false);
        unavailable = new Setting.Builder("ReProxy").addRow("", notice).build();
    }

    public void owner(Supplier<Screen> owner) {
        if (account != null) account.owner(owner);
    }

    public ReProxyAddresses addresses() {
        return account == null ? null : account.addresses();
    }

    public Async<Void> startHere() {
        ReProxyAddresses addresses = addresses();
        if (addresses == null) return Async.failed(new IllegalStateException("ReProxy Is Unavailable"));
        return addresses.refresh().thenCompose(ignored -> addresses.current().isBlank()
                ? Async.failed(new IllegalStateException("Pick An Address With The ReProxy Button First"))
                : addresses.use(addresses.current(), true));
    }

    public Async<Void> changeServer(String id, boolean enabled) {
        return account == null ? Async.failed(new IllegalStateException("ReProxy Is Unavailable")) : account.changeServer(id, enabled);
    }

    Async<Void> reconcile(Connection connection, boolean startApproved) {
        return capability.reconcileConnection(connection, startApproved);
    }

    public void cleanup() {
        if (account != null) account.cleanup();
    }

    public void activate() {
        activate(true);
    }

    void activate(boolean load) {
        if (account != null) account.activate(load);
    }

    public List<Setting> getSettings() {
        if (account != null) return account.settings();
        String reason = capability.availability().reason();
        notice.setName(capability.authenticated() ? "ReProxy Unavailable" : "Sign In Required");
        notice.setDescription(!capability.authenticated() ? "Sign In To ReStudio To Share Your Servers" : reason.isBlank() ? "ReProxy Is Unavailable Here" : reason);
        return List.of(unavailable);
    }

    private void refresh() {
        ScreenManager screenManager = ScreenManager.getInstance();
        List<SettingsScreen> targets = new ArrayList<>();
        if (screenManager.getCurrentScreen() instanceof SettingsScreen settingsScreen) targets.add(settingsScreen);
        if (screenManager.getDesktopWindowsOverlay() != null) {
            for (ScreenWindowWidget window : screenManager.getDesktopWindowsOverlay().getWindows()) {
                if (window.getScreen() instanceof SettingsScreen settingsScreen && !targets.contains(settingsScreen)) targets.add(settingsScreen);
            }
        }
        for (SettingsScreen settingsScreen : targets) settingsScreen.refreshTab(TAB);
    }
}
