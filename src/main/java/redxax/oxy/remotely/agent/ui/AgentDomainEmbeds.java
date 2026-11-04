package redxax.oxy.remotely.agent.ui;

import redxax.oxy.remotely.data.flow.FlowManager;
import redxax.oxy.remotely.data.flow.ReSyncResourceType;
import restudio.resync.flow.resource.ResourceNames;
import redxax.oxy.remotely.data.flow.world.WorldSnapshot;
import redxax.oxy.remotely.data.flow.world.WorldRegistryEntry;
import redxax.oxy.remotely.worldgen.WorldGenManager;
import redxax.oxy.remotely.ui.server.ServerScreenHost;
import redxax.oxy.remotely.ui.server.ServerRewindScreen;
import redxax.oxy.remotely.ui.server.rewind.RewindView;
import redxax.oxy.remotely.ui.server.rewind.ServerRewindController;
import redxax.oxy.remotely.util.TaskSchedulers;
import redxax.oxy.remotely.util.AsyncTools;
import restudio.rebase.backend.RemoteFileSystemProvider;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.backend.feature.DesktopServerScheduleFeatureAdapter;
import restudio.rebase.backend.feature.ControllerUiAccess;
import restudio.rebase.controller.ControllerBinding;
import restudio.rebase.controller.ControllerAssociation;
import restudio.rebase.controller.ControllerCall;
import restudio.rebase.controller.ControllerCatalogue;
import restudio.rebase.controller.ControllerCancel;
import restudio.rebase.controller.ControllerOperation;
import restudio.rebase.controller.ControllerOperations;
import restudio.rebase.controller.ControllerOwner;
import restudio.rebase.controller.ControllerRequest;
import restudio.rebase.developer.search.BackupStartSearch;
import restudio.rebase.instance.Instance;
import restudio.rebase.java.ControllerJava;
import restudio.rebase.rewind.RewindModels;
import restudio.rebase.schedule.ServerScheduleModels;
import restudio.rebase.ui.screens.editor.FileEditorScreen;
import restudio.rebase.ui.screens.explorer.FileExplorerScreen;
import restudio.rebase.ui.widgets.FileEntryWidget;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.core.Widget;
import restudio.rescreen.ui.core.WidgetCleanup;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.ui.widgets.SquareButtonWidget;
import restudio.rescreen.util.Notification;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.time.Duration;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;

final class AgentDomainEmbeds {
    @FunctionalInterface
    private interface Handler {
        AgentEmbeds.Slot create(ReScreen screen, Instance.Binding binding, Instance instance, AgentEmbed embed);
    }

    @FunctionalInterface
    private interface Loader<T> {
        Async<List<T>> load(boolean refresh);
    }

    private record Key(Instance.Binding binding, String domain, Object identity, ReScreen screen) {
        private Key(Instance.Binding binding, String domain, Object identity) { this(binding, domain, identity, null); }
        private boolean current() { return binding == null || binding.current(); }
    }

    private record JobIdentity(ControllerBinding binding, String feature, ControllerRequest request) {}

    private final ServerScreenHost screens;
    private final Map<String, Handler> handlers = new LinkedHashMap<>();
    private final Map<Key, Source<?>> sources = new HashMap<>();
    private final Map<Key, JobWatch> jobs = new HashMap<>();

    AgentDomainEmbeds(ServerScreenHost screens) {
        this.screens = screens;
        handlers.put("file", this::file);
        handlers.put("folder", this::file);
        handlers.put("backup", this::backup);
        handlers.put("schedule", this::schedule);
        for (ReSyncResourceType type : ReSyncResourceType.values()) {
            if (type == ReSyncResourceType.PROJECT_METADATA || !type.enabled()) continue;
            handlers.put(type.typeId().replace('_', '-'), this::resync);
        }
        handlers.put("resync", this::resync);
        handlers.put("java", this::java);
        handlers.put("runtime", this::java);
        handlers.put("rewind", this::rewind);
        handlers.put("job", this::job);
        handlers.put("network", this::network);
        handlers.put("world", this::world);
        handlers.put("worldgen", this::worldgen);
    }

    Set<String> kinds() { return Set.copyOf(handlers.keySet()); }

    static boolean reSync(String kind) {
        ReSyncResourceType type = ReSyncResourceType.byTypeId(kind.replace('-', '_'));
        return kind.equals("resync") || type != null && type.enabled() && type != ReSyncResourceType.PROJECT_METADATA;
    }

    AgentEmbeds.Slot create(ReScreen screen, Instance.Binding binding, Instance instance, AgentEmbed embed) {
        Handler handler = handlers.get(embed.kind());
        try { return handler == null ? AgentEmbeds.CARDS.create(screen, embed) : handler.create(screen, binding, instance, embed); }
        catch (RuntimeException problem) {
            discardUnjoined();
            return unavailable(embed, failure(problem));
        }
    }

    void discardUnjoined() {
        for (Source<?> source : List.copyOf(sources.values())) if (source.members.isEmpty()) source.retire();
    }

