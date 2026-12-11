package redxax.oxy.remotely.agent.ui;

import redxax.oxy.remotely.agent.resync.ReSyncAgentScope;
import redxax.oxy.remotely.RemotelyServerApi;
import redxax.oxy.remotely.data.flow.FlowManager;
import redxax.oxy.remotely.data.flow.ReSyncFlowClient.ReadinessState;
import redxax.oxy.remotely.data.player.model.PlayerHead;
import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
import redxax.oxy.remotely.ui.server.ServerIconProvider;
import redxax.oxy.remotely.ui.server.ServerScreenHost;
import redxax.oxy.remotely.ui.widgets.InstanceResourceWidget;
import redxax.oxy.remotely.ui.widgets.management.PlayerEntryWidget;
import redxax.oxy.remotely.ui.widgets.management.PlayerManagerController;
import restudio.rebase.instance.Instance;
import restudio.rebase.instance.InstanceManager;
import restudio.rebase.instance.InstanceState;
import restudio.rebase.agent.server.AgentServerRegistry;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.backend.feature.ControllerUiAccess;
import restudio.rebase.controller.ControllerAssociation;
import restudio.rebase.controller.ControllerBinding;
import restudio.rebase.controller.ControllerFeature;
import restudio.rebase.controller.ControllerOwner;
import restudio.rebase.controller.ControllerReady;
import restudio.rebase.content.ContentService;
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.rebase.resource.ResourceType;
import restudio.rebase.rewind.RewindFeatures;
import restudio.rebase.ui.screens.resources.ResourceContainerItem;
import restudio.rebase.ui.screens.resources.ResourceContainerEvent;
import restudio.rebase.ui.screens.resources.ResourceContainerProvider;
import restudio.rebase.ui.screens.resources.DesktopResourceContainerProvider;
import restudio.rebase.ui.widgets.LifecycleButtonWidget;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.core.WidgetCleanup;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.SquareButtonWidget;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.Notification;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

public final class DesktopAgentEmbeds implements AgentEmbeds {
    private final Supplier<InstanceManager> instances;
    private final ServerScreenHost screens;
    private final Supplier<RemotelyServerApi> api;
    private final Supplier<AgentServerRegistry> servers;
    private final AgentDomainEmbeds domains;
    private final Map<Instance.Binding, Roster> rosters = new HashMap<>();
    private final Map<Instance.Binding, Resources> resources = new HashMap<>();
    private final Map<String, Handler> handlers = new HashMap<>();
    private InstanceManager indexedManager;
    private InstanceManager.Catalog indexedCatalog;
    private Map<String, Target> targets = Map.of();
    private Set<String> ambiguous = Set.of();
    private List<AutoCloseable> indexSubscriptions = List.of();
    private volatile boolean indexDirty;
    private volatile long indexGeneration;
    private String indexFailure = "";
    private int retained;

    private static final class Target {
        private final Instance.Binding binding;
        private final ControllerUiAccess access;
        private final ControllerBinding controller;
        private volatile Map<String, Feature> features;

        private Target(Instance.Binding binding, ControllerUiAccess access, ControllerBinding controller) {
            this.binding = binding;
            this.access = access;
            this.controller = controller;
            features = features(access);
        }

        private boolean current() { return binding.current() && Objects.equals(controller, controller(access)); }
    }
    private record Feature(String revision, ControllerOwner owner, ControllerReady ready) {}
    private record Resolution(Instance.Binding binding, ControllerBinding controller, Feature feature, FlowManager manager, FlowManager.ServerConnectionToken connection, String server, ReadinessState readiness, boolean connected, boolean ambiguous, String problem) {}

    @FunctionalInterface
    private interface Handler {
        Slot create(ReScreen screen, Instance.Binding binding, Instance instance, AgentEmbed embed);
    }

    public DesktopAgentEmbeds(Supplier<InstanceManager> instances, ServerScreenHost screens, Supplier<RemotelyServerApi> api, Supplier<AgentServerRegistry> servers) {
        this.instances = Objects.requireNonNull(instances);
        this.screens = Objects.requireNonNull(screens);
        this.api = Objects.requireNonNull(api);
        this.servers = Objects.requireNonNull(servers);
        handlers.put("player", this::player);
        Handler resource = this::resource;
        for (String kind : List.of("resource", "plugin", "mod")) handlers.put(kind, resource);
        Handler server = (screen, binding, instance, embed) -> server(screen, binding, instance);
        for (String kind : List.of("server", "instance")) handlers.put(kind, server);
        domains = new AgentDomainEmbeds(screens);
        for (String kind : domains.kinds()) handlers.put(kind, domains::create);
    }

