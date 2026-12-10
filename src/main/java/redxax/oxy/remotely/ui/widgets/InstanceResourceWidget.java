package redxax.oxy.remotely.ui.widgets;

import redxax.oxy.remotely.servers.ReProxyManager;
import restudio.rebase.controller.ControllerOperations;
import restudio.rebase.ui.screens.resources.ResourceContainerItem;
import restudio.rebase.ui.screens.resources.ResourceContainerProvider;
import restudio.rebase.ui.screens.resources.ResourceForwarding;
import restudio.rebase.ui.screens.resources.ResourceEnablePopup;
import restudio.rebase.ui.screens.resources.ResourceUpdatePopup;
import restudio.rebase.ui.screens.resources.InstalledResourceWidget;
import restudio.rebase.ui.widgets.DownloadProgressWidget;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.assets.ImageAssetRegistry;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.ToggleWidget;
import restudio.rescreen.util.Notification;
import restudio.rescreen.util.Sound;
import restudio.rescreen.util.Identifier;
import redxax.oxy.remotely.ResourceTogglePendingException;

import java.util.Objects;

import static restudio.rescreen.util.SoundUtils.playSound;

public class InstanceResourceWidget extends InstalledResourceWidget {
    private static final Identifier CONNECT_ICON = Identifier.icon("reverse.png");
    private static final Identifier DISCONNECT_ICON = Identifier.icon("closeReverse.png");
    private static final Identifier LOADING_ICON = Identifier.animatedIcon("loadingBlue");
    private final ResourceContainerProvider provider;
    private final IconButton forwardButton;
    private final DownloadProgressWidget downloadProgress;
    private ImageAssetRegistry downloadIcons;
    private Identifier downloadIcon;
    private String downloadIconUrl;
    private ResourceForwarding.State forwardState;
    private String forwardName;
    private boolean forwardBusy;
    private boolean forwardStateBusy;
    private boolean cleanedUp;
    private long forwardGeneration;
    private Async<Void> toggleRequest;
    private ResourceContainerItem.FileIdentity toggleFile;
    private final Runnable refreshCallback;
    private final ReScreen parentScreen;

    public InstanceResourceWidget(ReScreen parentScreen, ResourceContainerProvider provider, ResourceContainerItem resource, Runnable refreshCallback) {
        this(parentScreen, provider, resource, refreshCallback, new Adapter(provider));
    }

    public static InstanceResourceWidget download(ResourceContainerItem resource) {
        return new InstanceResourceWidget(null, null, resource, null, new Adapter(null));
    }

    private InstanceResourceWidget(ReScreen parentScreen, ResourceContainerProvider provider, ResourceContainerItem resource,
                                   Runnable refreshCallback, Adapter adapter) {
        super(provider, resource, adapter);
        adapter.owner = this;
        this.parentScreen = parentScreen;
        this.provider = provider;
        this.refreshCallback = refreshCallback;
        if (provider == null) {
            forwardButton = null;
            downloadProgress = new DownloadProgressWidget(0, 0, 160, 20, true);
            downloadProgress.entranceAnimationEnabled = false;
            downloadProgress.setVisible(true);
            toggleButton.setVisible(false);
            addMountedWidget(downloadProgress);
            setCursorHoverReactive(false);
            return;
        }
        downloadProgress = null;
        this.forwardButton = new IconButton.Builder()
                .identifier(CONNECT_ICON)
                .onClick(this::toggleForwarding)
                .size(18, 18)
                .visible(false)
                .entranceAnimation(false)
                .build();
        mountedWidgets.add(mountedWidgets.indexOf(toggleButton), forwardButton);
        refreshForwarding();
    }

    public void updateDownload(ResourceContainerItem item, String status, float percentage) {
        if (downloadProgress == null) throw new IllegalStateException("Resource Card Does Not Show Downloads");
        String iconUrl = item.getIconUrl();
        if (!Objects.equals(downloadIconUrl, iconUrl)) {
            releaseDownloadIcon();
            downloadIconUrl = iconUrl;
            if (iconUrl != null && !iconUrl.isBlank()) {
                downloadIcons = ScreenManager.getInstance().imageAssets();
                downloadIcon = downloadIcons.acquireRemoteImage(iconUrl);
            }
        }
        if (downloadIcon != null) item.setIconId(downloadIcon);
        setResource(item);
        setHint(item.path());
        downloadProgress.updateProgress(status, percentage);
    }

    @Override
    protected void layoutMountedWidgets() {
        if (downloadProgress != null) downloadProgress.setWidth(Math.clamp(getWidth() * 2 / 5, 1, 244));
    }

    @Override
    protected String detailsText(ResourceContainerItem resource) {
        return downloadProgress == null ? super.detailsText(resource) : resource.getDescription();
    }

