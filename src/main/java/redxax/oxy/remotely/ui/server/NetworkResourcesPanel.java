package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.flow.ui.NetworkReSync;
import redxax.oxy.remotely.network.NetworkDefinition;
import redxax.oxy.remotely.network.NetworkMember;
import redxax.oxy.remotely.ui.server.NetworkOverviewProvider.ServerView;
import redxax.oxy.remotely.ui.server.NetworkResources.Copy;
import redxax.oxy.remotely.ui.server.NetworkResources.Project;
import redxax.oxy.remotely.ui.server.NetworkResources.Server;
import redxax.oxy.remotely.util.TaskSchedulers;
import restudio.rebase.backend.FileExplorerProviders;
import restudio.rebase.backend.TransferSource;
import restudio.rebase.resource.ResourceType;
import restudio.rebase.ui.screens.resources.InstalledResourceIcon;
import restudio.rebase.ui.screens.resources.ResourceContainerItem;
import restudio.rebase.ui.screens.resources.ResourceContainerProvider;
import restudio.rebase.ui.screens.resources.ResourceContainerUpdate;
import restudio.rebase.ui.screens.resources.ResourceEnablePopup;
import restudio.rebase.ui.screens.resources.ResourceUpdatePopup;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.Clock;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.input.ReDropEvent;
import restudio.rescreen.platform.input.ReKey;
import restudio.rescreen.platform.input.ReKeyEvent;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.render.Render;
import restudio.rescreen.theme.ThemeColor;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.rescreen.Container;
import restudio.rescreen.ui.widgets.AnimatedButton;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.ContextMenuWidget;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.ui.widgets.RowWidget;
import restudio.rescreen.ui.widgets.SquareButtonWidget;
import restudio.rescreen.ui.widgets.TabSwitchWidget;
import restudio.rescreen.ui.widgets.ToggleWidget;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.Notification;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

final class NetworkResourcesPanel {
    private static final int MIN_COLUMN = 80;
    private static final int COLUMN_GAP = 8;
    private static final int COLUMN_PADDING = 2;
    private static final int ROW_INSET = 5;
    private static final Duration INVENTORY_TIMEOUT = Duration.ofSeconds(10);
    private record Member(String node, String instance, String server, String name, String scope, boolean proxy, boolean available, boolean supportsReSync) {}
    private record Row(String search, ProjectRow widget) {}
    private record Columns(int size, int width) {}

    private final NetworkOverviewScreen screen;
    private final NetworkOverviewProvider provider;
    private final ServerScreenHost host;
    private final Container container;
    private final BooleanSupplier admitted;
    private final Map<String, String> issues = new LinkedHashMap<>();
    private final Map<String, Boolean> reSync = new LinkedHashMap<>();
    private final Map<String, String> reSyncIssues = new LinkedHashMap<>();
    private String inventoryFailure = "";
    private long metadataDeadline;
    private final Map<String, Object> targets = new LinkedHashMap<>();
    private final List<Server> servers = new ArrayList<>();
    private final List<Row> rows = new ArrayList<>();
    private final Map<String, Server> loaded = new LinkedHashMap<>();
    private final Map<Project, List<Copy>> projects = new LinkedHashMap<>();
    private Columns columns;
    private int page;
    private AnimatedButton empty;
    private final ColumnHeader header = new ColumnHeader();
    private List<ServerView> visibleServers = List.of();
    private ProjectRow lastRow;
    private Server busy;
    private List<ServerView> views = List.of();
    private List<Member> membership = List.of();
    private List<TransferSource> pending = List.of();
    private PopupWidget dialog;
    private String search = "";
    private String progress = "";
    private boolean activated;
    private boolean layoutPending;
    private boolean closed;
    private volatile long generation;
    private volatile long inventoryGeneration;
    private long nextPoll = Long.MAX_VALUE;

    NetworkResourcesPanel(NetworkOverviewScreen screen, NetworkOverviewProvider provider, Container container) {
        this.screen = screen;
        this.provider = provider;
        this.container = container;
        host = provider.serverHost();
        admitted = provider.mutationAdmission();
        screen.addDrawableChild(header);
    }

    void sync(NetworkDefinition network, Map<String, ServerView> instances) {
        List<ServerView> next = new ArrayList<>();
        List<Member> members = new ArrayList<>();
        for (NetworkMember member : network.members()) {
            if (!member.isManaged()) continue;
            ServerView view = instances.get(member.instanceId());
            boolean available = view != null && view.managed();
            if (available) next.add(view);
            members.add(new Member(member.nodeId(), member.instanceId(), available ? view.serverId() : "", available ? view.name() : member.routeName(),
                    available ? view.hostScope() : member.hostScope(), member.isProxy(), available, available && view.supportsReSync()));
        }
        long revision = provider.inventoryGeneration();
        if (membership.equals(members) && inventoryGeneration == revision) return;
        generation++;
        inventoryGeneration = revision;
        membership = List.copyOf(members);
        views = List.copyOf(next);
        targets.clear();
        dismiss();
        progress = "";
        if (activated) load(false);
    }

    void activate() {
        if (closed) return;
        if (!activated) {
            activated = true;
            load(false);
        } else if (layoutPending && screen.container() == container) {
            layout();
        }
    }