    @Override public Slot create(ReScreen screen, AgentEmbed embed) {
        if (embed.server().isBlank()) return AgentDomainEmbeds.unavailable(embed, "A Server ID Is Required. Ask Regen To Include The Server In This Widget");
        if (!handlers.containsKey(embed.kind())) return AgentDomainEmbeds.unavailable(embed, "This Widget Type Is Unsupported");
        Retained result = new Retained(screen, embed);
        retained++;
        try { result.update(); }
        catch (RuntimeException problem) { result.slot.cleanup(); throw problem; }
        return result.slot;
    }

    private void index(InstanceManager manager) {
        InstanceManager.Catalog catalog = manager == null ? null : manager.catalog();
        if (indexedManager == manager && indexedCatalog == catalog && !indexDirty) return;
        if (manager != null && !manager.catalogCurrent(catalog)) return;
        Map<String, Target> admitted = new HashMap<>();
        Set<String> conflicts = new LinkedHashSet<>();
        List<AutoCloseable> subscriptions = new ArrayList<>();
        long generation = ++indexGeneration;
        indexDirty = false;
        indexFailure = "";
        releaseIndex();
        try { if (catalog != null) for (Instance.Binding binding : catalog.bindings()) {
            if (!binding.current()) continue;
            LinkedHashSet<String> aliases = new LinkedHashSet<>();
            alias(aliases, binding.metadata().id());
            ServerModels.ClientServerView view = screens.serverView(binding.owner());
            if (view != null) { alias(aliases, view.identifier); alias(aliases, view.uuid); }
            ControllerUiAccess access = binding.backend() == null ? null : binding.backend().getFeature(ControllerUiAccess.class).orElse(null);
            ControllerBinding controller = controller(access);
            if (controller != null) {
                alias(aliases, controller.instanceId());
                if (controller.association() != null && controller.association().kind() == ControllerAssociation.ResourceKind.SERVER) alias(aliases, controller.association().resourceId());
            }
            Target target = new Target(binding, access, controller);
            if (access != null) {
                subscriptions.add(access.observe(() -> {
                    if (indexGeneration != generation) return;
                    Map<String, Feature> next = features(access);
                    if (!target.features.equals(next)) target.features = next;
                    if (!Objects.equals(controller, controller(access))) indexDirty = true;
                }));
                target.features = features(access);
                if (!Objects.equals(controller, controller(access))) indexDirty = true;
            }
            for (String id : aliases) {
                Target previous = admitted.putIfAbsent(id, target);
                if (previous != null && previous.binding != binding) conflicts.add(id);
            }
        } } catch (RuntimeException problem) {
            subscriptions.forEach(DesktopAgentEmbeds::close);
            targets = Map.of();
            ambiguous = Set.of();
            indexedManager = manager;
            indexedCatalog = catalog;
            indexFailure = "Server Details Have Not Loaded. Refresh To Try Again";
            return;
        }
        if (manager != null && !manager.catalogCurrent(catalog)) {
            subscriptions.forEach(DesktopAgentEmbeds::close);
            indexDirty = true;
            return;
        }
        conflicts.forEach(admitted::remove);
        targets = Map.copyOf(admitted);
        ambiguous = Set.copyOf(conflicts);
        indexedManager = manager;
        indexedCatalog = catalog;
        indexSubscriptions = List.copyOf(subscriptions);
    }

    private static void close(AutoCloseable subscription) {
        try { subscription.close(); }
        catch (Exception problem) { Notification.error("Agent Cleanup Failed", "Could Not Release A Server Subscription", problem); }
    }

    private void releaseIndex() {
        indexSubscriptions.forEach(DesktopAgentEmbeds::close);
        indexSubscriptions = List.of();
    }

    private static void alias(Set<String> aliases, String value) {
        if (value != null && !value.isBlank()) aliases.add(value);
    }

    private static ControllerBinding controller(ControllerUiAccess access) {
        try { return access == null ? null : access.binding(); }
        catch (RuntimeException problem) { return null; }
    }

    private static Map<String, Feature> features(ControllerUiAccess access) {
        if (access == null) return Map.of();
        try {
            Map<String, Feature> features = new HashMap<>();
            for (ControllerFeature feature : access.features()) features.put(feature.id(), new Feature(feature.revision(), feature.owner(), feature.ready()));
            return Map.copyOf(features);
        } catch (RuntimeException problem) { return Map.of(); }
    }

