package redxax.oxy.remotely.flow.ui;

import redxax.oxy.remotely.flow.ui.studio.StudioScreen;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.ItemSelectorWidget;
import restudio.resync.flow.identity.ServerResourceLocator;

public final class ResourceSelector extends ItemSelectorWidget {
    private final Screen host;
    private AsyncItemSource source;

    private ResourceSelector(Screen host) {
        super(host);
        this.host = host;
    }

    public static final class Builder extends AnimatedWidget.Builder<ResourceSelector, Builder> {
        public Builder(Screen host) {
            super(new ResourceSelector(host));
        }

        @Override
        protected Builder self() {
            return this;
        }

        public Builder asyncItems(Runnable refresh, AsyncItemSource source) {
            widget.setAsyncItems(refresh, source);
            return this;
        }

        public Builder onClose(Runnable action) {
            widget.onClose = action;
            return this;
        }
    }

    @Override
    public void setAsyncItems(Runnable refresh, AsyncItemSource source) {
        this.source = source;
        super.setAsyncItems(refresh, source);
    }

    @Override
    protected boolean entryMiddleClicked(AnimatedWidget entry, ReMouseEvent event) {
        if (!(source instanceof OptionCatalogSelector.ResourceSource resources) || !(entry instanceof IconButton)) return false;
        ServerResourceLocator reference = resources.reference(entry.getMessage());
        if (reference == null || !openReference(host, reference)) return false;
        hide();
        return true;
    }

    public static boolean openReference(Screen host, ServerResourceLocator resource) {
        Screen current = ScreenManager.getInstance().getCurrentScreen();
        StudioScreen studio = host instanceof StudioScreen hosted ? hosted : current instanceof StudioScreen active ? active : null;
        return studio != null && studio.openWorkspaceResource(resource);
    }
}