    private AgentEmbeds.Slot file(ReScreen screen, Instance.Binding binding, Instance instance, AgentEmbed embed) {
        String requested = embed.attribute("path");
        if (requested.isBlank()) return unavailable(embed, "An Exact File Path Is Required");
        ServerScreenHost.StorageFiles files = screens.storageFiles(instance);
        RemotePath path = files.root().resolve(requested);
        if (!path.startsWith(files.root())) return unavailable(embed, "The File Is Outside This Server");
        Key key = new Key(binding, "files", path.parent().toString());
        Source<RemoteFileSystemProvider.FileEntry> source = source(key, refresh -> files.provider().ls(path.parent()), () -> {});
        AgentEmbeds.Slot slot = new AgentEmbeds.Slot();
        MountableButtonWidget waiting = AgentEmbeds.card(path.fileName(), AgentEmbeds.icon(embed.kind()), "Loading File");
        slot.show(waiting);
        FileEntryWidget[] shown = new FileEntryWidget[1];
        Consumer<Source<RemoteFileSystemProvider.FileEntry>> bind = current -> {
            RemoteFileSystemProvider.FileEntry entry = unique(current.values, value -> value.path.equals(path));
            if (entry == null || (embed.kind().equals("folder") && !entry.isDirectory)) {
                hide(slot, shown, waiting, current.detail("File Not Found"));
                return;
            }
            if (shown[0] == null) {
                Runnable open = () -> {
                    if (!binding.current()) return;
                    RemoteFileSystemProvider.FileEntry latest = shown[0] == null ? null : shown[0].getFileEntry();
                    if (latest == null) return;
                    if (latest.isDirectory) screens.application().setScreen(new FileExplorerScreen(screen, instance, path, null, false, files.provider()));
                    else screens.application().setScreen(new FileEditorScreen(screen, instance, files.provider(), files.root(), path, null));
                };
                shown[0] = new FileEntryWidget.Builder(entry, files.provider(), new ArrayList<>(), new Object()).onClick(value -> open.run()).build();
                shown[0].setHeight(30);
                shown[0].setCardLayout(true);
                shown[0].setTrailingWidgets(List.of(button("explorer.png", "Show In Folder", () -> {
                    if (binding.current()) screens.application().setScreen(new FileExplorerScreen(screen, instance, path.parent(), null, false, files.provider()));
                }), button("reload.png", "Refresh File", () -> source.load(true))));
                slot.show(shown[0]);
            } else shown[0].rebind(entry, files.provider());
        };
        slot.release(() -> {
            source.leave(bind);
            if (slot.child() != waiting) WidgetCleanup.cleanup(waiting);
        });
        source.join(bind);
        return slot;
    }

    private AgentEmbeds.Slot backup(ReScreen screen, Instance.Binding binding, Instance instance, AgentEmbed embed) {
        String id = embed.attribute("id");
        if (id.isBlank()) return unavailable(embed, "A Backup ID Is Required");
        Key key = new Key(binding, "backups", "", screen);
        Source<BackupStartSearch.Backup> source = existing(key);
        BackupStartSearch.Backend backend;
        if (source == null) {
            backend = screens.startBackups(screen, instance);
            source = source(key, refresh -> backend.load(refresh, TaskSchedulers.current()), backend::close);
            Source<BackupStartSearch.Backup> owner = source;
            source.changed = backend.onChanged(() -> publish(() -> owner.load(true)));
            source.context = backend;
        } else backend = (BackupStartSearch.Backend) source.context;
        Source<BackupStartSearch.Backup> owner = source;
        return row(embed, owner, value -> value.id().equals(id), value -> value.name(), value -> value.date() + (value.bytes() == null ? "" : " · " + value.bytes() + " Bytes"),
                (card, current, alive) -> {
                    SquareButtonWidget open = button("explorer.png", "Open Backup", () -> action("Open Backup", alive, () -> backend.open(id, alive), () -> owner.load(true)));
                    SquareButtonWidget restore = button("reload.png", "Review Backup Restore", () -> action("Restore Backup", alive, () -> backend.restore(id, alive), () -> owner.load(true)));
                    card.addMountedWidget(open);
                    card.addMountedWidget(restore);
                    current.accept(value -> { open.setActive(value.openable()); restore.setActive(value.restorable()); });
                });
    }

    private AgentEmbeds.Slot schedule(ReScreen screen, Instance.Binding binding, Instance instance, AgentEmbed embed) {
        String id = embed.attribute("id");
        if (id.isBlank()) return unavailable(embed, "A Schedule ID Is Required");
        DesktopServerScheduleFeatureAdapter feature = new DesktopServerScheduleFeatureAdapter(instance);
        if (!feature.scheduleCapabilities().available()) return unavailable(embed, feature.scheduleCapabilities().reason());
        Source<ServerScheduleModels.Schedule> source = source(new Key(binding, "schedules", ""), refresh -> feature.listSchedules(), () -> {});
        return row(embed, source, value -> value.id().equals(id), ServerScheduleModels.Schedule::name,
                value -> (value.enabled() ? "Enabled" : "Disabled") + (value.nextRunAt().isBlank() ? "" : " · Next " + value.nextRunAt()) + (value.lastResult().isBlank() ? "" : " · " + value.lastResult()),
                (card, current, alive) -> {
                    SquareButtonWidget run = button("start.png", "Run Schedule Now", () -> action("Run Schedule", alive, () -> feature.runSchedule(id, UUID.randomUUID().toString()), () -> source.load(true)));
                    card.addMountedWidget(run);
                    card.addMountedWidget(button("edit.png", "Manage Schedules", () -> { if (alive.getAsBoolean()) openSettings(screen, instance, "Schedules"); }));
                    current.accept(value -> run.setActive(feature.scheduleCapabilities().runNow() && !value.processing() && !source.busy));
                });
    }

    private AgentEmbeds.Slot resync(ReScreen screen, Instance.Binding binding, Instance instance, AgentEmbed embed) {
        FlowManager manager = FlowManager.getInstance();
        return connectedReSync(screen, binding, embed, manager == null ? null : manager.captureServerConnectionToken(binding.metadata().id()));
    }