    @Override
    public boolean canBeFocused() {
        return downloadProgress == null && super.canBeFocused();
    }

    private void releaseDownloadIcon() {
        if (downloadIcon != null) downloadIcons.releaseImage(downloadIcon);
        downloadIcon = null;
        downloadIcons = null;
        downloadIconUrl = null;
    }

    private void refreshForwarding() {
        if (forwardButton == null) return;
        if (getRenderingMode() == RenderingMode.UPDATE) {
            forwardButton.setVisible(false);
            forwardState = null;
            return;
        }
        ResourceForwarding.State state = provider.forwarding().state(resource);
        String name = resource.getName();
        if (Objects.equals(state, forwardState) && Objects.equals(name, forwardName) && forwardBusy == forwardStateBusy) return;
        forwardState = state;
        forwardName = name;
        forwardStateBusy = forwardBusy;
        boolean busy = state.busy() || forwardBusy;
        forwardButton.setVisible(state.visible() || busy);
        forwardButton.setActive(state.visible() && !busy);
        forwardButton.setIcon(busy ? LOADING_ICON : state.connected() ? DISCONNECT_ICON : CONNECT_ICON);
        String hint = forwardBusy && !state.busy() ? "Updating Connection"
                : state.hint().isBlank() ? (state.connected() ? "Disconnect " : "Connect ") + name : state.hint();
        if (!state.address().isBlank() && !hint.contains(state.address())) hint += " | " + state.address();
        forwardButton.setHint(hint);
    }