    Object target(String instanceId) {
        return accessCurrent() ? targets.get(instanceId) : null;
    }

    Boolean reSyncInstalled(String instanceId) {
        return accessCurrent() ? reSync.get(instanceId) : null;
    }

    String reSyncIssue(String instanceId) {
        if (!accessCurrent()) return "Server Access Changed. Reopen This Network";
        if (!inventoryFailure.isBlank()) return inventoryFailure;
        return issues.getOrDefault(instanceId, reSyncIssues.getOrDefault(instanceId, ""));
    }

    BooleanSupplier configAdmission() {
        long stamp = generation;
        return () -> current(stamp) && !closed;
    }

    void syncConfigurations() {
        for (Row row : rows) row.widget().syncConfiguration();
    }

    void search(String value) {
        search = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
        filter();
    }

    void refresh() {
        if (closed || dialog != null) return;
        activated = true;
        load(true);
    }

    void checkUpdates() {
        check(null, null);
    }

    private void load(boolean force) {
        if (closed || !progress.isBlank()) return;
        long request = ++generation;
        nextPoll = Long.MAX_VALUE;
        targets.clear();
        issues.clear();
        inventoryFailure = "";
        reSync.clear();
        reSyncIssues.clear();
        for (Member member : membership) if (!member.available()) issues.put(member.instance(), "Server Is Unavailable");
        servers.clear();
        projects.clear();
        loaded.clear();
        rows.clear();
        columns = null;
        layoutPending = false;
        visibleServers = List.of();
        busy = null;
        lastRow = null;
        hideHeader();
        header.setWidgets(List.of());
        screen.positionResourceHeader();
        if (host == null || !accessCurrent() || views.isEmpty()) {
            failed(views.isEmpty() ? "No Managed Servers Available" : "Server Access Changed. Reopen This Network");
            return;
        }
        progress = "Loading Plugins And Mods";
        status(progress);
        screen.resourceInventoryChanged();
        bounded(attempt(() -> provider.serverTargets(views))).whenComplete((resolved, failure) -> ui(() -> {
            if (request != generation || closed) return;
            if (failure != null || !accessCurrent()) {
                failed(failure == null ? "Server Access Changed" : message(failure));
                return;
            }
            targets.putAll(resolved);
            Map<ServerView, Async<Server>> loading = new LinkedHashMap<>();
            for (ServerView view : views) loading.put(view, inventory(view, force, request));
            Async.allOf(loading.values().stream().map(task -> task.handle((value, error) -> null)).toArray(Async[]::new))
                    .whenComplete((ignored, error) -> ui(() -> {
                        if (request != generation || closed) return;
                        progress = "";
                        if (!accessCurrent()) {
                            failed("Server Access Changed");
                            return;
                        }
                        loading.forEach((view, task) -> {
                            if (task.failure() != null) issues.put(view.id(), message(task.failure()));
                            else servers.add(task.value());
                        });
                        metadataDeadline = Clock.system().millis() + 30_000;
                        render();
                    }));
        }));
    }

    private void failed(String reason) {
        progress = "";
        inventoryFailure = reason;
        status(reason);
        screen.resourceInventoryChanged();
    }

    private static <T> Async<T> bounded(Async<T> task) {
        return Async.withTimeout(task, TaskSchedulers.current(), INVENTORY_TIMEOUT);
    }

    private Async<Server> inventory(ServerView view, boolean force, long request) {
        Object target = targets.get(view.id());
        if (target == null) return Async.failed(new IllegalStateException("Server Is Unavailable"));
        Async<Server> completion = Async.pending();
        Async<Server> result = bounded(completion);
        attempt(() -> provider.prepareResourceInventory(target)).whenComplete((ignored, failure) -> ui(() -> {
            if (result.isDone()) return;
            if (failure != null) completion.fail(failure);
            else if (closed || !current(request)) completion.cancel();
            else attempt(() -> NetworkResources.load(host, view, target, force)).whenComplete((server, error) -> {
                if (error == null) completion.complete(server);
                else completion.fail(error);
            });
        }));
        return result;
    }

    void tick(long now) {
        if (!closed && columns != null && screen.container() == container) {
            if (columns.size() != columnCount()) layout();
            else if (columns.width() != columnWidth(columns.size())) resizeColumns();
            header.updateBottom();
        }
        if (closed || nextPoll == Long.MAX_VALUE || dialog != null || !progress.isBlank() || !accessCurrent()) return;
        if (now < nextPoll) {
            FrameSchedule.deadline(nextPoll);
            return;
        }
        nextPoll = Long.MAX_VALUE;
        long stamp = generation;
        Map<Server, Async<Server>> loading = new LinkedHashMap<>();
        for (Server server : servers) if (server.pending()) loading.put(server, bounded(attempt(server::refresh)));
        Async.allOf(loading.values().stream().map(task -> task.handle((value, error) -> null)).toArray(Async[]::new))
                .whenComplete((ignored, failure) -> ui(() -> {
                    if (closed || stamp != generation) return;
                    if (!accessCurrent()) {
                        failed("Server Access Changed");
                        return;
                    }
                    if (dialog != null || !progress.isBlank()) {
                        nextPoll = now + 2500;
                        return;
                    }
                    loading.forEach((previous, task) -> {
                        if (task.failure() == null) servers.set(servers.indexOf(previous), task.value());
                        else {
                            servers.remove(previous);
                            issues.put(previous.view().id(), message(task.failure()));
                        }
                    });
                    render();
                }));
    }