    AgentEmbeds.Slot connectedReSync(ReScreen screen, Instance.Binding binding, AgentEmbed embed, FlowManager.ServerConnectionToken connection) {
        String typeId = embed.kind().equals("resync") ? embed.attribute("type") : embed.kind().replace('-', '_');
        ReSyncResourceType type = ReSyncResourceType.byTypeId(typeId);
        String id = embed.attribute("id");
        if (type == null || !type.enabled() || type == ReSyncResourceType.PROJECT_METADATA || id.isBlank()) return unavailable(embed, "A Supported ReSync Resource Type And ID Are Required");
        FlowManager manager = FlowManager.getInstance();
        if (manager == null) return unavailable(embed, "ReSync Is Unavailable");
        if (!manager.isCurrentServerConnection(connection)) return unavailable(embed, "Connect This Server To ReSync");
        String serverId = connection.serverId();
        Key key = new Key(binding, "resync", connection);
        Source<FlowManager.TypedResourceMembershipSnapshot> source = existing(key);
        if (source == null) {
            MembershipRequests requests = new MembershipRequests();
            Membership[] resident = {null};
            source = source(key, refresh -> AsyncTools.supply(TaskSchedulers.current(), () -> {
                List<ReSyncResourceType> requested;
                synchronized (requests.types) { requested = List.copyOf(requests.types); }
                for (ReSyncResourceType requestedType : requested) manager.requestTypedMembership(connection, requestedType, refresh);
                long revision = manager.typedMembershipRevision(connection);
                Membership admitted = resident[0];
                if (admitted != null && admitted.revision() == revision) return List.of(admitted.snapshot());
                FlowManager.TypedResourceMembershipSnapshot snapshot = manager.snapshotTypedResourceMembership(serverId);
                if (!manager.isCurrentServerConnection(connection) || snapshot.connectionGeneration() != connection.generation()) throw new IllegalStateException("The ReSync Connection Changed");
                resident[0] = new Membership(revision, snapshot);
                return List.of(snapshot);
            }), () -> {});
            source.context = requests;
            source.current = () -> manager.isCurrentServerConnection(connection);
            Source<FlowManager.TypedResourceMembershipSnapshot> owner = source;
            AutoCloseable subscription = manager.observeTypedMembership(connection, () -> owner.load(false));
            source.changed = () -> { close(subscription); requests.timeouts.values().forEach(TaskScheduler.ScheduledTask::cancel); };
        }
        MembershipRequests requests = (MembershipRequests) source.context;
        Source<FlowManager.TypedResourceMembershipSnapshot> owner = source;
        boolean request;
        synchronized (requests.types) { request = requests.types.add(type); }
        if (request && owner.loaded) owner.load(false);
        if (request) requests.timeouts.put(type, TaskSchedulers.current().schedule(() -> publish(() -> {
            if (!owner.active() || owner.values.stream().anyMatch(snapshot -> snapshot.completeTypes().contains(type.typeId()))) return;
            requests.expired.add(type);
            owner.publishState();
        }), Duration.ofSeconds(20)));
        AgentEmbeds.Slot slot = row(embed, owner, value -> value.contains(type.typeId(), id),
                value -> manager.resourceName(serverId, type.typeId(), id),
                value -> type.displayName() + " · " + manager.resourceName(serverId, type.typeId(), id), (card, current, alive) -> {
                    card.addMountedWidget(button("edit.png", "Open ReSync Editor", () -> {
                        if (!alive.getAsBoolean()) return;
                        if (type.isGraph()) manager.openGraphEditor(serverId, null, type, id);
                        else manager.openStudioDocument(serverId, type.typeId() + ":" + id, studio -> studio.openWorkspaceResource(type.typeId(), id));
                    }));
                }, values -> !values.isEmpty() && !values.getFirst().completeTypes().contains(type.typeId())
                        ? requests.expired.contains(type) ? "Resources Have Not Loaded. Refresh Or Reconnect ReSync" : "Loading ReSync Resources" : "Resource Not Found");
        slot.current(() -> manager.isCurrentServerConnection(connection));
        return slot;
    }

    private record Membership(long revision, FlowManager.TypedResourceMembershipSnapshot snapshot) {}

    private static final class MembershipRequests {
        private final Set<ReSyncResourceType> types = new LinkedHashSet<>();
        private final Set<ReSyncResourceType> expired = new HashSet<>();
        private final Map<ReSyncResourceType, TaskScheduler.ScheduledTask> timeouts = new HashMap<>();
    }

    private AgentEmbeds.Slot java(ReScreen screen, Instance.Binding binding, Instance instance, AgentEmbed embed) {
        String id = embed.attribute("id");
        if (id.isBlank()) return unavailable(embed, "A Java Choice ID Is Required");
        ControllerUiAccess access = binding.backend() == null ? null : binding.backend().getFeature(ControllerUiAccess.class).orElse(null);
        if (access == null || access.owner("java") != ControllerOwner.SERVICE) return unavailable(embed, "Java Management Is Unavailable For This Server");
        ControllerBinding controller = access.binding();
        Source<ControllerJava.Choice> source = source(new Key(binding, "java", controller), refresh -> access.ready("java").thenCompose(ignored -> {
            if (!controller.equals(access.binding())) return Async.failed(new IllegalStateException("The Java Controller Changed"));
            ControllerCall<ControllerJava.Empty> call = new ControllerCall<>(request(controller), controller, access.revision("java"), new ControllerJava.Empty());
            return access.transport().post(ControllerJava.ROOT + "catalog", call, ControllerJava.Catalog.class).thenApply(catalog -> {
                if (!controller.equals(access.binding())) throw new IllegalStateException("The Java Controller Changed");
                return catalog.choices();
            });
        }), () -> {});
        source.current = () -> controller.equals(access.binding());
        if (source.context == null) {
            AutoCloseable observation = access.observe(() -> publish(() -> source.load(false)));
            source.changed = () -> close(observation);
            source.context = observation;
        }
        AgentEmbeds.Slot slot = row(embed, source, choice -> choice.id().equals(id), ControllerJava.Choice::name,
                choice -> "Java " + choice.majorVersion() + " · " + choice.architecture() + (choice.managed() ? " · Managed" : " · System"),
                (card, update, current) -> card.addMountedWidget(button("edit.png", "Java Settings", () -> {
                    if (current.getAsBoolean()) openSettings(screen, instance, "Java");
                })));
        slot.current(() -> controller.equals(access.binding()));
        return slot;
    }