    private static String feature(AgentEmbed embed) {
        return switch (embed.kind()) {
            case "player" -> "players";
            case "resource", "plugin", "mod", "file", "folder" -> ContentService.FEATURE;
            case "server", "instance" -> "server-execution";
            case "schedule" -> "schedules";
            case "backup" -> "backups";
            case "java", "runtime" -> "java";
            case "rewind" -> RewindFeatures.CAPABILITY;
            case "job" -> embed.attribute("feature");
            default -> "";
        };
    }

    private Resolution resolve(AgentEmbed embed, Resolution previous) {
        InstanceManager manager = instances.get();
        index(manager);
        boolean catalogCurrent = manager != null && manager == indexedManager && manager.catalogCurrent(indexedCatalog);
        boolean conflict = catalogCurrent && ambiguous.contains(embed.server());
        Target target = catalogCurrent ? targets.get(embed.server()) : null;
        Instance.Binding binding = target != null && target.current() ? target.binding : null;
        if (target != null && binding == null) indexDirty = true;
        ControllerBinding controller = binding == null ? null : target.controller;
        Feature feature = target == null ? null : target.features.get(feature(embed));
        boolean synced = AgentEmbeds.reSync(embed.kind()) || embed.kind().equals("world") || embed.kind().equals("worldgen");
        FlowManager flows = synced ? FlowManager.getInstance() : null;
        String server = binding == null ? embed.server() : binding.metadata().id();
        if (ReSyncAgentScope.restricted(embed.server())) {
            AgentServerRegistry registry = servers.get();
            if (registry == null || registry.snapshot().server(embed.server()) == null) flows = null;
            server = ReSyncAgentScope.source(embed.server());
        }
        FlowManager.ServerConnectionToken connection = flows == null ? null : flows.currentServerConnectionToken(ReSyncAgentScope.source(embed.server()));
        if (flows != null && connection.source() == null && binding != null) {
            connection = flows.currentServerConnectionToken(binding.metadata().id());
        }
        if (connection != null && connection.source() != null) {
            String canonical = connection.source().getServerId();
            FlowManager.ServerConnectionToken canonicalConnection = flows.currentServerConnectionToken(canonical);
            if (canonicalConnection.source() == connection.source()) connection = canonicalConnection;
            server = connection.serverId();
        }
        boolean connected = !conflict && flows != null && flows.isCurrentServerConnection(connection);
        ReadinessState readiness = connection == null || connection.source() == null ? ReadinessState.DISCONNECTED : connection.source().readiness();
        if (previous != null && Objects.equals(previous.binding(), binding) && Objects.equals(previous.controller(), controller) && Objects.equals(previous.feature(), feature)
                && previous.manager() == flows && Objects.equals(previous.connection(), connection) && previous.server().equals(server) && previous.readiness() == readiness && previous.connected() == connected && previous.ambiguous() == conflict && previous.problem().equals(indexFailure)) return previous;
        return new Resolution(binding, controller, feature, flows, connection, server, readiness, connected, conflict, indexFailure);
    }

    private final class Retained {
        private final ReScreen screen;
        private final AgentEmbed embed;
        private final Slot slot = new Slot();
        private final MountableButtonWidget waiting;
        private final SquareButtonWidget connect;
        private final SquareButtonWidget refresh;
        private Resolution state;
        private Slot inner;
        private boolean closed;
        private boolean connecting;
        private int attempt;
        private String failure = "";

        private Retained(ReScreen screen, AgentEmbed embed) {
            this.screen = screen;
            this.embed = embed;
            String title = embed.label().isBlank() ? embed.attribute("id").isBlank() ? embed.kind() : embed.attribute("id") : embed.label();
            waiting = AgentEmbeds.card(title, AgentEmbeds.icon(embed.kind()), "Waiting For Server");
            connect = AgentDomainEmbeds.button("start.png", "Connect ReSync", this::connect);
            refresh = AgentDomainEmbeds.button("reload.png", "Refresh Widget", this::refresh);
            if (AgentEmbeds.reSync(embed.kind()) && !ReSyncAgentScope.restricted(embed.server())) waiting.addMountedWidget(connect);
            waiting.addMountedWidget(refresh);
            slot.show(waiting);
            slot.ticker(this::update);
            slot.release(this::close);
        }