    private void toggleForwarding() {
        if (cleanedUp || forwardBusy) return;
        ResourceForwarding forwarding = provider.forwarding();
        ResourceForwarding.State state = forwarding.state(resource);
        if (!state.visible() || state.busy()) return;
        long generation = ++forwardGeneration;
        forwardBusy = true;
        refreshForwarding();
        try {
            forwarding.toggle(resource).whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> finishForwarding(generation, failure)));
            refreshForwarding();
        } catch (RuntimeException failure) {
            finishForwarding(generation, failure);
        }
    }

    private void finishForwarding(long generation, Throwable failure) {
        if (cleanedUp || generation != forwardGeneration) return;
        if (failure != null && !cancelled(failure)) Notification.error("Plugin Connection Failed", forwardingFailure(failure), failure);
        if (failure == null) {
            String notice = provider.forwarding().state(resource).notice();
            if (!notice.isBlank()) new Notification("Plugin Settings Saved", notice, Notification.Type.INFO);
        }
        forwardBusy = false;
        refresh();
        if (failure == null && refreshCallback != null) refreshCallback.run();
    }

    private static boolean cancelled(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) if (cause instanceof Async.Cancellation) return true;
        return false;
    }

    private static boolean togglePending(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof ResourceTogglePendingException || cause instanceof ControllerOperations.Uncertain) return true;
        }
        return false;
    }

    private static String forwardingFailure(Throwable failure) {
        return ReProxyManager.failureMessage(failure);
    }

    @Override
    public boolean mouseClicked(ReMouseEvent event) {
        if (downloadProgress != null) return false;
        if (isVisible() && (isActive() || ClickableWhenInactive) && forwardButton.isVisible()
                && isOverHeader(event.x(), event.y()) && forwardButton.isMouseOver(event.x(), event.y())) {
            dispatchMouseClicked(forwardButton, event);
            return event.finish(true);
        }
        return super.mouseClicked(event);
    }

    @Override
    public void setRenderingMode(RenderingMode mode) {
        super.setRenderingMode(mode);
        refreshForwarding();
    }

    @Override
    public void setResource(ResourceContainerItem resource) {
        if (toggleRequest != null && !toggleRequest.isDone() && !toggleFile.matchesFile(resource)
                && !this.resource.continuesToggle(toggleFile, resource)) {
            toggleRequest.cancel();
            toggleRequest = null;
        }
        if (cleanedUp || !ResourceContainerItem.FileIdentity.of(this.resource).matchesFile(resource)) {
            forwardGeneration++;
            forwardBusy = false;
            forwardState = null;
        }
        cleanedUp = false;
        super.setResource(resource);
    }

    @Override
    public void cleanup() {
        releaseDownloadIcon();
        if (toggleRequest != null) toggleRequest.cancel();
        toggleRequest = null;
        cleanedUp = true;
        forwardGeneration++;
        super.cleanup();
    }

    private void showUpdateDialog() {
        if (resource.getProjectId() == null || resource.getProviderName() == null) {
            new Notification("Cannot Check Update", "Resource Has No Project ID", Notification.Type.WARN);
            return;
        }
        provider.checkUpdate(resource).whenComplete((update, failure) -> ScreenManager.getInstance().execute(() -> {
            if (failure != null) {
                Notification.error("Resource Update Check Failed", failure);
                return;
            }
            if (update == null) {
                resource.availableUpdate = null;
                refresh();
                return;
            }
            resource.availableUpdate = update;
            refresh();
            ResourceUpdatePopup.showOne(parentScreen, provider, resource, update, null, refreshCallback);
        }));
    }

    private void open(int button) {
        if (button != 0 || cleanedUp || !resource.hasMarketplaceProject() && !resource.hasPageUrl()) return;
        ScreenManager screens = ScreenManager.getInstance();
        ResourceContainerItem item = resource;
        playSound(Sound.CREATE);
        provider.openResource(parentScreen, item, refreshCallback,
                () -> !cleanedUp && resource == item && screens.isScreenActive(parentScreen));
    }

    @Override
    protected void refreshFromResource() {
        if (provider == null) return;
        super.refreshFromResource();
        refreshForwarding();
        if (getRenderingMode() == RenderingMode.UPDATE) {
            return;
        }
        var toggleCapability = provider.capability(ResourceContainerProvider.CAPABILITY_TOGGLE);
        toggleButton.setActive(toggleCapability.available() && (toggleRequest == null || toggleRequest.isDone()));
        toggleButton.setHint(toggleCapability.available() ? "Toggle Resource" : toggleCapability.detail());
        var updateCapability = provider.capability(ResourceContainerProvider.CAPABILITY_UPDATE_SELECTION);
        updateButton.setActive(updateCapability.available());
        updateButton.setHint(updateCapability.available() ? "Update Available" : updateCapability.detail());
    }

    private static class Adapter implements ResourceAdapter<ResourceContainerItem> {
        private final ResourceContainerProvider provider;
        private InstanceResourceWidget owner;

        private Adapter(ResourceContainerProvider provider) {
            this.provider = provider;
        }

        @Override
        public String name(ResourceContainerItem resource) {
            return resource.getName();
        }

        @Override
        public String description(ResourceContainerItem resource) {
            return resource.getDescription();
        }

        @Override
        public String version(ResourceContainerItem resource) {
            String status = resource.getMetadataStatus();
            if (status == null || status.isBlank()) return resource.getVersion();
            return switch (status) {
                case "pending" -> "Identifying";
                case "unmatched" -> "Not Identified";
                case "failed" -> "Identification Failed";
                case "resolved", "embedded" -> resource.getVersion();
                default -> status;
            };
        }

        @Override
        public String author(ResourceContainerItem resource) {
            return resource.getAuthor();
        }

        @Override
        public Identifier iconId(ResourceContainerItem resource) {
            return resource.getIconId();
        }

        @Override
        public boolean enabled(ResourceContainerItem resource) {
            return resource.isEnabled();
        }

        @Override
        public boolean updateAvailable(ResourceContainerItem resource) {
            return resource.availableUpdate != null;
        }

        @Override
        public void toggle(ResourceContainerItem resource, ToggleWidget toggle, RenderingMode renderingMode) {
            if (renderingMode == RenderingMode.UPDATE || resource.isModpack()) {
                return;
            }
            boolean originalState = resource.isEnabled();
            if (!provider.available(ResourceContainerProvider.CAPABILITY_TOGGLE)) {
                toggle.setValue(originalState);
                return;
            }
            boolean enabled = !originalState;
            if (owner != null && owner.toggleRequest != null && !owner.toggleRequest.isDone()) {
                toggle.setValue(originalState);
                return;
            }
            ResourceContainerItem.FileIdentity file = ResourceContainerItem.FileIdentity.of(resource);
            Async<Void> request = ResourceEnablePopup.toggle(owner == null ? null : owner.parentScreen, provider, resource, enabled);
            if (owner != null) {
                owner.toggleRequest = request;
                owner.toggleFile = file;
            }
            toggle.setValue(originalState);
            toggle.setActive(false);
            request.whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
                if (failure != null && !cancelled(failure)) {
                    if (togglePending(failure)) {
                        new Notification("Resource Toggle Pending", "Refresh To Check Whether The File Changed", Notification.Type.INFO);
                    } else {
                        Notification.error("Resource Toggle Failed", failure);
                    }
                }
                if (owner != null) owner.refresh();
                else {
                    toggle.setValue(resource.isEnabled());
                    toggle.setActive(provider.available(ResourceContainerProvider.CAPABILITY_TOGGLE));
                }
            }));
        }

        @Override
        public void update(ResourceContainerItem resource) {
            if (owner != null) {
                owner.showUpdateDialog();
            }
        }

        @Override
        public void open(ResourceContainerItem resource, int button) {
            if (owner != null) {
                owner.open(button);
            }
        }
    }
}