    private AgentEmbeds.Slot rewind(ReScreen screen, Instance.Binding binding, Instance instance, AgentEmbed embed) {
        String id = embed.attribute("id");
        if (id.isBlank()) return unavailable(embed, "A Rewind Point ID Is Required");
        FlowManager manager = FlowManager.getInstance();
        if (manager == null || manager.getClient() == null) return unavailable(embed, "Rewind Is Unavailable");
        if (!instance.rewindFeature().capability().available()) return unavailable(embed, instance.rewindFeature().capability().detail());
        Source<RewindModels.Entry> source = source(new Key(binding, "rewind", instance.rewindFeature()),
                refresh -> instance.rewindFeature().status().thenApply(status -> status.entries().stream()
                        .filter(point -> !point.changes().isEmpty() || point.checkpoint() || !point.reason().equalsIgnoreCase("Automatic Capture")).toList()), () -> {});
        AgentEmbeds.Slot slot = new AgentEmbeds.Slot();
        MountableButtonWidget card = AgentEmbeds.card(embed.label().isBlank() ? "Rewind" : embed.label(), "Rewind.png", "Loading Saved Point");
        ServerRewindController[] controller = {null};
        boolean[] closed = {false};
        boolean[] selected = {false};
        boolean[] reviewing = {false};
        SquareButtonWidget restore = button("reload.png", "Restore Reviewed Files", () -> {
            if (!closed[0] && binding.current() && controller[0] != null) controller[0].dispatch(RewindView.Action.RESTORE);
        });
        restore.setActive(false);
        Runnable changed = () -> {
            if (closed[0] || !binding.current() || controller[0] == null) return;
            RewindView view = controller[0].view();
            boolean found = view.events().stream().anyMatch(event -> event.id().equals(id));
            if (found && !selected[0] && view.browseable()) {
                selected[0] = true;
                if (!id.equals(view.selectedId())) {
                    controller[0].selectEvent(id);
                    return;
                }
            }
            if (found && selected[0] && reviewing[0] && enabled(view, RewindView.Action.ALL)) {
                reviewing[0] = false;
                controller[0].dispatch(RewindView.Action.ALL);
                return;
            }
            if (!view.notice().isBlank()) card.setDescription(view.notice());
            else if (found) card.setDescription(view.restoreSummary());
            restore.setActive(found && enabled(view, RewindView.Action.RESTORE));
        };
        SquareButtonWidget review = button("search.png", "Review Changes Before Restoring", () -> {
            if (closed[0] || !binding.current() || source.busy) return;
            reviewing[0] = true;
            selected[0] = false;
            if (controller[0] == null) controller[0] = new ServerRewindController(manager.getClient(), binding.metadata().id(), instance.rewindFeature(), () -> screen, changed);
            controller[0].load();
        });
        card.addMountedWidget(review);
        card.addMountedWidget(restore);
        SquareButtonWidget open = button("history.png", "Open This Point In Rewind", () -> {
            if (closed[0] || !binding.current()) return;
            ServerRewindScreen target = new ServerRewindScreen(screen, manager.getClient(), binding.metadata().id(), instance.rewindFeature());
            target.selectPointOnOpen(id);
            screens.application().setScreen(target);
        });
        card.addMountedWidget(open);
        SquareButtonWidget refresh = button("reverse.png", "Refresh Saved Points", () -> source.load(true));
        card.addMountedWidget(refresh);
        Consumer<Source<RewindModels.Entry>> bind = current -> {
            RewindModels.Entry point = unique(current.values, value -> value.id().equals(id));
            if (point != null) {
                String title = embed.label().isBlank() ? point.created() : embed.label();
                card.setName(title);
                card.setMessage(title);
                card.setDescription(point.changes().size() + (point.changesTruncated() ? "+" : "") + " Changed Files" + (point.checkpoint() ? " · Checkpoint" : "") + (point.gaps().isEmpty() ? "" : " · " + point.gaps().size() + " Recording Gaps"));
                card.setHint(point.reason());
            } else card.setDescription(current.detail("Saved Point Not Found"));
            review.setActive(point != null && !current.busy);
            open.setActive(point != null);
            refresh.setActive(!current.busy);
            restore.setActive(point != null && controller[0] != null && enabled(controller[0].view(), RewindView.Action.RESTORE));
        };
        slot.show(card);
        slot.release(() -> {
            closed[0] = true;
            source.leave(bind);
            if (controller[0] != null) controller[0].close();
        });
        source.join(bind);
        return slot;
    }

    private static boolean enabled(RewindView view, RewindView.Action action) {
        RewindView.Control control = view.controls().get(action);
        return control != null && control.active() && control.visible();
    }

    private AgentEmbeds.Slot network(ReScreen screen, Instance.Binding binding, Instance instance, AgentEmbed embed) {
        String id = embed.attribute("id");
        if (id.isBlank()) return unavailable(embed, "A Network ID Is Required");
        Source<ServerScreenHost.NetworkView> source = source(new Key(binding, "networks", ""), refresh -> screens.networks(), () -> {});
        if (source.context == null) {
            Runnable listener = () -> publish(() -> source.load(true));
            screens.addNetworkChangeListener(listener);
            source.changed = () -> screens.removeNetworkChangeListener(listener);
            source.context = listener;
        }
        return row(embed, source, value -> value.id().equals(id) && (value.members().contains(binding.metadata().id()) || value.proxyId().equals(binding.metadata().id())),
                ServerScreenHost.NetworkView::name, value -> value.status() + " · " + value.members().size() + " Servers",
                (card, update, current) -> card.addMountedWidget(button("edit.png", "Network Settings", () -> {
                    if (current.getAsBoolean()) screens.openNetworkSettings(screen, id);
                })));
    }

    private record World(String name, String environment, String difficulty, boolean loaded) {}
    private record WorldCatalog(Map<String, World> worlds, boolean available) {
        private WorldCatalog { worlds = Map.copyOf(worlds); }
    }