        private void update() {
            if (closed) return;
            Resolution next;
            try { next = resolve(embed, state); }
            catch (RuntimeException problem) {
                failure = problem.getMessage() == null ? "This Content Is Unavailable" : problem.getMessage();
                waiting.setDescription(AgentDomainEmbeds.reference(embed, failure) + " · " + embed.server());
                connect.setActive(false);
                if (inner != null) { inner.cleanup(); inner = null; slot.show(waiting); }
                return;
            }
            if (next != state || inner != null && !inner.available()) {
                if (inner != null) { inner.cleanup(); inner = null; }
                state = next;
                failure = "";
                slot.show(waiting);
                if (!state.ambiguous() && (AgentEmbeds.reSync(embed.kind()) ? state.connected() : state.binding() != null)) {
                    try {
                        inner = AgentEmbeds.reSync(embed.kind())
                                ? domains.connectedReSync(screen, state.binding(), embed, state.connection())
                                : handlers.get(embed.kind()).create(screen, state.binding(), state.binding().owner(), embed);
                        if (state.binding() != null) inner.current(state.binding()::current);
                        if (inner.unresolved() && inner.child() instanceof MountableButtonWidget card) {
                            card.setActive(true);
                            card.addMountedWidget(AgentDomainEmbeds.button("reload.png", "Refresh Widget", this::refresh));
                        }
                        slot.show(inner);
                    } catch (RuntimeException problem) {
                        if (inner != null) { inner.cleanup(); inner = null; }
                        slot.show(waiting);
                        domains.discardUnjoined();
                        failure = problem.getMessage() == null ? "This Content Is Unavailable" : problem.getMessage();
                    }
                }
            }
            if (inner != null) return;
            boolean progressing = state.readiness() == ReadinessState.CONNECTING || state.readiness() == ReadinessState.WAITING_FOR_REGISTRY;
            String status = state.ambiguous() ? "Several Servers Match This ID" : !failure.isBlank() ? failure : !state.problem().isBlank() ? state.problem() : connecting || progressing ? "Connecting To ReSync"
                    : state.manager() == null ? "Waiting For Server Connection" : "Connect ReSync To Load This Resource";
            waiting.setDescription(AgentDomainEmbeds.reference(embed, status) + " · " + embed.server());
            connect.setActive(!state.ambiguous() && state.manager() != null && !connecting && !progressing);
            refresh.setActive(!connecting);
        }

        private void refresh() {
            if (closed || connecting) return;
            if (inner == null && !indexFailure.isBlank()) indexDirty = true;
            state = null;
            update();
        }

        private void connect() {
            if (closed || connecting || state == null || state.ambiguous() || state.manager() == null || state != resolve(embed, state)) return;
            Resolution expected = state;
            int request = ++attempt;
            connecting = true;
            failure = "";
            update();
            try {
                expected.manager().awaitFlowClientConnected(expected.server(), true).whenComplete((readiness, problem) -> AgentDomainEmbeds.publish(() -> {
                    if (closed || request != attempt) return;
                    connecting = false;
                    update();
                    if (inner == null && state.manager() == expected.manager() && state.server().equals(expected.server())) {
                        failure = problem == null ? readiness == ReadinessState.INCOMPATIBLE ? "ReSync Versions Are Incompatible" : "ReSync Has Not Connected. Check The Server And Try Again" : problem.getMessage() == null ? "Could Not Connect ReSync" : problem.getMessage();
                        update();
                    }
                }));
            } catch (RuntimeException problem) {
                connecting = false;
                failure = problem.getMessage() == null ? "Could Not Connect ReSync" : problem.getMessage();
                update();
            }
        }

        private void close() {
            if (closed) return;
            closed = true;
            attempt++;
            if (inner != null) inner.cleanup();
            if (slot.child() != waiting) WidgetCleanup.cleanup(waiting);
            if (--retained == 0) {
                indexGeneration++;
                releaseIndex();
                indexedManager = null;
                indexedCatalog = null;
                targets = Map.of();
                ambiguous = Set.of();
                indexDirty = false;
                indexFailure = "";
            }
        }
    }