    private void render() {
        long now = Clock.system().millis();
        long interval = servers.stream().filter(Server::pending).mapToLong(server -> server.resources().pollIntervalMillis()).min().orElse(0);
        nextPoll = interval <= 0 || now >= metadataDeadline ? Long.MAX_VALUE : Math.min(now + interval, metadataDeadline);
        if (nextPoll != Long.MAX_VALUE) FrameSchedule.deadline(nextPoll);
        reSync.clear();
        reSyncIssues.clear();
        loaded.clear();
        projects.clear();
        for (Server server : servers) {
            loaded.put(server.view().id(), server);
            for (ResourceContainerItem file : server.files()) projects.computeIfAbsent(Project.of(file), ignored -> new ArrayList<>()).add(new Copy(server, file));
            if (!server.view().supportsReSync()) continue;
            String id = server.view().id();
            List<ResourceContainerItem> plugins = server.files().stream().filter(NetworkResourcesPanel::isReSync).toList();
            if (plugins.size() > 1) reSyncIssues.put(id, "Multiple ReSync Plugins Are Installed");
            else if (!plugins.isEmpty() && !plugins.getFirst().isEnabled()) reSyncIssues.put(id, "Enable ReSync In Resources And Retry");
            else if (!plugins.isEmpty() && !plugins.getFirst().pendingFile()) reSync.put(id, true);
            else if (!server.pending()) reSync.put(id, false);
            else if (now >= metadataDeadline) reSyncIssues.put(id, "ReSync Installation Check Timed Out");
        }
        layoutPending = true;
        if (screen.container() == container) layout();
        screen.resourceInventoryChanged();
    }

    private static boolean isReSync(ResourceContainerItem file) {
        return NetworkReSync.matches(file.getType(), file.getName(), file.getRequirements(), file.getVelocityPluginId(), file.getFileName());
    }

    private int columnCount() {
        return Math.clamp((container.getEffectiveWidth() - 172) / (MIN_COLUMN + COLUMN_GAP), 1, views.size());
    }

    private int headerInset(int count) {
        int paging = count < views.size() ? 2 * (18 + COLUMN_GAP) : 0;
        return paging + container.getPadding() + ROW_INSET;
    }

    private int columnWidth(int count) {
        int width = container.getEffectiveWidth();
        int details = Math.clamp(width * 2 / 5, 176, 340);
        int preferred = Math.clamp((width - details) / count - COLUMN_GAP, MIN_COLUMN, 148);
        int inline = (screen.resourceHeaderSpace() - headerInset(count)) / visibleServers.size() - COLUMN_GAP;
        return inline >= MIN_COLUMN ? Math.min(preferred, inline) : preferred;
    }

    private void resizeColumns() {
        columns = new Columns(columns.size(), columnWidth(columns.size()));
        for (Row row : rows) for (AnimatedWidget cell : row.widget().mountedWidgets) cell.setWidth(columns.width());
        container.updateWidgetPositions();
        screen.positionResourceHeader();
    }

    int headerWidth() {
        if (columns == null || visibleServers.isEmpty()) return 0;
        return visibleServers.size() * (columns.width() + COLUMN_GAP) + headerInset(columns.size());
    }

    void hideHeader() {
        if (!header.isVisible()) return;
        screen.releaseWidgetInput(header);
        header.setVisible(false);
    }

    void positionHeader(int y) {
        int available = headerWidth();
        if (available == 0 || closed) {
            hideHeader();
            return;
        }
        int right = container.getX() + container.getEffectiveWidth();
        int x = right - available + COLUMN_GAP;
        header.setWidth(right - container.getPadding() - ROW_INSET - x);
        header.setPosition(x, y);
        header.setVisible(true);
        header.updateBottom();
    }

    private final class ColumnHeader extends RowWidget {
        private int bottom;

        private ColumnHeader() {
            super(0, 0, 1, 18);
            setPadding(COLUMN_GAP);
            setPriority(2);
            entranceAnimationEnabled = false;
            setVisible(false);
        }

        private void updateBottom() {
            int end = lastRow == null ? getY() + getHeight() + 4 : lastRow.getY() + lastRow.getHeight() + 2;
            int minimum = getY() + getHeight() + 4;
            int next = Math.max(minimum, Math.min(end, container.getY() + container.getHeight() - 1));
            if (bottom == next) return;
            bottom = next;
            invalidatePaint();
        }

        @Override
        protected void drawContent(IDrawContext context, int mouseX, int mouseY) {
            int top = getY() - COLUMN_PADDING;
            int background = ThemeManager.getColor(ThemeColor.inClickableBackground);
            int border = ThemeManager.getColor(ThemeColor.inClickableBorder);
            int start = Math.min(bottom, container.getContentTop() + 1);
            for (var widget : getWidgets()) {
                if (!(widget instanceof Cell cell)) continue;
                int left = cell.getX() - COLUMN_PADDING;
                int width = cell.getWidth() + COLUMN_PADDING * 2;
                context.fill(left, top, left + width, start, background);
                Render.drawInnerBorder(context, left, top, width, bottom - top, border);
                Render.drawOuterBorder(context, left, top, width, bottom - top, background);
            }
            super.drawContent(context, mouseX, mouseY);
        }
    }