    private AgentEmbeds.Slot world(ReScreen screen, Instance.Binding binding, Instance instance, AgentEmbed embed) {
        String id = embed.attribute("id");
        if (id.isBlank()) return unavailable(embed, "An Exact World Name Is Required");
        FlowManager manager = FlowManager.getInstance();
        if (manager == null) return unavailable(embed, "ReSync Worlds Are Unavailable");
        FlowManager.ServerConnectionToken connection = manager.captureServerConnectionToken(binding.metadata().id());
        if (!manager.isCurrentServerConnection(connection)) return unavailable(embed, "Connect This Server To ReSync");
        Source<WorldCatalog> source = source(new Key(binding, "worlds", connection), refresh -> AsyncTools.supply(TaskSchedulers.current(), () -> {
            if (!manager.isCurrentServerConnection(connection)) throw new IllegalStateException("The ReSync Connection Changed");
            WorldSnapshot snapshot = manager.currentWorldSnapshot(connection);
            if (refresh || snapshot == null) manager.requestWorldSnapshot(connection, refresh);
            if (snapshot == null) return List.of(new WorldCatalog(Map.of(), false));
            Map<String, World> worlds = new LinkedHashMap<>();
            for (WorldRegistryEntry value : snapshot.getWorlds()) {
                World world = new World(value.getWorldName(), value.getEnvironment(), value.getDifficulty(), value.isLoaded());
                if (worlds.putIfAbsent(world.name(), world) != null) throw new IllegalStateException("The World List Contains Duplicate Names");
            }
            return List.of(new WorldCatalog(worlds, true));
        }), () -> {});
        source.current = () -> manager.isCurrentServerConnection(connection);
        if (source.context == null) {
            AutoCloseable watch = connection.source().watchWorldData();
            AutoCloseable listener;
            try {
                listener = manager.observeTypedMembership(connection, () -> source.load(false));
            } catch (RuntimeException | Error failure) {
                close(watch);
                throw failure;
            }
            source.context = listener;
            source.changed = () -> {
                close(listener);
                close(watch);
            };
        }
        AgentEmbeds.Slot slot = row(embed, source, value -> value.available() && value.worlds().containsKey(id), ignored -> id,
                value -> { World world = value.worlds().get(id); return (world.loaded() ? "Loaded" : "Unloaded") + " · " + world.environment() + " · " + world.difficulty(); },
                (card, update, current) -> {
                    SquareButtonWidget map = button("minecraft.png", "Open World Map", () -> {
                        if (current.getAsBoolean()) manager.openWorldMap(connection.serverId(), screens.serverView(instance), id);
                    });
                    card.addMountedWidget(map);
                    card.addMountedWidget(button("edit.png", "World Settings", () -> {
                        if (current.getAsBoolean()) manager.openStudioDocument(connection.serverId(), "world:" + id, studio -> studio.openWorkspaceResource("world", id));
                    }));
                    update.accept(value -> map.setActive(value.worlds().get(id).loaded()));
                }, values -> values.isEmpty() || !values.getFirst().available() ? "Worlds Have Not Loaded. Refresh Or Reconnect ReSync" : "World Not Found");
        slot.current(source.current);
        return slot;
    }

    private record ProjectCatalog(List<String> ids, long revision, long authorityEpoch, boolean available) {
        private ProjectCatalog { ids = List.copyOf(ids); }
    }

    private AgentEmbeds.Slot worldgen(ReScreen screen, Instance.Binding binding, Instance instance, AgentEmbed embed) {
        String id = embed.attribute("id");
        if (id.isBlank()) return unavailable(embed, "A World Generation Project ID Is Required");
        FlowManager manager = FlowManager.getInstance();
        WorldGenManager projects = WorldGenManager.getInstance();
        if (manager == null || projects == null) return unavailable(embed, "World Generation Is Unavailable");
        FlowManager.ServerConnectionToken connection = manager.captureServerConnectionToken(binding.metadata().id());
        if (!manager.isCurrentServerConnection(connection)) return unavailable(embed, "Connect This Server To ReSync");
        ProjectCatalog[] resident = {null};
        Source<ProjectCatalog> source = source(new Key(binding, "worldgen", connection), refresh -> AsyncTools.supply(TaskSchedulers.current(), () -> {
            if (!manager.isCurrentServerConnection(connection)) throw new IllegalStateException("The ReSync Connection Changed");
            WorldGenManager.ProjectListReadSnapshot snapshot = projects.snapshotProjectList(connection.serverId());
            if (refresh || snapshot == null) projects.requestProjectList(connection.serverId());
            if (snapshot == null || !projects.isCurrentProjectListSnapshot(snapshot)) return List.of(new ProjectCatalog(List.of(), 0L, 0L, false));
            ProjectCatalog admitted = resident[0];
            if (admitted == null || admitted.revision() != snapshot.revision() || admitted.authorityEpoch() != snapshot.authorityEpoch() || !admitted.ids().equals(snapshot.projectIds())) {
                admitted = new ProjectCatalog(snapshot.projectIds(), snapshot.revision(), snapshot.authorityEpoch(), true);
                resident[0] = admitted;
            }
            return List.of(admitted);
        }), () -> {});
        source.current = () -> manager.isCurrentServerConnection(connection);
        if (source.context == null) {
            AutoCloseable subscription = projects.observeProjects(connection, () -> source.load(false));
            source.changed = () -> close(subscription);
            AutoCloseable connectionChanges = manager.observeTypedMembership(connection, () -> {
                if (!source.current.getAsBoolean()) { source.load(false); close(subscription); }
            });
            source.context = subscription;
            source.changed = () -> { close(subscription); close(connectionChanges); };
        }
        AgentEmbeds.Slot slot = row(embed, source, project -> project.available() && project.ids().contains(id), ignored -> id,
                project -> "World Generation Project",
                (card, update, current) -> card.addMountedWidget(button("edit.png", "Open World Generation Editor", () -> {
                    if (current.getAsBoolean()) manager.openStudioDocument(connection.serverId(), "worldgen:" + id, studio -> studio.openWorkspaceResource("worldgen", id));
                })), values -> values.isEmpty() || !values.getFirst().available() ? "Projects Have Not Loaded. Refresh Or Reconnect ReSync" : "Project Not Found");
        slot.current(source.current);
        return slot;
    }