    private Slot player(ReScreen screen, Instance.Binding binding, Instance instance, AgentEmbed embed) {
        Slot slot = new Slot();
        String wanted = embed.attribute("name").isBlank() ? embed.label() : embed.attribute("name");
        String playerId = embed.attribute("uuid").isBlank() ? embed.attribute("id") : embed.attribute("uuid");
        UUID uuid = uuid(playerId);
        if (!playerId.isBlank() && uuid == null) return AgentDomainEmbeds.unavailable(embed, "The Player UUID Is Invalid");
        PlayerHead head = new PlayerHead();
        head.update(wanted, uuid);
        MountableButtonWidget waiting = AgentEmbeds.card(wanted.isBlank() ? "Player" : wanted, "steve.png", "Loading Player");
        slot.show(waiting);
        Roster roster = rosters.computeIfAbsent(binding, key -> new Roster(key, PlayerManagerController.getOrCreate(instance)));
        PlayerEntryWidget[] entry = new PlayerEntryWidget[1];
        Consumer<List<UnifiedPlayer>> bind = players -> {
            List<UnifiedPlayer> matches = players.stream().filter(value -> uuid != null ? uuid.equals(value.getUuid()) : wanted.equalsIgnoreCase(value.getName())).toList();
            UnifiedPlayer match = matches.size() == 1 ? matches.getFirst() : null;
            if (match == null) {
                if (roster.loaded) waiting.setDescription(matches.size() > 1 ? "Several Players Match. Use A Player UUID" : "Not Found On " + instance.getName());
                if (entry[0] != null) WidgetCleanup.cleanup(entry[0]);
                entry[0] = null;
                slot.show(waiting);
                return;
            }
            if (entry[0] == null) {
                entry[0] = new PlayerEntryWidget(match, roster.controller, () -> screen);
                slot.show(entry[0]);
            } else entry[0].update(match);
        };
        slot.ticker(() -> { if (slot.child() == waiting) waiting.setGeneratedIcon(head.image()); });
        slot.release(() -> {
            head.close();
            roster.leave(bind);
            if (slot.child() != waiting) WidgetCleanup.cleanup(waiting);
        });
        roster.join(bind);
        return slot;
    }

    private Slot resource(ReScreen screen, Instance.Binding binding, Instance instance, AgentEmbed embed) {
        String requested = embed.attribute("path").isBlank() ? embed.attribute("file") : embed.attribute("path");
        if (requested.isBlank() && (normalize(embed.attribute("id")).startsWith("plugins/") || normalize(embed.attribute("id")).startsWith("mods/"))) requested = embed.attribute("id");
        if (!requested.isBlank() && List.of("plugin", "mod").contains(embed.kind()) && !normalize(requested).matches(".*\\.(?:jar|zip)(?:\\.disabled)?$")) {
            Map<String, String> attributes = new HashMap<>(embed.attributes());
            attributes.put("path", requested);
            return domains.create(screen, binding, instance, new AgentEmbed("file", embed.label(), attributes));
        }
        Resources existing = resources.get(binding);
        if (existing == null) {
            ResourceContainerProvider provider = screens.resourceSearchProvider(instance);
            if (provider == null) return CARDS.create(screen, embed);
            existing = new Resources(binding, provider);
            resources.put(binding, existing);
        }
        Resources source = existing;
        Slot slot = new Slot();
        MountableButtonWidget waiting = AgentEmbeds.card(embed.label().isBlank() ? "Resource" : embed.label(), "resources.png", "Loading Resource");
        waiting.addMountedWidget(new SquareButtonWidget.Builder().imagePath("reload.png").hint("Refresh Installed Resources").size(18, 18)
                .onClick(() -> { if (binding.current()) source.load(true); }).build());
        slot.show(waiting);
        String field = List.of("path", "file", "id", "name").stream().filter(name -> !embed.attribute(name).isBlank()).findFirst().orElse("label");
        String wanted = field.equals("label") ? embed.label() : embed.attribute(field);
        RemotePath root = screens.storageFiles(instance).root();
        ResourceType type = embed.kind().equals("plugin") ? ResourceType.PLUGIN : embed.kind().equals("mod") ? ResourceType.MOD : ResourceType.getTypeFromString(embed.attribute("type"));
        InstanceResourceWidget[] shown = new InstanceResourceWidget[1];
        Consumer<List<ResourceContainerItem>> bind = items -> {
            List<ResourceContainerItem> matches = source.find(type, field, wanted, root);
            ResourceContainerItem match = matches.size() == 1 ? matches.getFirst() : null;
            if (match == null) {
                waiting.setDescription(matches.size() > 1 ? "Several Resources Match. Use An Exact Path" : source.failure.isBlank() ? source.loaded ? "Not Found On " + instance.getName() : "Loading Resource" : source.failure);
                if (shown[0] != null) WidgetCleanup.cleanup(shown[0]);
                shown[0] = null;
                slot.show(waiting);
                return;
            }
            if (shown[0] == null) {
                shown[0] = new InstanceResourceWidget(screen, source.provider, match, () -> source.load(true));
                slot.show(shown[0]);
            } else if (shown[0].getResource() != match) shown[0].setResource(match);
        };
        slot.release(() -> {
            source.leave(bind);
            if (slot.child() != waiting) WidgetCleanup.cleanup(waiting);
        });
        source.join(bind);
        return slot;
    }