    private void layout() {
        layoutPending = false;
        int count = columnCount();
        page = Math.clamp(page, 0, (views.size() - 1) / count);
        int start = page * count;
        visibleServers = views.subList(start, Math.min(views.size(), start + count));
        columns = new Columns(count, columnWidth(count));
        List<AnimatedWidget> names = new ArrayList<>();
        if (count < views.size()) {
            names.add(pageButton("goback.png", "Previous Servers", -1, page > 0));
            names.add(pageButton("goforward.png", "Next Servers", 1, start + count < views.size()));
        }
        for (ServerView view : visibleServers) {
            Server server = loaded.get(view.id());
            Runnable browse = server == null ? null : () -> {
                if (ready() && loaded.get(view.id()) == server) server.resources().openBrowser(screen);
            };
            names.add(new Cell(columns.width(), view.name(), serverIcon(view), "", () -> screen.resourceServerMenu(view, browse)));
        }
        header.setWidgets(names);
        for (AnimatedWidget name : names) if (name instanceof SquareButtonWidget) header.setFixedWidth(name, () -> 18);
        updateHeadings(busy);
        rows.clear();
        projects.entrySet().stream().sorted(Comparator.comparing(entry -> entry.getValue().getFirst().file().getName(), String.CASE_INSENSITIVE_ORDER))
                .forEach(entry -> addProject(entry.getKey(), List.copyOf(entry.getValue()), visibleServers));
        List<AnimatedWidget> widgets = new ArrayList<>();
        rows.forEach(row -> widgets.add(row.widget()));
        empty = label("");
        widgets.add(empty);
        for (ServerView view : views) if (issues.containsKey(view.id())) widgets.add(label(view.name() + " · " + issues.get(view.id())));
        container.replaceWidgets(widgets);
        filter();
        screen.positionResourceHeader();
    }

    private void updateHeadings(Server active) {
        busy = active;
        int index = 0;
        for (var widget : header.getWidgets()) {
            if (!(widget instanceof Cell cell)) continue;
            ServerView view = visibleServers.get(index++);
            Server server = loaded.get(view.id());
            boolean working = server != null && !progress.isBlank() && (active == null || server == active);
            String summary = server == null ? issues.get(view.id()) : server.software() + " · " + server.files().size() + " Installed";
            cell.setHint(view.name() + " · Server Actions\n" + (working ? progress : summary));
            cell.setIcon(working ? Identifier.icon("update.png") : serverIcon(view));
        }
    }

    private SquareButtonWidget pageButton(String icon, String hint, int delta, boolean enabled) {
        SquareButtonWidget button = action(icon, hint, () -> {
            page += delta;
            layout();
        });
        button.setActive(enabled);
        return button;
    }

    private void addProject(Project project, List<Copy> copies, List<ServerView> visible) {
        ProjectRow widget = new ProjectRow(project, copies);
        String index = copies.stream().map(copy -> copy.file().getName() + " " + copy.file().getFileName() + " " + copy.server().name() + " " + copy.version())
                .collect(Collectors.joining(" ")) + " " + project.type().getDisplayName();
        for (ServerView view : visible) widget.addMountedWidget(cell(widget, view));
        rows.add(new Row(index.toLowerCase(Locale.ROOT), widget));
    }

    private final class ProjectRow extends MountableButtonWidget {
        private final List<Copy> copies;
        private final List<Copy> plugins;
        private final InstalledResourceIcon artwork;
        private final String summary;

        private ProjectRow(Project project, List<Copy> copies) {
            super(copies.getFirst().file().getName(), "", "", new ArrayList<>(), null);
            entrySurface = true;
            this.copies = copies;
            plugins = project.type() == ResourceType.PLUGIN ? copies.stream().filter(copy -> !copy.server().view().proxy() && !isReSync(copy.file())).toList() : List.of();
            Copy cover = copies.stream().filter(copy -> copy.file().getIconAsset() != null || copy.file().getIconUrl() != null || copy.file().hasMarketplaceProject()).findFirst().orElse(copies.getFirst());
            artwork = new InstalledResourceIcon(cover.server().resources(), cover.file(), () -> setIcon(cover.file().getIconId()));
            setIcon(cover.file().getIconId());
            long installed = copies.stream().map(copy -> copy.server().view().id()).distinct().count();
            long available = servers.stream().filter(server -> copies.stream().anyMatch(copy -> copy.server() == server || copy.incompatible(server).isBlank())).count();
            boolean different = copies.stream().map(copy -> copy.file().getVersion()).filter(version -> version != null && !version.isBlank() && !"N/A".equals(version))
                    .distinct().limit(2).count() > 1;
            summary = (project.type() == ResourceType.MOD ? "Mod" : "Plugin") + " · " + (different ? "Mixed Versions" : installed + " of " + available);
            syncConfiguration();
            setHeight(30);
            iconPadding = 4;
            entranceAnimationEnabled = false;
            mountedGap(COLUMN_GAP);
            headerPadding(ROW_INSET);
        }