    private AgentEmbeds.Slot job(ReScreen screen, Instance.Binding binding, Instance instance, AgentEmbed embed) {
        String feature = embed.attribute("feature");
        String namespace = embed.attribute("namespace");
        String requestId = embed.attribute("request");
        if (feature.isBlank() || namespace.isBlank() || requestId.isBlank()) return unavailable(embed, "A Job Feature, Request Namespace And Request ID Are Required");
        ControllerUiAccess access = binding.backend() == null ? null : binding.backend().getFeature(ControllerUiAccess.class).orElse(null);
        if (access == null) return unavailable(embed, "Controller Jobs Are Unavailable");
        ControllerBinding controller = access.binding();
        ControllerRequest original = new ControllerRequest(namespace, requestId);
        Key key = new Key(binding, "jobs", new JobIdentity(controller, feature, original));
        JobWatch watch = jobs.computeIfAbsent(key, ignored -> new JobWatch(key, access, controller, feature, original));
        AgentEmbeds.Slot slot = new AgentEmbeds.Slot();
        MountableButtonWidget card = AgentEmbeds.card(embed.label().isBlank() ? "Job" : embed.label(), "terminal.png", "Loading Job");
        SquareButtonWidget cancel = button("stop.png", "Cancel Job", () -> watch.cancel());
        card.addMountedWidget(cancel);
        PopupWidget[] confirmation = {null};
        boolean[] released = {false};
        boolean java = feature.equals("java");
        SquareButtonWidget close = button("close.png", "Close Interrupted Change", () -> {
            ControllerOperation receipt = watch.receipt;
            if (released[0] || !watch.active() || !closableRecovery(controller, receipt)) return;
            boolean rename = receipt.kind().equals("files-rename");
            String closeTitle = java ? "Close Interrupted Java Install" : rename ? "Close Interrupted File Rename" : "Close Interrupted Resource Change";
            if (confirmation[0] != null) {
                confirmation[0].hideImmediately();
                screen.remove(confirmation[0]);
            }
            PopupWidget.Builder dialog = new PopupWidget.Builder(closeTitle).width(470).setResizable(true);
            dialog.addRow("", new MountableButtonWidget.Builder("Original Outcome Is Unknown")
                    .description(java ? "Inspect Your Installed Java Runtimes Before Closing This Recovery"
                            : rename ? "Inspect The Original And Destination File Names Before Closing This Recovery"
                            : "Inspect The Resource File And Its Enabled State Before Closing This Recovery").build());
            dialog.addRow("", new MountableButtonWidget.Builder("Existing Files Will Be Preserved")
                    .description("This Closes The Old Request As Abandoned. It Does Not Change Or Restore Files").build());
            dialog.addRow("", new MountableButtonWidget.Builder("Original Request").description(original.id()).build());
            dialog.addTitleAction("Close Interrupted Request", () -> {
                confirmation[0].hideImmediately();
                if (released[0] || !watch.active()) return;
                if (!Objects.equals(watch.receipt, receipt) || !closableRecovery(controller, watch.receipt)) {
                    new Notification("Recovery Changed", "Refresh The Job And Review It Again", Notification.Type.INFO);
                    return;
                }
                watch.closeRecovery(receipt);
            }, PopupWidget.TitleActionRole.DESTRUCTIVE);
            confirmation[0] = dialog.build();
            screen.addDrawableChild(confirmation[0]);
            confirmation[0].show();
        });
        close.setVisible(false);
        card.addMountedWidget(close);
        card.addMountedWidget(button("reload.png", "Refresh Job", watch::start));
        Consumer<JobWatch> update = current -> {
            ControllerOperation receipt = current.receipt;
            boolean exact = receipt != null && (embed.attribute("id").isBlank() || embed.attribute("id").equals(receipt.id()));
            card.setDescription(!current.failure.isBlank() ? current.failure : !exact ? receipt == null ? "Loading Job" : "The Job Identity Changed" : state(receipt.state()) + " · " + receipt.progress() / 10 + "% · " + receipt.detail());
            cancel.setActive(exact && !current.cancelling && !receipt.terminal() && receipt.state() != ControllerOperation.State.CANCELLING && receipt.state() != ControllerOperation.State.RECOVERY);
            close.setVisible(exact && closableRecovery(controller, receipt));
            close.setHint(java ? "Close Interrupted Java Install" : receipt != null && receipt.kind().equals("files-rename") ? "Close Interrupted File Rename" : "Close Interrupted Resource Change");
            close.setActive(!current.cancelling);
        };
        slot.show(card);
        slot.current(watch::current);
        slot.release(() -> {
            released[0] = true;
            if (confirmation[0] != null) {
                confirmation[0].hideImmediately();
                screen.remove(confirmation[0]);
            }
            watch.leave(update);
        });
        watch.join(update);
        return slot;
    }

    private static ControllerRequest request(ControllerBinding binding) {
        return new ControllerRequest(binding.scope().requestNamespace(), UUID.randomUUID().toString());
    }

    private static boolean closableRecovery(ControllerBinding binding, ControllerOperation receipt) {
        return receipt != null && receipt.state() == ControllerOperation.State.RECOVERY && binding.association().source() == ControllerAssociation.Source.LOCAL
                && (receipt.feature().equals("java") && receipt.kind().equals("install")
                || receipt.feature().equals("content-v1") && Set.of("enable", "files-rename").contains(receipt.kind()));
    }

    private static String state(ControllerOperation.State state) {
        return switch (state) {
            case ACCEPTED -> "Queued";
            case RUNNING -> "Running";
            case WAITING -> "Waiting";
            case CANCELLING -> "Cancelling";
            case SUCCEEDED -> "Complete";
            case FAILED -> "Failed";
            case CANCELLED -> "Cancelled";
            case ABANDONED -> "Interrupted";
            case RECOVERY -> "Needs Recovery";
            case EXPIRED -> "Expired";
        };
    }

    private final class JobWatch {
        private final Key key;
        private final ControllerUiAccess access;
        private final ControllerBinding binding;
        private final String feature;
        private final ControllerRequest original;
        private final Set<Consumer<JobWatch>> members = new LinkedHashSet<>();
        private ControllerOperations.Observation observation;
        private ControllerOperation receipt;
        private String failure = "";
        private boolean loading;
        private boolean cancelling;
        private long generation;

        private JobWatch(Key key, ControllerUiAccess access, ControllerBinding binding, String feature, ControllerRequest original) {
            this.key = key; this.access = access; this.binding = binding; this.feature = feature; this.original = original;
        }

