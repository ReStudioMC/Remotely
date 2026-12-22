package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.network.DesktopNetworkAccess;
import redxax.oxy.remotely.network.NetworkDefinition;
import redxax.oxy.remotely.network.NetworkMember;
import redxax.oxy.remotely.network.RoutingGroup;
import restudio.rebase.Rebase;
import restudio.rebase.instance.Instance;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.rescreen.Container;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.rescreen.layout.ManagedLayout;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.Notification;

import java.util.List;

public class NetworkRoutingScreen extends ReScreen {
    private final Screen parent;
    private final RemotelyClient remotelyClient;
    private final String networkId;
    private NetworkJoinRules joinRules;
    private NetworkDefinition network;
    private List<RoutingGroup> groups;
    private List<Instance> instances = List.of();
    private boolean preparing;

    public NetworkRoutingScreen(Screen parent, RemotelyClient remotelyClient, String networkId) {
        this.parent = parent;
        this.remotelyClient = remotelyClient;
        this.networkId = networkId;
        enableNavigation(parent, this::close);
    }

    @Override
    public void close() {
        if (preparing || joinRules != null && joinRules.closeEditor()) return;
        ScreenManager.getInstance().goBack(this, parent);
    }

    public String getDesktopAppId() {
        return "network-routing";
    }

    public String getDesktopAppTitle() {
        return "Join Rules";
    }

    public String getDesktopAppIconPath() {
        return "network.png";
    }

    void openNetworkManager() {
        client.setScreen(parent);
        if (parent instanceof ServerManagerScreen serverManager) {
            serverManager.showNetworkSettings(networkId);
        }
    }

    @Override
    public void init() {
        super.init();
        network = DesktopNetworkAccess.capability(remotelyClient).getNetwork(networkId).orElse(null);
        if (network == null) {
            new Notification("Network Unavailable", Notification.Type.ERROR);
            client.setScreen(parent);
            return;
        }
        if (groups == null) groups = List.copyOf(network.routingGroups());
        instances = Rebase.get().getInstanceManager().getAllInstances();
        header().navigation("goback.png", this::close, "Back")
                .tools("plus.png", () -> joinRules.editById(""), "Add Join Rule")
                .confirm("checkmark.png", this::review, "Review Routing").build();
        Container routing = createContainer("network_routing", 6, 38, width - 12, Math.max(80, height - 44)).columns(1).padding(8).verticalSpacing(4).layout(new ManagedLayout()).scrolling(true).backgroundDrawing(true);
        joinRules = new NetworkJoinRules(this, routing, draft -> {
            groups = draft;
            syncRules();
            routing.updateWidgetPositions();
        });
        syncRules();
        SearchMode search = new SearchMode(false);
        search.setPlaceholder("Search Join Rules");
        search.setOnTextChange(query -> {
            joinRules.search(query);
            routing.updateWidgetPositions();
        });
        search.setOnSearchEnter(search.getOnTextChange());
        routing.setSearchMode(search);
        routing.updateWidgetPositions();
        setActiveContainer(routing);
    }

    private void syncRules() {
        joinRules.sync(network, groups, NetworkMember::routeName, member -> Identifier.icon("server.png"));
    }

    private void review() {
        if (preparing || !joinRules.apply()) {
            return;
        }
        preparing = true;
        Notification notification = new Notification.Builder().message("Preparing Routing").description(network.name()).type(Notification.Type.INFO).loading(true).autoSlideOut(false).build();
        DesktopNetworkAccess.capability(remotelyClient).prepareRouting(network, groups, instances).whenComplete((prepared, throwable) -> ScreenManager.getInstance().execute(() -> {
            preparing = false;
            if (throwable != null) {
                notification.update().message("Routing Review Failed").description(rootMessage(throwable)).cause(throwable).type(Notification.Type.ERROR).loading(false).autoSlideOut(true).commit();
                return;
            }
            notification.update().message("Routing Review Ready").description(prepared.prepared().plan().changes().size() + " Changes").type(Notification.Type.SUCCESS).loading(false).autoSlideOut(true).commit();
            client.setScreen(new NetworkPlanReviewScreen(this, remotelyClient, prepared));
        }));
    }

    private String rootMessage(Throwable throwable) {
        Throwable current = throwable;
        while (current.getCause() != null) {
            current = current.getCause();
        }
        String message = current.getMessage();
        return message == null || message.isBlank() ? "Network Routing Failed" : message;
    }
}