        private void syncConfiguration() {
            String shared = plugins.isEmpty() ? "" : screen.sharedPluginConfig(plugins);
            setDescription(shared.isBlank() ? summary : summary + " · " + shared);
            setHint(shared);
        }

        @Override
        protected void prepareContent(int mouseX, int mouseY) {
            artwork.ensure();
            super.prepareContent(mouseX, mouseY);
        }

        @Override
        protected void drawContent(IDrawContext context, int mouseX, int mouseY) {
            int background = ThemeManager.getColor(ThemeColor.inClickableBackground);
            int top = getY() - container.getPadding();
            int bottom = getY() + getHeight() + COLUMN_PADDING;
            for (var cell : mountedWidgets) {
                context.fill(cell.getX() - COLUMN_PADDING + 1, top, cell.getX() + cell.getWidth() + COLUMN_PADDING - 1, bottom, background);
            }
            super.drawContent(context, mouseX, mouseY);
        }

        @Override
        public void onClick(double x, double y, int button) {
            if (button == 0 || button == 1) menu(copies, plugins, null);
        }

        @Override
        public void cleanup() {
            artwork.reset();
            super.cleanup();
        }
    }

    private static final class Cell extends IconButton {
        Cell(int width, String label, Identifier icon, String hint, Runnable action) {
            super(0, 0, width, 18, label, icon);
            retainContentPaint();
            retainLayout(false);
            entranceAnimationEnabled = false;
            iconSize = 14;
            centered = true;
            setHint(hint);
            if (action == null) {
                transparent = true;
                animateElevation = false;
                setActive(false);
                setCursorHoverReactive(false);
            } else {
                useHighlightSurface();
                setOnClick(action);
                setOnRightClick(event -> action.run());
            }
        }

        @Override
        public boolean keyPressed(ReKeyEvent event) {
            if (active && isFocused() && (event.key() == ReKey.ENTER || event.key() == ReKey.KP_ENTER || event.key() == ReKey.SPACE)) {
                action.run();
                return event.finish(true);
            }
            return super.keyPressed(event);
        }
    }

    private Cell cell(ProjectRow row, ServerView view) {
        List<Copy> copies = row.copies;
        Server server = loaded.get(view.id());
        List<Copy> installed = copies.stream().filter(copy -> copy.server() == server).toList();
        if (installed.isEmpty()) {
            if (server == null) return new Cell(columns.width(), "Unavailable", null, view.name() + " · " + issues.get(view.id()), null);
            if (copies.stream().noneMatch(copy -> copy.incompatible(server).isBlank())) {
                return new Cell(columns.width(), "-", null, view.name() + " · " + copies.getFirst().incompatible(server), null);
            }
            return new Cell(columns.width(), "+", null, "Install " + row.name + " On " + view.name(), () -> chooseCopy(copies, server));
        }
        Copy copy = installed.getFirst();
        String release = installed.size() > 1 ? installed.size() + " Copies" : copy.version();
        String detail = view.name() + " · " + release + " · " + copy.file().getFileName();
        if (!copy.file().isEnabled()) detail += " · Disabled";
        if (copy.file().pendingFile()) detail += " · Pending";
        Runnable actions = () -> {
            if (installed.size() > 1) chooseCopy(installed, null);
            else menu(copies, row.plugins, copy);
        };
        Identifier state = copy.file().pendingFile() ? Identifier.icon("update.png") : copy.file().isEnabled() ? null : Identifier.icon("stop.png");
        return new Cell(columns.width(), release, state, detail, actions);
    }

    private void menu(List<Copy> copies, List<Copy> plugins, Copy focus) {
        if (!ready()) return;
        ContextMenuWidget.Builder menu = new ContextMenuWidget.Builder(screen);
        Copy target = focus == null ? copies.getFirst() : focus;
        Server server = target.server();
        ResourceContainerItem resource = target.file();
        String name = resource.getName();
        if (focus == null) menu.addIconItem("Sync Across Servers", "copy.png", () -> chooseCopy(copies, null), name);
        else if (resource.isEnabled() && !resource.pendingFile()) menu.addIconItem("Sync From " + server.name(), "copy.png", () -> chooseCopy(List.of(target), null), target.version());
        String configAction = plugins.isEmpty() || screen.sharedPluginConfig(plugins).isEmpty() ? "Share Plugin Config" : "Edit Config Sync";
        if (!plugins.isEmpty() && (focus == null || plugins.contains(focus))) menu.addIconItem(configAction, "link.png", () -> {
            if (!ready() || !current(plugins)) return;
            List<Copy> ordered = new ArrayList<>(plugins);
            if (focus != null && ordered.remove(focus)) ordered.addFirst(focus);
            screen.sharePluginConfig(ordered);
        }, name);
        menu.addIconItem("Check For Updates", "update.png", () -> check(Project.of(resource), focus == null ? null : server), focus == null ? name : server.name());
        if (focus != null && !resource.pendingFile() && server.resources().available(ResourceContainerProvider.CAPABILITY_TOGGLE)) {
            boolean enable = !resource.isEnabled();
            String action = enable ? "Enable" : "Disable";
            menu.addIconItem(action + " On " + server.name(), enable ? "start.png" : "stop.png", () -> {
                if (ready() && current(List.of(target))) execute(action, List.of(server), destination -> ResourceEnablePopup.toggle(screen, destination.resources(), resource, enable), () -> {});
            }, resource.getFileName());
        }
        if (resource.hasMarketplaceProject() || resource.hasPageUrl()) menu.addIconItem("View Resource", "resources.png", () -> {
            if (!ready() || !current(List.of(target))) return;
            long stamp = generation;
            server.resources().openResource(screen, resource, () -> load(true), () -> current(stamp) && !closed && screen.container() == container
                    && ScreenManager.getInstance().isScreenActive(screen));
        }, name);
        screen.showContextMenu(screen.getMouseX(), screen.getMouseY(), menu);
    }

