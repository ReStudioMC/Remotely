package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.network.DesktopNetworkAccess;
import redxax.oxy.remotely.network.NetworkConfigDocumentKey;
import redxax.oxy.remotely.network.NetworkConfigMutation;
import redxax.oxy.remotely.network.ForwardingMode;
import redxax.oxy.remotely.network.NetworkAttachPreparedPlan;
import redxax.oxy.remotely.network.NetworkCreationPreparedPlan;
import redxax.oxy.remotely.network.NetworkJob;
import redxax.oxy.remotely.network.NetworkJobStatus;
import redxax.oxy.remotely.network.NetworkJobType;
import redxax.oxy.remotely.network.NetworkLifecycleOperation;
import redxax.oxy.remotely.network.NetworkLifecycleStatus;
import redxax.oxy.remotely.network.NetworkMutationAction;
import redxax.oxy.remotely.network.NetworkPreflightStatus;
import redxax.oxy.remotely.network.NetworkPreparedPlan;
import redxax.oxy.remotely.network.NetworkRealmPreparedPlan;
import redxax.oxy.remotely.network.NetworkRoutingPreparedPlan;
import redxax.oxy.remotely.network.NetworkSecretRotationPreparedPlan;
import redxax.oxy.remotely.network.NetworkValidationIssue;
import restudio.rebase.Rebase;
import restudio.rebase.instance.Instance;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.rescreen.Container;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.rescreen.layout.ManagedLayout;
import restudio.rescreen.ui.settings.Setting;
import restudio.rescreen.ui.widgets.AnimatedButton;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.util.Notification;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class NetworkPlanReviewScreen extends ReScreen {
    private final Screen parent;
    private final RemotelyClient remotelyClient;
    private final NetworkPreparedPlan prepared;
    private final NetworkRoutingPreparedPlan routingPrepared;
    private final NetworkRealmPreparedPlan realmPrepared;
    private final NetworkCreationPreparedPlan creationPrepared;
    private final NetworkAttachPreparedPlan attachPrepared;
    private final NetworkSecretRotationPreparedPlan rotationPrepared;
    private List<Instance> instances = List.of();
    private boolean applying;

    public NetworkPlanReviewScreen(Screen parent, RemotelyClient remotelyClient, NetworkPreparedPlan prepared) {
        this.parent = parent;
        this.remotelyClient = remotelyClient;
        this.prepared = prepared;
        this.routingPrepared = null;
        this.realmPrepared = null;
        this.creationPrepared = null;
        this.attachPrepared = null;
        this.rotationPrepared = null;
    }

    public NetworkPlanReviewScreen(Screen parent, RemotelyClient remotelyClient, NetworkRoutingPreparedPlan routingPrepared) {
        this.parent = parent;
        this.remotelyClient = remotelyClient;
        this.prepared = routingPrepared.prepared();
        this.routingPrepared = routingPrepared;
        this.realmPrepared = null;
        this.creationPrepared = null;
        this.attachPrepared = null;
        this.rotationPrepared = null;
    }

    public NetworkPlanReviewScreen(Screen parent, RemotelyClient remotelyClient, NetworkCreationPreparedPlan creationPrepared) {
        this.parent = parent;
        this.remotelyClient = remotelyClient;
        this.prepared = creationPrepared.prepared();
        this.routingPrepared = null;
        this.realmPrepared = null;
        this.creationPrepared = creationPrepared;
        this.attachPrepared = null;
        this.rotationPrepared = null;
    }

    public NetworkPlanReviewScreen(Screen parent, RemotelyClient remotelyClient, NetworkAttachPreparedPlan attachPrepared) {
        this.parent = parent;
        this.remotelyClient = remotelyClient;
        this.prepared = attachPrepared.prepared();
        this.routingPrepared = null;
        this.realmPrepared = null;
        this.creationPrepared = null;
        this.attachPrepared = attachPrepared;
        this.rotationPrepared = null;
    }

    public NetworkPlanReviewScreen(Screen parent, RemotelyClient remotelyClient, NetworkSecretRotationPreparedPlan rotationPrepared) {
        this.parent = parent;
        this.remotelyClient = remotelyClient;
        this.prepared = rotationPrepared.prepared();
        this.routingPrepared = null;
        this.realmPrepared = null;
        this.creationPrepared = null;
        this.attachPrepared = null;
        this.rotationPrepared = rotationPrepared;
    }

    public NetworkPlanReviewScreen(Screen parent, RemotelyClient remotelyClient, NetworkRealmPreparedPlan realmPrepared) {
        this.parent = parent;
        this.remotelyClient = remotelyClient;
        this.prepared = realmPrepared.prepared();
        this.routingPrepared = null;
        this.realmPrepared = realmPrepared;
        this.creationPrepared = null;
        this.attachPrepared = null;
        this.rotationPrepared = null;
    }

    public String getDesktopAppId() {
        return "network-change-review";
    }

    public String getDesktopAppTitle() {
        return "Network Changes";
    }

    public String getDesktopAppIconPath() {
        return "edit.png";
    }

    @Override
    public void init() {
        super.init();
        instances = Rebase.get().getInstanceManager().getAllInstances();
        header().navigation("goback.png", this::back, "Back").confirm("checkmark.png", this::apply, "Apply Changes").build();
        int contentY = 60;
        int contentHeight = Math.max(80, height - contentY - 6);
        Container changes = createContainer("network_review_changes", 6, contentY, width - 12, contentHeight).columns(1).padding(4).verticalSpacing(3).layout(new ManagedLayout()).scrolling(true).backgroundDrawing(true);
        Container issues = createContainer("network_review_issues", 6, contentY, width - 12, contentHeight).columns(1).padding(4).verticalSpacing(3).layout(new ManagedLayout()).scrolling(true).backgroundDrawing(true);
        Map<String, String> servers = new LinkedHashMap<>();
        for (Instance instance : instances) servers.put(instance.getInstanceId(), instance.getName());
        populateChanges(changes, servers);
        populateIssues(issues, servers);
        tabs().addTab("Changes", changes, "edit.png");
        tabs().addTab("Findings", issues, "report.png");
        tabsManager.builder().allowAdd(false).allowClose(false).allowRename(false).allowReorder(false).position(6, 36).size(width - 12, 18).onTabSelected(tab -> setActiveContainer(tab.getContainer())).build();
        Container initial = prepared.plan().canApply() ? changes : issues;
        tabs().setActiveTab(initial);
        setActiveContainer(initial);
    }

    private void populateChanges(Container container, Map<String, String> servers) {
        List<NetworkConfigMutation> changes = prepared.plan().changes();
        Map<NetworkConfigDocumentKey, List<NetworkConfigMutation>> files = new LinkedHashMap<>();
        for (NetworkConfigMutation change : changes) {
            NetworkConfigDocumentKey file = new NetworkConfigDocumentKey(change.instanceId(), change.path());
            files.computeIfAbsent(file, ignored -> new ArrayList<>()).add(change);
        }
        String impact = prepared.plan().restartRequired() ? "Restart Required" : "No Restart Needed";
        String summary = changes.isEmpty() ? "No File Changes" : changes.size() + " Changes · " + files.size() + " Files · " + impact;
        container.addWidget(new AnimatedButton.Builder().label(summary).size(220, 18).active(false).build());
        List<Setting> sections = new ArrayList<>();
        files.forEach((file, edits) -> {
            String title = servers.getOrDefault(file.instanceId(), file.instanceId()) + " / " + file.path();
            Setting.Builder section = new Setting.Builder(title);
            for (NetworkConfigMutation mutation : edits) {
                String before = mutation.displayCurrentValue().isBlank() ? "Unset" : mutation.displayCurrentValue();
                String after = mutation.displayDesiredValue().isBlank() ? "Empty" : mutation.displayDesiredValue();
                String diff = before + " → " + after;
                String label = mutation.description().isBlank() ? mutation.key() : mutation.description();
                String icon = mutation.sensitive() ? "shades.png" : mutation.action() == NetworkMutationAction.REMOVE ? "delete.png" : "edit.png";
                MountableButtonWidget row = new MountableButtonWidget.Builder(label).iconPath(icon).description(diff).hiddenText(mutation.key()).build();
                row.setHint(mutation.key() + " · " + diff);
                row.setSize(220, 30);
                row.setClickableSurface(false);
                section.addRow("", row);
            }
            Setting setting = section.build();
            if (edits.stream().anyMatch(NetworkConfigMutation::restartRequired)) setting.setTitleBadge("Restart Required");
            sections.add(setting);
            container.addWidget(setting);
        });
        bindSearch(container, sections, "Search Changes");
    }

    private void populateIssues(Container container, Map<String, String> servers) {
        List<Setting> sections = new ArrayList<>();
        List<NetworkValidationIssue> issues = prepared.plan().issues();
        if (issues.isEmpty()) container.addWidget(new AnimatedButton.Builder().label("No Findings").size(220, 18).active(false).build());
        for (NetworkValidationIssue.Severity severity : List.of(NetworkValidationIssue.Severity.ERROR, NetworkValidationIssue.Severity.WARNING, NetworkValidationIssue.Severity.INFO)) {
            String title = switch (severity) {
                case ERROR -> "Blocks Changes";
                case WARNING -> "Warnings";
                case INFO -> "Information";
            };
            Setting.Builder group = new Setting.Builder(title);
            int count = 0;
            for (NetworkValidationIssue issue : issues) {
                if (issue.severity() != severity) continue;
                String subject = servers.getOrDefault(issue.subject(), issue.subject());
                MountableButtonWidget row = new MountableButtonWidget.Builder(issue.message()).description(subject)
                        .iconPath(issue.blocksPersistence() ? "report.png" : "info.png").build();
                row.setHint(issue.message() + " · " + issue.code());
                row.setSize(220, 30);
                row.setClickableSurface(false);
                if (issue.blocksPersistence()) row.setAccent(ThemeManager.getAccent("danger"));
                group.addRow("", row);
                count++;
            }
            if (count == 0) continue;
            Setting section = group.build();
            section.setTitleBadge(Integer.toString(count));
            sections.add(section);
            container.addWidget(section);
        }
        bindSearch(container, sections, "Search Findings");
    }

    private void bindSearch(Container container, List<Setting> sections, String placeholder) {
        if (!sections.isEmpty()) {
            SearchMode search = new SearchMode(false);
            search.setPlaceholder(placeholder);
            search.setOnTextChange(query -> {
                sections.forEach(section -> section.filter(query));
                container.updateWidgetPositions();
            });
            search.setOnSearchEnter(search.getOnTextChange());
            container.setSearchMode(search);
        }
        container.updateWidgetPositions();
    }

    private void apply() {
        if (applying) {
            return;
        }
        if (!prepared.plan().canApply()) {
            new Notification("Changes Blocked", "Resolve Blocking Findings", Notification.Type.ERROR);
            return;
        }
        applying = true;
        Notification notification = new Notification.Builder().message("Applying Network").description(prepared.plan().changes().size() + " Changes").type(Notification.Type.INFO).loading(true).autoSlideOut(false).build();
        var operation = creationPrepared != null ? DesktopNetworkAccess.capability(remotelyClient).runPreparedCreation(creationPrepared, instances, "Creation Review") : attachPrepared != null ? DesktopNetworkAccess.capability(remotelyClient).runPreparedAttach(attachPrepared, instances, "Attach Review") : routingPrepared != null ? DesktopNetworkAccess.capability(remotelyClient).runPreparedRouting(routingPrepared, instances, "Routing Review") : realmPrepared != null ? DesktopNetworkAccess.capability(remotelyClient).runPreparedRealms(realmPrepared, instances, "Realm Review") : rotationPrepared != null ? DesktopNetworkAccess.capability(remotelyClient).runPreparedSecretRotation(rotationPrepared, instances, "Secret Rotation Review") : DesktopNetworkAccess.capability(remotelyClient).runPreparedJob(prepared, instances, NetworkJobType.RECONCILE, "Change Review");
        operation.whenComplete((job, throwable) -> ScreenManager.getInstance().execute(() -> finishApply(notification, job, throwable)));
    }

    private void finishApply(Notification notification, NetworkJob job, Throwable throwable) {
        applying = false;
        if (throwable != null) {
            notification.update().message("Network Apply Failed").description(rootMessage(throwable)).cause(throwable).type(Notification.Type.ERROR).loading(false).autoSlideOut(true).commit();
            return;
        }
        if (job == null || job.status() != NetworkJobStatus.SUCCEEDED) {
            notification.update().message("Network Needs Attention").description(job == null ? "Network job did not finish" : job.message()).type(Notification.Type.ERROR).loading(false).autoSlideOut(true).commit();
            return;
        }
        if (creationPrepared != null) {
            startCreatedNetwork(notification);
            return;
        }
        String success = rotationPrepared == null ? "Network Ready" : rotationPrepared.baseNetwork().forwarding().mode() == ForwardingMode.NONE ? "Modern Forwarding Enabled" : "Forwarding Secret Rotated";
        notification.update().message(success).description(job.restartRequired() ? "Restart Affected Servers To Apply Changes" : job.message()).type(Notification.Type.SUCCESS).loading(false).autoSlideOut(true).commit();
        openNetworkManager(job.networkId());
    }

    private void startCreatedNetwork(Notification notification) {
        applying = true;
        var network = DesktopNetworkAccess.capability(remotelyClient).getNetwork(creationPrepared.candidate().networkId()).orElse(null);
        if (network == null) {
            applying = false;
            notification.update().message("Network Commit Failed").description("Created Network Is Unavailable").type(Notification.Type.ERROR).loading(false).autoSlideOut(true).commit();
            return;
        }
        notification.update().message("Starting Network").description(network.name()).type(Notification.Type.INFO).loading(true).autoSlideOut(false).commit();
        DesktopNetworkAccess.capability(remotelyClient).runLifecycle(network, instances, NetworkLifecycleOperation.START, "Network Creation").whenComplete((lifecycle, throwable) -> ScreenManager.getInstance().execute(() -> {
            if (throwable != null || lifecycle == null || lifecycle.status() != NetworkLifecycleStatus.SUCCEEDED) {
                applying = false;
                String detail = throwable != null ? rootMessage(throwable) : lifecycle == null ? "Lifecycle job did not finish" : lifecycle.message();
                notification.update().message("Network Startup Failed").description("Startup Needs Attention • " + detail).cause(throwable).type(Notification.Type.ERROR).loading(false).autoSlideOut(true).commit();
                openNetworkManager(network.networkId());
                return;
            }
            notification.update().message("Checking Join Path").description(network.name()).type(Notification.Type.INFO).loading(true).autoSlideOut(false).commit();
            DesktopNetworkAccess.capability(remotelyClient).getNetwork(network.networkId()).ifPresentOrElse(current -> DesktopNetworkAccess.capability(remotelyClient).runPreflight(current, instances).whenComplete((report, preflightThrowable) -> ScreenManager.getInstance().execute(() -> finishCreatedNetwork(notification, current.networkId(), report == null ? null : report.status(), report == null ? "Preflight did not finish" : report.summary(), preflightThrowable))), () -> ScreenManager.getInstance().execute(() -> finishCreatedNetwork(notification, network.networkId(), null, "Created Network Is Unavailable", null)));
        }));
    }

    private void finishCreatedNetwork(Notification notification, String networkId, NetworkPreflightStatus status, String detail, Throwable throwable) {
        applying = false;
        boolean ready = throwable == null && status == NetworkPreflightStatus.SUCCEEDED;
        notification.update().message(ready ? "Network Ready" : "Network Needs Attention").description(throwable == null ? detail : rootMessage(throwable)).cause(throwable)
                .type(ready ? Notification.Type.SUCCESS : Notification.Type.ERROR).loading(false).autoSlideOut(true).commit();
        openNetworkManager(networkId);
    }

    private void openNetworkManager(String networkId) {
        if (parent instanceof NetworkAttachScreen attach) {
            attach.openNetworkManager();
            return;
        }
        if (parent instanceof NetworkRoutingScreen routing) {
            routing.openNetworkManager();
            return;
        }
        if (parent instanceof NetworkRealmScreen realm) {
            realm.openNetworkManager();
            return;
        }
        client.setScreen(parent);
        if (parent instanceof ServerManagerScreen serverManager) {
            serverManager.showNetworkSettings(networkId);
        }
    }

    private void back() {
        if (!applying && creationPrepared != null) {
            DesktopNetworkAccess.capability(remotelyClient).discardPreparedCreation(creationPrepared);
        }
        if (!applying && rotationPrepared != null) {
            DesktopNetworkAccess.capability(remotelyClient).discardPreparedSecretRotation(rotationPrepared);
        }
        client.setScreen(parent);
    }

    private String rootMessage(Throwable throwable) {
        Throwable current = throwable;
        while (current.getCause() != null) {
            current = current.getCause();
        }
        String message = current.getMessage();
        return message == null || message.isBlank() ? "Network Plan Failed" : message;
    }
}