        private boolean current() { return key.binding().current() && binding.equals(access.binding()); }
        private boolean active() { return current() && !members.isEmpty() && jobs.get(key) == this; }
        private void join(Consumer<JobWatch> member) { members.add(member); member.accept(this); if (receipt == null) start(); }
        private void leave(Consumer<JobWatch> member) {
            if (!members.remove(member) || !members.isEmpty()) return;
            jobs.remove(key, this);
            generation++;
            if (observation != null) observation.close();
        }
        private void publishState() { for (Consumer<JobWatch> member : List.copyOf(members)) member.accept(this); }
        private void start() {
            if (!active() || loading) return;
            loading = true;
            long admitted = ++generation;
            if (observation != null) { observation.close(); observation = null; }
            Async<ControllerOperation> read;
            try { read = access.ready(feature).thenCompose(ignored -> access.client().operation(binding.scope(), feature, original)); }
            catch (RuntimeException problem) { loading = false; failure = failure(problem); publishState(); return; }
            read.whenComplete((value, problem) -> publish(() -> {
                loading = false;
                if (!active() || admitted != generation) return;
                failure = problem == null ? "" : failure(problem);
                if (problem == null) {
                    receipt = value;
                    try {
                        observation = access.operations().observe(binding.scope(), feature, original, value, changed -> publish(() -> {
                            if (!active() || admitted != generation) return;
                            receipt = changed;
                            failure = "";
                            publishState();
                        }));
                        observation.terminal().whenComplete((terminal, uncertain) -> publish(() -> {
                            if (!active() || admitted != generation || uncertain == null) return;
                            failure = failure(uncertain);
                            publishState();
                        }));
                    } catch (RuntimeException unavailable) { failure = failure(unavailable); }
                }
                publishState();
            }));
        }
        private void cancel() {
            if (!active() || cancelling || receipt == null || receipt.terminal()) return;
            cancelling = true;
            publishState();
            Async<ControllerOperation> cancellation;
            try {
                ControllerCall<ControllerCancel> call = new ControllerCall<>(request(binding), binding, access.revision(feature), new ControllerCancel(original, feature, receipt.revision()));
                cancellation = access.client().cancel(call);
            } catch (RuntimeException problem) { cancelling = false; failure = failure(problem); publishState(); return; }
            cancellation.whenComplete((value, problem) -> publish(() -> {
                if (!active()) return;
                cancelling = false;
                failure = problem == null ? "" : failure(problem);
                publishState();
                if (problem == null) start();
            }));
        }

        private void closeRecovery(ControllerOperation originalReceipt) {
            if (!active() || cancelling || !Objects.equals(receipt, originalReceipt) || !closableRecovery(binding, receipt)) return;
            cancelling = true;
            publishState();
            Async<ControllerOperation> closing;
            ControllerCatalogue catalogue;
            try {
                catalogue = access.catalogue();
                ControllerCall<ControllerCancel> call = new ControllerCall<>(request(binding), binding, access.revision(feature), new ControllerCancel(original, feature, originalReceipt.revision()));
                closing = access.transport().post("/controller/features/" + feature + "/abandon", call, ControllerOperation.class);
            } catch (RuntimeException problem) { cancelling = false; failure = failure(problem); publishState(); return; }
            closing.whenComplete((value, problem) -> publish(() -> {
                if (!active()) return;
                cancelling = false;
                failure = problem == null ? "" : failure(problem);
                if (problem == null) {
                    receipt = value;
                    if (catalogue != null) access.reloadCatalogue(catalogue.stamp());
                }
                publishState();
                if (problem == null) start();
            }));
        }
    }

    private static void close(AutoCloseable value) {
        try { value.close(); }
        catch (Exception problem) { Notification.error("Agent Cleanup Failed", failure(problem), problem); }
    }

    private void openSettings(ReScreen screen, Instance instance, String tab) {
        screens.openServerConfiguration(screen, screens.serverView(instance), tab, "");
    }

    @FunctionalInterface
    private interface Actions<T> {
        void mount(MountableButtonWidget card, Consumer<Consumer<T>> update, BooleanSupplier current);
    }

    private <T> AgentEmbeds.Slot row(AgentEmbed embed, Source<T> source, Function<T, Boolean> matches, Function<T, String> title, Function<T, String> detail, Actions<T> actions) {
        return row(embed, source, matches, title, detail, actions, ignored -> "Not Found. Use An Exact ID");
    }

    private <T> AgentEmbeds.Slot row(AgentEmbed embed, Source<T> source, Function<T, Boolean> matches, Function<T, String> title, Function<T, String> detail, Actions<T> actions, Function<List<T>, String> missing) {
        AgentEmbeds.Slot slot = new AgentEmbeds.Slot();
        MountableButtonWidget card = AgentEmbeds.card(embed.label().isBlank() ? embed.kind() : embed.label(), AgentEmbeds.icon(embed.kind()), "Loading");
        slot.show(card);
        boolean[] released = {false};
        List<T> selected = new ArrayList<>(1);
        List<Consumer<T>> updates = new ArrayList<>();
        Guard alive = new Guard(() -> !released[0] && source.key.current() && source.current.getAsBoolean(), () -> !source.busy && !selected.isEmpty());
        actions.mount(card, updates::add, alive);
        SquareButtonWidget refresh = button("reload.png", "Refresh", () -> source.load(true));
        card.addMountedWidget(refresh);
        Consumer<Source<T>> bind = current -> {
            selected.clear();
            T match = unique(current.values, matches);
            if (match == null || !current.failure.isBlank()) {
                card.setDescription(reference(embed, current.detail(missing.apply(current.values))));
                for (Widget button : card.getChildWidgets()) button.setActive(false);
                refresh.setActive(!current.busy);
                return;
            }
            selected.add(match);
            card.setName(title.apply(match));
            card.setMessage(title.apply(match));
            card.setDescription(detail.apply(match));
            for (Widget button : card.getChildWidgets()) button.setActive(true);
            for (Consumer<T> update : updates) update.accept(match);
            if (current.busy || alive.busy) for (Widget button : card.getChildWidgets()) button.setActive(false);
            refresh.setActive(!current.busy && !alive.busy);
            if (alive.busy) card.setDescription("Working");
        };
        alive.changed = () -> bind.accept(source);
        slot.release(() -> { released[0] = true; source.leave(bind); });
        source.join(bind);
        return slot;
    }

    static SquareButtonWidget button(String icon, String hint, Runnable action) {
        return new SquareButtonWidget.Builder().imagePath(icon).hint(hint).size(18, 18).onClick(action).build();
    }

