package redxax.oxy.remotely.session;

import redxax.oxy.remotely.ui.server.containers.PlayersContainer;
import redxax.oxy.remotely.ui.server.ResourceContainerAdapter;
import redxax.oxy.remotely.ui.server.ServerScreenHost;
import restudio.rebase.ui.widgets.TerminalWidget;

public class TerminalSession {
    private final Object tabId;
    private Object instance;
    private String localTerminalId;
    private boolean isLocalTerminalMode;

    private TerminalWidget terminalWidget;
    private TerminalSessionManager.ViewLease lease;
    private ServerScreenHost host;
    private ResourceContainerAdapter resourceContainer;
    private PlayersContainer playersContainer;

    public TerminalSession(Object tabId, Object instance, String localTerminalId) {
        this.tabId = tabId;
        this.instance = instance;
        this.localTerminalId = localTerminalId;
        this.isLocalTerminalMode = (instance == null);
    }

    public Object getTabId() { return tabId; }
    public Object getInstance() { return instance; }
    public void setInstance(Object instance) {
        this.instance = instance;
        this.isLocalTerminalMode = instance == null;
    }
    public String getLocalTerminalId() { return localTerminalId; }
    public boolean isLocalTerminalMode() { return isLocalTerminalMode; }

    public TerminalWidget getTerminalWidget() { return terminalWidget; }
    public void setTerminalWidget(TerminalWidget terminalWidget) { this.terminalWidget = terminalWidget; }

    void setLease(TerminalSessionManager.ViewLease lease) { this.lease = lease; }
    public TerminalSessionManager.ViewLease lease() { return lease; }
    public boolean current() { return lease != null && lease.current(); }
    public void close() { if (lease != null) lease.close(); }
    public void setHost(ServerScreenHost host) { this.host = host; }
    public ServerScreenHost host() { return host; }

    public ResourceContainerAdapter getResourceContainer() { return resourceContainer; }
    public void setResourceContainer(ResourceContainerAdapter resourceContainer) { this.resourceContainer = resourceContainer; }

    public PlayersContainer getPlayersContainer() { return playersContainer; }
    public void setPlayersContainer(PlayersContainer playersContainer) { this.playersContainer = playersContainer; }

    public void cleanup() {
        host = null;
        try { if (resourceContainer != null) resourceContainer.cleanup(); }
        finally {
            resourceContainer = null;
            try { if (playersContainer != null) playersContainer.cleanup(); }
            finally { playersContainer = null; }
        }
    }
}