    private void filter() {
        if (columns == null) return;
        lastRow = null;
        for (Row row : rows) {
            boolean visible = row.search().contains(search);
            row.widget().setVisible(visible);
            if (visible) lastRow = row.widget();
        }
        empty.setMessage(search.isBlank() ? "No Installed Plugins Or Mods" : "No Matching Plugins Or Mods");
        empty.setVisible(lastRow == null);
        container.updateWidgetPositions();
        header.updateBottom();
    }

    private static AnimatedButton label(String text) {
        return new AnimatedButton.Builder().label(text).transparent(true).active(false).size(100, 18).build();
    }

    private void status(String text) {
        container.replaceWidgets(List.of(label(text)));
    }

    private boolean current(List<Copy> copies) {
        if (copies.stream().allMatch(copy -> loaded.get(copy.server().view().id()) == copy.server())) return true;
        warn("Resources Changed. Choose A Current File");
        return false;
    }

    private void chooseCopy(List<Copy> sources, Server preferred) {
        if (!ready() || !current(sources)) return;
        List<Copy> copies = sources.stream().filter(copy -> copy.file().isEnabled() && !copy.file().pendingFile() && NetworkResources.jar(copy.file().getFileName())
                && (preferred == null || copy.blocked(preferred).isBlank())).toList();
        if (copies.isEmpty()) {
            warn(preferred == null ? "Select An Enabled JAR File" : sources.getFirst().blocked(preferred));
            return;
        }
        if (copies.size() == 1) {
            syncFile(copies.getFirst(), preferred);
            return;
        }
        PopupWidget.Builder builder = popup("Copy From");
        for (Copy copy : copies) {
            String filename = copy.file().getFileName();
            String title = filename.contains(copy.version()) ? copy.server().name() : copy.server().name() + " · " + copy.version();
            MountableButtonWidget button = new MountableButtonWidget.Builder(title)
                    .description(filename).icon(serverIcon(copy.server().view())).onClick(() -> {
                        dismiss();
                        syncFile(copy, preferred);
                    }).build();
            builder.addRow("", button);
        }
        show(builder);
    }

    private void syncFile(Copy copy, Server preferred) {
        if (!copy.file().isEnabled() || copy.file().pendingFile() || !NetworkResources.jar(copy.file().getFileName())) {
            warn("Select An Enabled JAR File");
            return;
        }
        PopupWidget.Builder builder = popup("Sync " + copy.file().getName());
        builder.addRow(copy.server().name() + "  →  " + copy.file().getFileName());
        Map<Server, Choice> selected = new LinkedHashMap<>();
        for (Server server : servers) {
            if (server == copy.server()) continue;
            String blocked = copy.blocked(server);
            List<ResourceContainerItem> installed = server.matches(Project.of(copy.file()));
            String action = installed.isEmpty() ? "Install " + copy.version() : "Replace " + installed.getFirst().getFileName();
            Choice toggle = new Choice(server);
            toggle.configure(action, blocked, installed.isEmpty() && (preferred == null || preferred == server));
            builder.addRow("", toggle.row);
            selected.put(server, toggle);
        }
        if (selected.isEmpty()) builder.addRow("No Other Managed Servers");
        else builder.addRow("", button("Sync Selected", "copy.png", () -> {
            List<Server> destinations = selected(selected);
            if (destinations.isEmpty()) return;
            dismiss();
            long stamp = generation;
            execute("Sync", destinations, server -> copy.sync(screen, host, server, () -> current(stamp)), () -> {});
        }));
        show(builder);
    }

    void pick() {
        if (!ready()) return;
        if (!FileExplorerProviders.transferPickerAvailable()) {
            warn("Drop Plugin Or Mod JARs On The Resources Tab");
            return;
        }
        long stamp = generation;
        FileExplorerProviders.pickTransferSources(sources -> ui(() -> install(stamp, sources)));
    }

    void filesDropped(ReDropEvent event) {
        if (event == null || event.files().isEmpty() || !ready()) return;
        long stamp = generation;
        Async.supplyAsync(() -> FileExplorerProviders.transferSources(event.files())).whenComplete((sources, failure) -> ui(() -> {
            if (failure != null || sources.size() != event.files().size()) {
                if (sources != null) sources.forEach(TransferSource::close);
                warn("Select Plugin Or Mod JARs");
                return;
            }
            install(stamp, sources);
        }));
    }