    private Slot server(ReScreen screen, Instance.Binding binding, Instance instance) {
        Slot slot = new Slot();
        ServerModels.ClientServerView view = screens.serverView(instance);
        MountableButtonWidget card = AgentEmbeds.card(instance.getName(), "server.png", "");
        card.setCursorHoverReactive(true);
        card.setEnableHoverColors(true);
        LifecycleButtonWidget lifecycle = new LifecycleButtonWidget(screen, () -> power(view, !running(instance)), "Server")
                .lifecycleAction(LifecycleButtonWidget.Operation.START, () -> power(view, true))
                .lifecycleAction(LifecycleButtonWidget.Operation.STOP, () -> power(view, false));
        SquareButtonWidget files = new SquareButtonWidget.Builder().identifier(Identifier.icon("explorer.png")).hint("File Explorer").size(18, 18)
                .onClick(() -> screens.openFileExplorer(screen, instance)).build();
        SquareButtonWidget settings = new SquareButtonWidget.Builder().identifier(Identifier.icon("edit.png")).hint("Server Settings").size(18, 18)
                .onClick(() -> screens.openServerConfiguration(screen, instance)).build();
        card.addMountedWidget(lifecycle);
        card.addMountedWidget(files);
        card.addMountedWidget(settings);
        ServerIconProvider icons = screens.iconProvider();
        Object iconTarget = view == null ? null : screens.iconTarget(view);
        AgentServerRegistry.Server[] rendered = {null};
        InstanceState[] renderedState = {null};
        slot.ticker(() -> {
            InstanceState state = state(instance);
            AgentServerRegistry registry = servers.get();
            AgentServerRegistry.Server server = registry == null ? null : registry.snapshot().server(binding.metadata().id());
            if (server != null && !server.generation().equals(binding.generation())) server = null;
            if (rendered[0] != server || renderedState[0] != state) {
                rendered[0] = server;
                renderedState[0] = state;
                String software = server == null ? "Software Unavailable" : text(server.software().version()) + " · " + text(server.software().type());
                card.setDescription(software + " · " + title(state.name()));
                lifecycle.update(state);
                lifecycle.setActive(view != null && state != InstanceState.STOPPING && state != InstanceState.INSTALLING);
            }
            Identifier icon = icons == null || iconTarget == null ? null : icons.getQuickIconId(iconTarget);
            if (icon != null && !icon.equals(card.getIconId())) card.setGeneratedIcon(icon);
        });
        slot.show(card);
        return slot;
    }