    static String reference(AgentEmbed embed, String status) {
        if (!reSync(embed.kind())) return status;
        String typeId = embed.kind().equals("resync") ? embed.attribute("type") : embed.kind().replace('-', '_');
        ReSyncResourceType type = ReSyncResourceType.byTypeId(typeId);
        FlowManager manager = FlowManager.getInstance();
        String id = embed.attribute("id");
        String name = id.isBlank() || typeId.isBlank() ? embed.label() : manager == null || embed.server().isBlank()
            ? ResourceNames.empty().label(typeId, id) : manager.resourceName(embed.server(), typeId, id);
        String reference = (type == null ? typeId : type.displayName()) + " · " + name;
        return reference + " · " + status;
    }

    static AgentEmbeds.Slot unavailable(AgentEmbed embed, String reason) {
        AgentEmbeds.Slot slot = new AgentEmbeds.Slot();
        MountableButtonWidget card = AgentEmbeds.card(embed.label().isBlank() ? embed.kind() : embed.label(), AgentEmbeds.icon(embed.kind()), reference(embed, reason));
        card.setActive(false);
        slot.unresolved(true);
        slot.show(card);
        return slot;
    }

    private static <T extends AnimatedWidget> void hide(AgentEmbeds.Slot slot, T[] shown, MountableButtonWidget waiting, String detail) {
        if (shown[0] != null) WidgetCleanup.cleanup(shown[0]);
        shown[0] = null;
        waiting.setDescription(detail);
        slot.show(waiting);
    }

    static <T> T unique(List<T> values, Function<T, Boolean> matches) {
        T found = null;
        for (T value : values) {
            if (!matches.apply(value)) continue;
            if (found != null) return null;
            found = value;
        }
        return found;
    }

    static void action(String title, BooleanSupplier current, SupplierAction operation, Runnable changed) {
        Guard guard = current instanceof Guard value ? value : null;
        if (guard != null ? !guard.ready() : !current.getAsBoolean()) return;
        if (guard != null) guard.begin();
        try {
            operation.run().whenComplete((result, failure) -> publish(() -> {
                if (guard != null) guard.finish();
                if (guard != null ? !guard.owned() : !current.getAsBoolean()) return;
                if (failure != null) Notification.error(title + " Failed", failure(failure), failure);
                changed.run();
            }));
        } catch (RuntimeException failure) {
            if (guard != null) guard.finish();
            Notification.error(title + " Failed", failure(failure), failure);
        }
    }

    private static final class Guard implements BooleanSupplier {
        private final BooleanSupplier current;
        private final BooleanSupplier ready;
        private Runnable changed = () -> {};
        private boolean busy;
        private Guard(BooleanSupplier current, BooleanSupplier ready) { this.current = current; this.ready = ready; }
        @Override public boolean getAsBoolean() { return current.getAsBoolean(); }
        private boolean ready() { return !busy && current.getAsBoolean() && ready.getAsBoolean(); }
        private boolean owned() { return current.getAsBoolean(); }
        private void begin() { busy = true; changed.run(); }
        private void finish() { busy = false; changed.run(); }
    }

    @FunctionalInterface
    interface SupplierAction { Async<?> run(); }

    static String failure(Throwable problem) {
        Throwable cause = problem;
        while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
        return Objects.requireNonNullElse(cause.getMessage(), "The Server Did Not Respond");
    }

    static void publish(Runnable runnable) { ScreenManager.getInstance().execute(runnable); }

    @SuppressWarnings("unchecked")
    private <T> Source<T> existing(Key key) { return (Source<T>) sources.get(key); }

    private <T> Source<T> source(Key key, Loader<T> loader, Runnable close) {
        Source<T> existing = existing(key);
        if (existing != null) return existing;
        Source<T> created = new Source<>(key, loader, close);
        sources.put(key, created);
        return created;
    }

    private final class Source<T> {
        private final Key key;
        private final Loader<T> loader;
        private final Runnable close;
        private final Set<Consumer<Source<T>>> members = new LinkedHashSet<>();
        private List<T> values = List.of();
        private Runnable changed = () -> {};
        private Object context;
        private BooleanSupplier current = () -> true;
        private Async<List<T>> pending;
        private boolean loaded;
        private boolean busy;
        private boolean again;
        private boolean refreshAgain;
        private String failure = "";

        private Source(Key key, Loader<T> loader, Runnable close) { this.key = key; this.loader = loader; this.close = close; }

        private boolean active() { return !members.isEmpty() && key.current() && current.getAsBoolean() && sources.get(key) == this; }
        private void publishState() { for (Consumer<Source<T>> member : List.copyOf(members)) member.accept(this); }

        private String detail(String missing) {
            if (!failure.isBlank()) return failure;
            if (!loaded) return "Loading";
            return missing;
        }

        private void join(Consumer<Source<T>> member) {
            members.add(member);
            member.accept(this);
            if (!loaded) load(false);
        }

        private void leave(Consumer<Source<T>> member) {
            if (!members.remove(member) || !members.isEmpty()) return;
            retire();
        }

        private void retire() {
            if (!sources.remove(key, this)) return;
            if (pending != null) pending.cancel();
            try { changed.run(); }
            finally { close.run(); }
        }

        private void load(boolean refresh) {
            if (members.isEmpty() || !key.current() || sources.get(key) != this) return;
            if (!current.getAsBoolean()) {
                values = List.of();
                failure = "The Server Connection Changed";
                for (Consumer<Source<T>> member : List.copyOf(members)) member.accept(this);
                return;
            }
            if (busy) { again = true; refreshAgain |= refresh; return; }
            busy = true;
            for (Consumer<Source<T>> member : List.copyOf(members)) member.accept(this);
            try {
                pending = loader.load(refresh);
                pending.whenComplete((next, problem) -> publish(() -> {
                    if (members.isEmpty() || !key.current() || !current.getAsBoolean() || sources.get(key) != this) return;
                    busy = false;
                    loaded = true;
                    failure = problem == null ? "" : failure(problem);
                    values = problem == null ? List.copyOf(next) : List.of();
                    for (Consumer<Source<T>> member : List.copyOf(members)) member.accept(this);
                    if (again) { boolean force = refreshAgain; again = false; refreshAgain = false; load(force); }
                }));
            } catch (RuntimeException problem) {
                busy = false;
                loaded = true;
                failure = failure(problem);
                values = List.of();
                for (Consumer<Source<T>> member : List.copyOf(members)) member.accept(this);
            }
        }
    }
}