    private void install(long stamp, List<TransferSource> sources) {
        if (sources == null || sources.isEmpty()) return;
        if (closed || !current(stamp) || !ready()) {
            sources.forEach(TransferSource::close);
            return;
        }
        if (sources.stream().anyMatch(source -> !NetworkResources.jar(source.name()))
                || sources.stream().map(source -> NetworkResources.fileFamily(source.name())).distinct().count() != sources.size()) {
            sources.forEach(TransferSource::close);
            warn("Choose One JAR Per Plugin Or Mod");
            return;
        }
        pending = List.copyOf(sources);
        PopupWidget.Builder builder = popup("Install On Servers");
        for (TransferSource source : pending) builder.addRow(source.name());
        ResourceType[] type = {servers.stream().anyMatch(server -> !server.view().proxy() && NetworkResources.accepts(server, ResourceType.PLUGIN, pending))
                ? ResourceType.PLUGIN : ResourceType.MOD};
        Map<Server, Choice> selected = new LinkedHashMap<>();
        Runnable refresh = () -> selected.forEach((server, toggle) -> {
            String conflict = NetworkResources.conflict(server, type[0], pending);
            long replacing = pending.stream().filter(source -> server.files().stream()
                    .anyMatch(file -> file.getType() == type[0] && source.name().equalsIgnoreCase(file.getFileName()))).count();
            long adding = pending.size() - replacing;
            List<String> changes = new ArrayList<>();
            if (adding > 0) changes.add("Install " + adding + (adding == 1 ? " File" : " Files"));
            if (replacing > 0) changes.add("Replace " + replacing + (replacing == 1 ? " File" : " Files"));
            toggle.configure(String.join(" · ", changes), conflict, !server.view().proxy() && replacing == 0);
        });
        builder.addRow("Install As", new TabSwitchWidget.Builder().options(List.of("Plugins", "Mods")).currentIndex(type[0] == ResourceType.PLUGIN ? 0 : 1).size(140, 18).onChange(index -> {
            type[0] = index == 0 ? ResourceType.PLUGIN : ResourceType.MOD;
            refresh.run();
        }).build());
        for (Server server : servers) {
            Choice toggle = new Choice(server);
            selected.put(server, toggle);
            builder.addRow("", toggle.row);
        }
        refresh.run();
        builder.addRow("", button("Install Selected", "plus.png", () -> {
            List<Server> destinations = selected(selected);
            if (destinations.isEmpty()) return;
            List<TransferSource> files = pending;
            pending = List.of();
            dismiss();
            execute("Install", destinations, server -> NetworkResources.install(host, server, type[0], files, () -> current(stamp)),
                    () -> files.forEach(TransferSource::close));
        }));
        show(builder);
    }

    private void check(Project project, Server only) {
        if (!ready()) return;
        long stamp = generation;
        progress = "Checking For Updates";
        updateHeadings(only);
        Map<Server, Async<ResourceContainerProvider.UpdateCheck>> checks = new LinkedHashMap<>();
        for (Server server : servers) {
            if (only != null && server != only) continue;
            List<ResourceContainerItem> files = project == null ? server.files() : server.matches(project);
            if (!files.isEmpty()) checks.put(server, attempt(() -> server.resources().checkUpdateResult(files, (now, total) -> {})));
        }
        Async.allOf(checks.values().stream().map(check -> check.handle((value, error) -> null)).toArray(Async[]::new))
                .whenComplete((ignored, failure) -> ui(() -> {
                    if (closed || generation != stamp) return;
                    progress = "";
                    updateHeadings(null);
                    if (accessCurrent()) review(checks, stamp);
                }));
    }

    private void review(Map<Server, Async<ResourceContainerProvider.UpdateCheck>> checks, long stamp) {
        PopupWidget.Builder builder = popup("Update Resources").setResizable(true).setAntiOutOfBound(true).rowGap(2).padding(8);
        Map<Server, ResourceUpdatePopup.Section> sections = new LinkedHashMap<>();
        long total = checks.values().stream().filter(task -> task.failure() == null).mapToLong(task -> task.value().updates().size()).sum();
        for (var entry : checks.entrySet()) {
            Server server = entry.getKey();
            var result = entry.getValue();
            if (result.failure() != null) {
                builder.addRow(server.name() + " · " + message(result.failure()));
                continue;
            }
            var value = result.value();
            List<ResourceContainerUpdate> updates = new ArrayList<>();
            for (ResourceContainerItem file : server.files()) {
                var version = value.updates().get(ResourceContainerItem.updateKey(file));
                if (version != null) updates.add(new ResourceContainerUpdate(file, version));
            }
            if (!updates.isEmpty()) sections.put(server, ResourceUpdatePopup.addSection(screen, builder, server.view().id(), server.name(), server.resources(), updates, total == 1));
            else if (value.unchecked() == 0 && value.warning().isBlank()) builder.addRow(server.name() + " · No Updates Found");
            if (value.unchecked() > 0 || !value.warning().isBlank()) builder.addRow(server.name() + " · " + value.unchecked() + " Unchecked" + (value.warning().isBlank() ? "" : " · " + value.warning()));
        }
        if (checks.isEmpty()) builder.addRow("No Installed Plugins Or Mods");
        if (!sections.isEmpty()) builder.addRow("", button("Update Selected", "download.png", () -> {
            Map<Server, List<ResourceContainerUpdate>> changes = new LinkedHashMap<>();
            sections.forEach((server, section) -> {
                List<ResourceContainerUpdate> selected = section.selected();
                if (!selected.isEmpty()) changes.put(server, selected);
            });
            if (changes.isEmpty()) {
                warn("Select An Update");
                return;
            }
            dismiss();
            execute("Update", List.copyOf(changes.keySet()), server -> NetworkResources.update(screen, server, changes.get(server), sections.get(server).backup(), () -> current(stamp)), () -> {});
        }));
        show(builder);
    }