    private void power(ServerModels.ClientServerView view, boolean start) {
        RemotelyServerApi client = api.get();
        if (view == null || client == null) return;
        screens.setServerPower(client, view, start ? "start" : "stop").whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
            if (failure != null) Notification.error(start ? "Server Start Failed" : "Server Stop Failed", failure);
        }));
    }

    private boolean running(Instance instance) {
        InstanceState state = state(instance);
        return state == InstanceState.RUNNING || state == InstanceState.STARTING;
    }

    private InstanceState state(Instance instance) {
        return switch (screens.state(instance)) {
            case STARTING -> InstanceState.STARTING;
            case RUNNING -> InstanceState.RUNNING;
            case STOPPING -> InstanceState.STOPPING;
            case CRASHED -> InstanceState.CRASHED;
            case INSTALLING -> InstanceState.INSTALLING;
            default -> InstanceState.STOPPED;
        };
    }

    private static String normalize(String value) {
        if (value == null) return "";
        String lower = value.strip().toLowerCase(Locale.ROOT).replace('\\', '/');
        return lower.startsWith("/") ? lower.substring(1) : lower;
    }

    private static String path(String value) {
        return value == null ? "" : value.strip().replace('\\', '/');
    }

    private static String strip(String value) {
        int slash = value.lastIndexOf('/');
        String leaf = slash < 0 ? value : value.substring(slash + 1);
        int dot = leaf.lastIndexOf('.');
        return dot <= 0 ? leaf : leaf.substring(0, dot);
    }

    private static UUID uuid(String value) {
        try { return value.isBlank() ? null : UUID.fromString(value.strip()); }
        catch (IllegalArgumentException invalid) { return null; }
    }

    private static String text(String value) { return value == null || value.isBlank() ? "Unknown" : value; }

    private static String title(String value) {
        String lower = value.toLowerCase(Locale.ROOT).replace('_', ' ');
        return lower.isEmpty() ? lower : Character.toUpperCase(lower.charAt(0)) + lower.substring(1);
    }

    private final class Roster {
        private final Instance.Binding binding;
        private final PlayerManagerController controller;
        private final Set<Consumer<List<UnifiedPlayer>>> members = new LinkedHashSet<>();
        private final Consumer<PlayerManagerController.PlayerListSnapshot> listener = snapshot ->
                ScreenManager.getInstance().execute(() -> accept(snapshot.players()));
        private List<UnifiedPlayer> players = List.of();
        private boolean loaded;

        private Roster(Instance.Binding binding, PlayerManagerController controller) {
            this.binding = binding;
            this.controller = controller;
        }

        private void join(Consumer<List<UnifiedPlayer>> member) {
            members.add(member);
            if (members.size() == 1) controller.addPlayerListener(listener);
            else member.accept(players);
        }

        private void leave(Consumer<List<UnifiedPlayer>> member) {
            if (!members.remove(member) || !members.isEmpty()) return;
            controller.removePlayerListener(listener);
            rosters.remove(binding, this);
        }

        private void accept(List<UnifiedPlayer> next) {
            if (members.isEmpty() || !binding.current() || rosters.get(binding) != this) return;
            players = List.copyOf(next);
            loaded = true;
            for (Consumer<List<UnifiedPlayer>> member : List.copyOf(members)) member.accept(players);
        }
    }

    private final class Resources {
        private record Match(ResourceType type, String kind, String value) {}
        private final Instance.Binding binding;
        private final ResourceContainerProvider provider;
        private final Set<Consumer<List<ResourceContainerItem>>> members = new LinkedHashSet<>();
        private final Map<Match, List<ResourceContainerItem>> index = new HashMap<>();
        private final Consumer<List<ResourceContainerItem>> snapshots = values -> ScreenManager.getInstance().execute(() -> {
            if (active()) accept(values);
        });
        private final Runnable changed = () -> ScreenManager.getInstance().execute(() -> { if (active()) load(false); });
        private final Consumer<ResourceContainerEvent> events = event -> {
            if (event.resources() != null) snapshots.accept(event.resources());
            else if (event.type() != ResourceContainerEvent.Type.LOAD_STARTED && event.type() != ResourceContainerEvent.Type.LOAD_COMPLETED
                    && event.type() != ResourceContainerEvent.Type.LOAD_FAILED) changed.run();
        };
        private AutoCloseable observation;
        private List<ResourceContainerItem> items = List.of();
        private List<ResourceContainerItem> admitted;
        private boolean loaded;
        private boolean loading;
        private boolean again;
        private boolean refreshAgain;
        private String failure = "";

        private Resources(Instance.Binding binding, ResourceContainerProvider provider) {
            this.binding = binding;
            this.provider = provider;
        }

        private void join(Consumer<List<ResourceContainerItem>> member) {
            members.add(member);
            if (members.size() == 1) {
                provider.addResourceSnapshotListener(snapshots);
                provider.addRefreshListener(changed);
                if (provider instanceof DesktopResourceContainerProvider) {
                    provider.addResourceListener(events);
                    provider.startWatching();
                } else {
                    ControllerUiAccess access = binding.backend() == null ? null : binding.backend().getFeature(ControllerUiAccess.class).orElse(null);
                    if (access != null) observation = access.observe(changed);
                }
            }
            if (loaded) member.accept(items);
            else load(false);
        }

        private void leave(Consumer<List<ResourceContainerItem>> member) {
            if (members.remove(member) && members.isEmpty()) {
                resources.remove(binding, this);
                provider.removeResourceSnapshotListener(snapshots);
                provider.removeRefreshListener(changed);
                if (provider instanceof DesktopResourceContainerProvider) {
                    provider.removeResourceListener(events);
                    provider.stopWatching();
                }
                if (observation != null) {
                    try { observation.close(); }
                    catch (Exception failure) { Notification.error("Resource Updates Could Not Close", failure); }
                    observation = null;
                }
            }
        }

        private boolean active() { return !members.isEmpty() && binding.current() && resources.get(binding) == this; }

        private void index(ResourceContainerItem item, ResourceType type, String kind, String value) {
            if (value == null || value.isBlank()) return;
            List<ResourceContainerItem> matches = index.computeIfAbsent(new Match(type, kind, value), ignored -> new ArrayList<>());
            if (!matches.contains(item)) matches.add(item);
        }

        private void admit(ResourceContainerItem item, Set<ResourceContainerItem> seen, List<ResourceContainerItem> flat) {
            if (!seen.add(item)) return;
            flat.add(item);
            for (ResourceType type : new ResourceType[] { item.getType(), null }) {
                index(item, type, "id", path(item.path()));
                index(item, type, "project", item.getProjectId());
                index(item, type, "file", normalize(item.getFileName()));
                index(item, type, "name", normalize(item.getName()));
                index(item, type, "name", normalize(item.getFileName()));
                index(item, type, "name", strip(normalize(item.getFileName())));
            }
            for (ResourceContainerItem child : item.getChildren()) admit(child, seen, flat);
        }

        private void accept(List<ResourceContainerItem> next) {
            if (next != admitted) {
                index.clear();
                List<ResourceContainerItem> flat = new ArrayList<>();
                Set<ResourceContainerItem> seen = Collections.newSetFromMap(new IdentityHashMap<>());
                for (ResourceContainerItem item : next) admit(item, seen, flat);
                items = List.copyOf(flat);
                admitted = next;
            }
            loaded = true;
            failure = "";
            for (Consumer<List<ResourceContainerItem>> member : List.copyOf(members)) member.accept(items);
        }

        private List<ResourceContainerItem> find(ResourceType type, String field, String wanted, RemotePath root) {
            if (wanted.isBlank()) return List.of();
            List<ResourceContainerItem> matches = index.getOrDefault(new Match(type, "id", path(wanted)), List.of());
            RemotePath scoped = root.resolve(wanted);
            if (matches.isEmpty()) matches = index.getOrDefault(new Match(type, "id", path(scoped.toString())), List.of());
            if (!matches.isEmpty()) return matches;
            if ((field.equals("path") || field.equals("file") || field.equals("id")) && scoped.startsWith(root)) {
                String relative = path(root.relativize(scoped).toString());
                int slash = relative.indexOf('/');
                ResourceType folder = null;
                for (ResourceType candidate : ResourceType.values()) if (candidate.getDirectoryName() != null && slash > 0 && relative.substring(0, slash).equals(candidate.getDirectoryName())) folder = candidate;
                if (slash >= 0 && relative.indexOf('/', slash + 1) < 0 && folder != null && (type == null || type == folder)) {
                    matches = index.getOrDefault(new Match(folder, "file", normalize(relative.substring(slash + 1))), List.of());
                } else if (slash < 0 && type != null) matches = index.getOrDefault(new Match(type, "file", normalize(relative)), List.of());
                if (!matches.isEmpty()) return matches;
            }
            if (field.equals("path") || field.equals("file") || wanted.indexOf('/') >= 0 || wanted.indexOf('\\') >= 0) return List.of();
            if (field.equals("id")) matches = index.getOrDefault(new Match(type, "project", wanted), List.of());
            return matches.isEmpty() ? index.getOrDefault(new Match(type, "name", normalize(wanted)), List.of()) : matches;
        }

        private void load(boolean force) {
            if (!binding.current()) return;
            if (loading) { again = true; refreshAgain |= force; return; }
            loading = true;
            provider.load(force).whenComplete((list, problem) -> ScreenManager.getInstance().execute(() -> {
                loading = false;
                if (members.isEmpty() || !binding.current() || resources.get(binding) != this) return;
                loaded = true;
                failure = problem == null ? "" : Objects.requireNonNullElse(problem.getMessage(), "Resources Could Not Be Loaded");
                if (problem == null) {
                    accept(list);
                } else {
                    items = List.of();
                    admitted = null;
                    index.clear();
                    for (Consumer<List<ResourceContainerItem>> member : List.copyOf(members)) member.accept(items);
                }
                if (again) { boolean refresh = refreshAgain; again = false; refreshAgain = false; load(refresh); }
            }));
        }
    }
}