    private void execute(String action, List<Server> selected, Function<Server, Async<Void>> operation, Runnable cleanup) {
        long stamp = generation;
        progress = action;
        Map<String, String> failures = new LinkedHashMap<>();
        Async<Void> batch = Async.completed(null);
        for (Server server : selected) {
            batch = batch.thenCompose(ignored -> {
                Async<Void> next = Async.pending();
                ui(() -> {
                    if (!closed && stamp == generation) updateHeadings(server);
                    attempt(() -> {
                        if (!current(stamp)) throw new IllegalStateException("Server Access Changed");
                        return operation.apply(server);
                    }).whenComplete((value, failure) -> {
                        if (failure != null) failures.put(server.view().id(), server.name() + " · " + message(failure));
                        next.complete(null);
                    });
                });
                return next;
            });
        }
        batch.whenComplete((ignored, failure) -> ui(() -> {
            cleanup.run();
            String summary = (selected.size() - failures.size()) + " Of " + selected.size() + " Servers Complete";
            if (failures.isEmpty()) new Notification(action + " Complete", summary + ". Restart To Load Changes.", Notification.Type.SUCCESS);
            else new Notification(action + " Incomplete", summary + "\n" + String.join("\n", failures.values()), Notification.Type.WARN);
            if (closed || stamp != generation) return;
            progress = "";
            load(true);
        }));
    }

    private boolean accessCurrent() {
        return inventoryGeneration == provider.inventoryGeneration() && admitted.getAsBoolean();
    }

    private boolean current(long stamp) {
        return stamp == generation && accessCurrent();
    }

    private boolean ready() {
        if (closed || dialog != null && dialog.isVisible()) return false;
        if (!accessCurrent()) warn("Server Access Changed. Reopen The Network");
        else if (!progress.isBlank()) warn(progress);
        else if (servers.isEmpty()) warn("No Managed Servers Available");
        else return true;
        return false;
    }

    private PopupWidget.Builder popup(String title) {
        return new PopupWidget.Builder(title).width(Math.min(390, Math.max(1, screen.width - 24))).scrolling(true).setExpandWithDropdowns(false).onClose(this::dismiss);
    }

    private void show(PopupWidget.Builder builder) {
        dialog = builder.build();
        dialog.setOwnerScreen(screen);
        dialog.fitContentHeight(Math.min(340, Math.max(70, screen.height * 3 / 4)));
        dialog.centerOnOwner();
        screen.addDrawableChild(dialog);
        dialog.show();
    }

    private void dismiss() {
        pending.forEach(TransferSource::close);
        pending = List.of();
        if (dialog != null) dialog.hide();
        dialog = null;
    }

    void close() {
        closed = true;
        screen.remove(header);
        dismiss();
        targets.clear();
    }

    private static Identifier serverIcon(ServerView view) {
        return view.icon() == null ? Identifier.icon("server.png") : view.icon();
    }

    private static final class Choice {
        private final ToggleWidget value = new ToggleWidget.Builder().build();
        private final MountableButtonWidget row;
        private final String software;

        Choice(Server server) {
            software = server.software();
            row = new MountableButtonWidget.Builder(server.name()).icon(serverIcon(server.view()))
                    .description(software).addWidget(value).onClick(value::toggle).build();
        }

        void configure(String action, String blocked, boolean selected) {
            boolean enabled = blocked.isBlank();
            row.setDescription(software + " · " + (enabled ? action : blocked));
            row.setActive(enabled);
            value.setActive(enabled);
            value.setValue(enabled && selected);
        }

        boolean selected() {
            return value.active && value.getValue();
        }
    }

    private static List<Server> selected(Map<Server, Choice> choices) {
        List<Server> servers = choices.entrySet().stream().filter(entry -> entry.getValue().selected()).map(Map.Entry::getKey).toList();
        if (servers.isEmpty()) warn("Select At Least One Server");
        return servers;
    }

    private static IconButton button(String label, String icon, Runnable callback) {
        return new IconButton.Builder().label(label).imagePath(icon).centered(true).size(120, 18).animateElevation(false).onClick(callback).build();
    }

    private static SquareButtonWidget action(String icon, String hint, Runnable callback) {
        return new SquareButtonWidget.Builder().imagePath(icon).hint(hint).hintDelay(0.15f).size(18, 18)
                .animateElevation(false).onClick(callback).build();
    }

    private static void warn(String reason) {
        new Notification("Network Resources", reason, Notification.Type.WARN);
    }

    private static String message(Throwable error) {
        while (error.getCause() != null && error != error.getCause()) error = error.getCause();
        return error.getMessage() == null || error.getMessage().isBlank() ? "Resources Unavailable" : error.getMessage();
    }

    private static void ui(Runnable action) {
        ScreenManager.getInstance().execute(action);
    }

    private static <T> Async<T> attempt(Supplier<Async<T>> operation) {
        return Async.supply(operation).thenCompose(task -> task);
    }
}
