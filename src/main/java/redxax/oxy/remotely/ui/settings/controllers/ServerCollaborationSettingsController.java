package redxax.oxy.remotely.ui.settings.controllers;

import restudio.rebase.collaboration.CollaborationWire;
import restudio.rebase.collaboration.CollaborationAccess;
import restudio.rebase.collaboration.ServerCollaborationModels.Participant;
import restudio.rebase.collaboration.ServerCollaborationModels.Policy;
import restudio.rebase.collaboration.ServerCollaborationModels.PolicyRequest;
import restudio.rebase.collaboration.ServerCollaborationModels.RespondRequest;
import restudio.rebase.collaboration.ServerCollaborationModels.Scope;
import restudio.rebase.collaboration.ServerCollaborationModels.Server;
import restudio.rebase.collaboration.ServerCollaborationModels.Session;
import restudio.rebase.collaboration.ServerCollaborationOwner;
import restudio.rebase.collaboration.ServerCollaborationOwner.Connection;
import restudio.rebase.collaboration.ServerCollaborationRuntime.Allowance;
import restudio.rebase.collaboration.ServerCollaborationRuntime.Approval;
import restudio.rebase.collaboration.ServerCollaborationRuntime.ApprovalDecision;
import restudio.rebase.collaboration.ServerCollaborationRuntime.Binding;
import restudio.rebase.collaboration.ServerCollaborationRuntime.Snapshot;
import restudio.rebase.restudio.collaboration.CollaborationClient;
import restudio.rebase.restudio.collaboration.CollaborationModels.Access;
import restudio.rebase.restudio.collaboration.CollaborationModels.Grant;
import restudio.rebase.restudio.collaboration.CollaborationModels.Source;
import restudio.rebase.restudio.community.ReStudioCommunityProvider;
import restudio.rebase.restudio.community.ReStudioCommunityProviders;
import restudio.rebase.ui.screens.collaboration.PermissionEditor;
import redxax.oxy.remotely.util.AsyncTools;
import redxax.oxy.remotely.util.TaskSchedulers;
import restudio.rescreen.platform.Async;
import restudio.rescreen.render.TextRenderer;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.core.WidgetCleanup;
import restudio.rescreen.ui.settings.Setting;
import restudio.rescreen.ui.settings.SettingsScreen;
import restudio.rescreen.ui.widgets.AnimatedButton;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.DropDownWidget;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.ui.widgets.PopupWidget.PopupRow;
import restudio.rescreen.ui.widgets.TextInputWidget;
import restudio.rescreen.ui.widgets.ToggleWidget;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.Notification;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Supplier;

public final class ServerCollaborationSettingsController {
    private final Supplier<Screen> popupOwner;
    private ServerCollaborationSettingsProvider provider;
    private ServerCollaborationOwner runtime;
    private final Setting setting = new Setting.Builder("ReCollab").build();
    private final List<Setting> settings = List.of(setting);
    private Consumer<Snapshot> listener;
    private final Runnable changed;
    private Snapshot snapshot;
    private Binding sourceBinding;
    private Snapshot queued;
    private boolean scheduled;
    private boolean closed;
    private boolean busy;
    private long operation;
    private long projection;
    private long form;
    private PopupWidget popup;
    private Screen formOwner;
    private Supplier<Boolean> popupCurrent;
    private View rendered;
    private final Map<String, ResidentRow> residents = new LinkedHashMap<>();
    private final Map<MountableButtonWidget, Portrait> portraits = new LinkedHashMap<>();
    private DropDownWidget<Sharing> sharing;

    public ServerCollaborationSettingsController(Supplier<Screen> popupOwner, ServerCollaborationSettingsProvider provider,
                                                 Runnable changed) {
        this.popupOwner = Objects.requireNonNull(popupOwner);
        this.provider = provider == null ? ServerCollaborationSettingsProvider.unavailable() : provider;
        this.runtime = this.provider.runtime();
        this.changed = changed == null ? () -> {} : changed;
        if (this.provider.available()) {
            long stamp = projection;
            listener = value -> receive(stamp, value);
            runtime.addListener(listener);
            receive(stamp, runtime.snapshot());
        } else {
            setting.addRow("", message("Collaboration Unavailable", this.provider.reason().isBlank() ? "This Server Cannot Host Collaboration" : this.provider.reason()));
        }
    }

    public List<Setting> getSettings() {
        return closed ? List.of() : settings;
    }

    public String resourceId() {
        Binding binding = sourceBinding;
        return binding == null || binding.server() == null ? "" : binding.server().id();
    }

    public boolean available() {
        return provider.available();
    }

    private synchronized void receive(long stamp, Snapshot value) {
        if (closed || projection != stamp || !provider.active()) return;
        queued = value;
        if (scheduled) return;
        scheduled = true;
        ScreenManager.getInstance().execute(() -> publish(stamp));
    }

    private void publish(long stamp) {
        synchronized (this) {
            if (closed || projection != stamp || !provider.active()) return;
            snapshot = queued;
            sourceBinding = binding(snapshot);
            queued = null;
            scheduled = false;
        }
        if (popupCurrent != null && !popupCurrent.get()) closePopup();
        refresh();
    }

    private void adopt(ServerCollaborationSettingsProvider next) {
        if (closed || next == null || !next.active() || !next.available() || next.runtime() == runtime || !provider.sourceId().equals(next.sourceId())) return;
        runtime.removeListener(listener);
        closePopup();
        synchronized (this) {
            if (closed) return;
            provider = next;
            runtime = next.runtime();
            long stamp = ++projection;
            queued = null;
            scheduled = false;
            listener = value -> receive(stamp, value);
            runtime.addListener(listener);
        }
    }

    private Binding binding(Snapshot value) {
        if (value == null) return null;
        return value.bindings().stream().filter(entry -> provider.sourceId().equals(entry.sourceId())).findFirst().orElse(null);
    }

    private Session session(Snapshot value, Server server) {
        if (value == null || server == null) return null;
        return value.sessions().stream().filter(entry -> server.id().equals(entry.serverId()) && "ACTIVE".equals(entry.state()))
                .findFirst().orElse(null);
    }

    private void refresh() {
        Binding binding = sourceBinding;
        Server server = binding == null ? null : binding.server();
        Session session = session(snapshot, server);
        List<Approval> approvals = snapshot == null || session == null ? List.of()
                : snapshot.approvals().stream().filter(value -> session.id().equals(value.sessionId())).toList();
        List<Allowance> allowances = snapshot == null || session == null ? List.of()
                : snapshot.allowances().stream().filter(value -> session.id().equals(value.sessionId())).toList();
        String error = binding != null && !binding.error().isBlank() ? binding.error() : snapshot == null ? "" : snapshot.error();
        boolean reviewRequired = session != null && runtime.reviewRequired(session.id());
        ServerView serverView = binding == null ? null : new ServerView(server == null ? "" : server.id(),
                server == null ? "" : server.ownerId(), server == null ? "" : server.revision(), server == null ? "" : server.name(),
                server != null && server.enabled(), server == null ? Policy.DEFAULT : server.policy(), server != null && server.hostingAllowed(), binding.bound(), binding.busy(), binding.error());
        Map<String, Connection> connections = new LinkedHashMap<>();
        if (session != null) for (Participant participant : session.participants()) connections.put(participant.id(), runtime.participantConnection(session.id(), participant.id()));
        SessionView sessionView = session == null ? null : new SessionView(session.id(), session.generation(), session.participants(), Map.copyOf(connections));
        boolean preparation = runtime.preparationRequired();
        View next = new View(serverView, sessionView, approvals, allowances, error, busy, reviewRequired, preparation);
        if (next.equals(rendered)) return;
        rendered = next;
        List<PopupRow> rows = new ArrayList<>();
        boolean ready = binding != null && binding.bound() && server != null;
        rows.add(sharing(server, ready && !busy && !binding.busy()));
        if (ready) {
            Policy policy = server.policy();
            boolean active = !busy && !binding.busy();
            rows.add(entry("joins", "Approve Joins", "Ask You Before Someone With Server Access Joins",
                    !policy.autoAccept(), active, "", null, value -> updatePolicy(server, new Policy(policy.alwaysOn(), !value, policy.reviewRequired()))));
            rows.add(entry("review", "Review Actions", "Apply Action Approval To Current Participants And New Joins",
                    policy.reviewRequired() || reviewRequired, active, "", null, value -> updateReview(server, session, value)));
        }
        if (preparation) {
            String approval = provider.sharingApproval();
            if (approval.isBlank()) {
                rows.add(entry("prepare", "Set Up Server Sharing", "Approve Sharing With Your ReStudio Account Before Inviting People",
                        null, !busy, "Prepare Sharing", () -> run("Prepare Sharing", runtime::prepare, true), null));
            } else {
                ServerCollaborationSettingsProvider selected = provider;
                rows.add(entry("prepare", "Start Sharing In Always Mode", approval, null, !busy,
                        "Approve Server Sharing", () -> run("Approve Server Sharing", () -> approveSharing(selected), true), null));
            }
        } else if (!ready) {
            rows.add(entry("state", binding != null && binding.busy() ? "Preparing ReCollab" : "Collaboration Unavailable",
                    binding == null ? "Open This Server With A Signed In Account To Prepare Sharing" : binding.error()));
        } else if (binding.busy() || busy) {
            rows.add(entry("state", "Updating ReCollab", "Wait For The Current Change To Finish"));
        }
        if (!error.isBlank()) rows.add(entry("error", "Collaboration Failed", error));
        if (ready && server.enabled() && session == null && !binding.busy() && !busy) {
            rows.add(entry("start", "Sharing Is Paused", "Start A Session To Receive Join Requests", null, true, "Start Sharing", () -> {
                if (currentServer(server)) run("Start Sharing", () -> runtime.enable(server.id(), true));
            }, null));
        }
        if (session != null) {
            int active = 0;
            int pending = 0;
            for (Participant participant : session.participants()) {
                if ("PENDING".equals(participant.state())) {
                    pending++;
                    rows.add(person("join-" + participant.id(), participant, "Requests To Join " + server.name(),
                            !busy, "Review Join", () -> showJoin(server, session, participant)));
                } else if ("ACCEPTED".equals(participant.state())) {
                    active++;
                    boolean owner = participant.userId().equals(session.ownerId());
                    Connection connection = connections.getOrDefault(participant.id(), Connection.UNKNOWN);
                    String state = switch (connection) {
                        case CONNECTED -> "Connected";
                        case CONNECTING -> "Connecting";
                        case DISCONNECTED -> "Disconnected";
                        case UNKNOWN -> "Connection Unavailable";
                    };
                    rows.add(person("participant-" + participant.id(), participant,
                            state + " · " + (owner ? "Owner" : participant.reviewRequired() ? "Actions Need Approval" : "Using Granted Permissions"),
                            !busy, "Manage", () -> showAccess(server, session, participant)));
                }
            }
            if (active == 0 && pending == 0) rows.add(entry("participants", "No Participants", "People With Server Access Can Join While Sharing Is On"));
            for (Approval approval : approvals) {
                rows.add(entry("approval-" + approval.id(), approval.displayName(), actionName(approval.action()) + " · " + approval.path(),
                        null, !busy, "Review Action", () -> showApproval(server, session, approval), null));
            }
            for (Allowance allowance : allowances) {
                String participant = session.participants().stream().filter(value -> value.id().equals(allowance.participantId()))
                        .map(ServerCollaborationSettingsController::name).findFirst().orElse("Participant");
                rows.add(entry("allowance-" + allowance.id(), participant + " · " + actionName(allowance.action()), scope(allowance.scope()),
                        null, !busy, "Revoke Allowance", () -> {
                            if (currentSession(session) && runtime.snapshot().allowances().contains(allowance)) {
                                run("Revoke Allowance", () -> runtime.revokeAllowance(allowance.id()));
                            }
                        }, null));
            }
        }
        List<PopupRow> previous = List.copyOf(setting.getRows());
        residents.entrySet().removeIf(entry -> {
            if (rows.contains(entry.getValue().row())) return false;
            portraits.remove(entry.getValue().widget());
            if (entry.getKey().equals("sharing")) sharing = null;
            entry.getValue().row().getWidgets().forEach(WidgetCleanup::cleanup);
            return true;
        });
        if (!previous.equals(rows)) {
            setting.setRows(rows);
            changed.run();
            refreshTab();
        }
    }

    private PopupRow entry(String id, String title, String description) {
        return entry(id, title, description, null, false, "", null, null);
    }

    private PopupRow sharing(Server server, boolean active) {
        Sharing selected = server == null || !server.enabled() ? Sharing.OFF : server.policy().alwaysOn() ? Sharing.ALWAYS : Sharing.OPEN;
        PopupRow row = entry("sharing", "Sharing", selected == Sharing.ALWAYS
                ? "Keep Sharing When Remotely Is Closed. The Host Must Stay Online"
                : "Choose When People With Server Access Can Join");
        if (sharing == null) {
            sharing = new DropDownWidget.Builder<>(Sharing.OPTIONS).displayFunction(value -> value.label).selectedItem(selected).size(200, 20).build();
            residents.get("sharing").widget().addMountedWidget(sharing);
        }
        if (sharing.getSelectedItem() != selected) sharing.setItems(Sharing.OPTIONS, selected);
        sharing.setActive(active);
        sharing.setOnSelectionChanged(value -> {
            if (value != null && value != selected && active) updateSharing(server, value);
        });
        return row;
    }

    private PopupRow person(String id, Participant participant, String description, boolean active, String label, Runnable action) {
        PopupRow row = entry(id, name(participant), description, null, active, label, action, null);
        avatar(residents.get(id).widget(), participant);
        return row;
    }

    private void avatar(MountableButtonWidget widget, Participant participant) {
        ReStudioCommunityProvider provider = ReStudioCommunityProviders.current();
        Portrait portrait = new Portrait(provider, provider.userId(), participant.userId(), participant.avatarUrl());
        if (portrait.equals(portraits.get(widget))) return;
        portraits.put(widget, portrait);
        widget.setIcon(Identifier.icon("steve.png"));
        provider.loadAvatarId(participant.userId(), participant.avatarUrl()).whenComplete((icon, error) -> ScreenManager.getInstance().execute(() -> {
            if (!closed && ReStudioCommunityProviders.current() == provider && portrait.account().equals(provider.userId())
                    && portrait.equals(portraits.get(widget)) && icon != null) widget.setGeneratedIcon(icon);
        }));
    }

    private PopupRow entry(String id, String title, String description, Boolean value, boolean active, String label,
                           Runnable action, Consumer<Boolean> onToggle) {
        ResidentRow resident = residents.get(id);
        if (resident == null) {
            ToggleWidget toggle = value == null ? null : toggle(value);
            AnimatedButton button = label.isBlank() ? null : button(label, action);
            MountableButtonWidget.Builder builder = new MountableButtonWidget.Builder(title).description(description).hiddenText(description);
            if (toggle != null) builder.addWidget(toggle);
            if (button != null) builder.addWidget(button);
            MountableButtonWidget widget = builder.build();
            resident = new ResidentRow(row(id, widget), widget, toggle, button);
            residents.put(id, resident);
        }
        resident.widget().setName(title);
        resident.widget().setDescription(description);
        resident.widget().setHiddenText(description);
        if (resident.toggle() != null) {
            ToggleWidget toggle = resident.toggle();
            toggle.setValue(Boolean.TRUE.equals(value));
            toggle.setActive(active);
            toggle.setHint(title);
            toggle.onChange = () -> onToggle.accept(toggle.getValue());
        }
        if (resident.button() != null) {
            resident.button().setActive(active);
            resident.button().setAction(action);
        }
        return resident.row();
    }

    private void updatePolicy(Server server, Policy policy) {
        if (currentServer(server)) run("Update Sharing", () -> runtime.policy(server.id(), new PolicyRequest(server.revision(), policy)));
    }

    private Async<Session> approveSharing(ServerCollaborationSettingsProvider selected) {
        return selected.runtime().prepare().thenCompose(ignored -> {
            ServerCollaborationSettingsProvider prepared = selected.prepared() == null ? null : selected.prepared().get();
            ServerCollaborationSettingsProvider target = prepared == null ? selected : prepared;
            if (!target.active() || !selected.sourceId().equals(target.sourceId())) return Async.failed(new SecurityException("The Approved Sharing Source Changed"));
            Async<Session> starting = target.runtime().enableAlways(target.sourceId());
            return AsyncTools.withTimeout(starting, TaskSchedulers.current(), Duration.ofSeconds(30)).whenComplete((session, error) -> {
                if (error != null) starting.cancel();
            });
        });
    }

    private void updateSharing(Server server, Sharing sharing) {
        if (!currentServer(server)) return;
        ServerCollaborationOwner owner = runtime;
        run("Update Sharing", () -> {
            if (sharing == Sharing.OFF) return owner.enable(server.id(), false);
            long stamp = operation;
            Screen screen = popupOwner.get();
            Policy policy = new Policy(sharing == Sharing.ALWAYS, server.policy().autoAccept(), server.policy().reviewRequired());
            Async<Server> update = policy.equals(server.policy()) ? Async.completed(server) : owner.policy(server.id(), new PolicyRequest(server.revision(), policy));
            return update.thenCompose(updated -> {
                if (!currentOperation(owner, stamp, screen)) return Async.failed(new IllegalStateException("Sharing Controls Changed"));
                if (server.enabled()) return Async.completed(updated.session());
                return owner.enable(updated.id(), true);
            });
        });
    }

    private void updateReview(Server server, Session session, boolean required) {
        if (!currentServer(server) || session != null && !currentSession(session)) return;
        ServerCollaborationOwner owner = runtime;
        run("Update Review", () -> {
            long stamp = operation;
            Screen screen = popupOwner.get();
            Policy policy = new Policy(server.policy().alwaysOn(), server.policy().autoAccept(), required);
            Async<Server> update = policy.equals(server.policy()) ? Async.completed(server) : owner.policy(server.id(), new PolicyRequest(server.revision(), policy));
            return update.thenCompose(updated -> {
                if (!currentOperation(owner, stamp, screen)) return Async.failed(new IllegalStateException("Sharing Controls Changed"));
                if (session == null) return Async.completed(null);
                if (!currentSession(session)) return Async.failed(new IllegalStateException("Sharing Session Changed"));
                return owner.review(session.id(), "", required);
            });
        });
    }

    private boolean currentOperation(ServerCollaborationOwner owner, long stamp, Screen screen) {
        return !closed && busy && runtime == owner && operation == stamp && popupOwner.get() == screen && provider.active();
    }

    private void showJoin(Server server, Session session, Participant participant) {
        if (busy || !currentParticipant(session, participant) || popupOwner.get() == null) return;
        PopupWidget.Builder builder = form("Join Request", () -> currentParticipant(session, participant));
        long stamp = form;
        joinPrompt(builder, server, participant, review -> {
            if (!currentForm(stamp) || !currentParticipant(session, participant)) return;
            RespondRequest request = new RespondRequest(participant.revision(), "ACCEPT", participant.permissions(), participant.scopes(), review);
            closePopup();
            run("Accept Join", () -> runtime.accept(session.id(), participant.id(), request));
        }, () -> {
            if (!currentForm(stamp) || !currentParticipant(session, participant)) return;
            closePopup();
            run("Deny Join", () -> runtime.deny(session.id(), participant.id()));
        }, () -> currentForm(stamp) && currentParticipant(session, participant));
        show(builder);
    }

    private void showAccess(Server server, Session session, Participant participant) {
        if (busy || !currentParticipant(session, participant) || popupOwner.get() == null) return;
        PopupWidget.Builder builder = form("Session Access", () -> currentParticipant(session, participant));
        MountableButtonWidget identity = message(name(participant), server.name());
        avatar(identity, participant);
        builder.addRow("", identity);
        builder.addRow("", message("Effective Access", participant.userId().equals(session.ownerId()) ? "Full Owner Access"
                : participant.reviewRequired() ? "Granted Features And Paths Require Host Review" : "Granted Features Within The Paths Below"));
        accessDetails(builder, participant);
        if (!participant.userId().equals(session.ownerId())) {
            ToggleWidget review = toggle(participant.reviewRequired());
            review.setHint("Review Actions For This Person");
            review.onChange = () -> {
                if (!currentParticipant(session, participant)) return;
                boolean required = review.getValue();
                closePopup();
                run("Update Review", () -> runtime.review(session.id(), participant.id(), required));
            };
            builder.addRow("Review Actions For This Person", review);
        }
        if (runtime.canDisconnect()) builder.addTitleAction("Disconnect", () -> {
            if (!currentParticipant(session, participant)) return;
            closePopup();
            run("Disconnect", () -> runtime.disconnect(session.id(), participant.id()));
        }, PopupWidget.TitleActionRole.SECONDARY);
        show(builder);
    }

    public static void joinPrompt(PopupWidget.Builder builder, Server server, Participant participant, Consumer<Boolean> accept, Runnable deny, Supplier<Boolean> current) {
        ReStudioCommunityProvider provider = ReStudioCommunityProviders.current();
        String account = provider.userId();
        Supplier<Boolean> active = () -> current.get() && ReStudioCommunityProviders.current() == provider && account.equals(provider.userId());
        MountableButtonWidget identity = message(name(participant), participant.username().isBlank() ? participant.userId() : "@" + participant.username());
        identity.setIcon(Identifier.icon("steve.png"));
        builder.addRow("", identity);
        provider.loadAvatarId(participant.userId(), participant.avatarUrl()).whenComplete((icon, error) -> ScreenManager.getInstance().execute(() -> {
            if (active.get() && icon != null) identity.setGeneratedIcon(icon);
        }));
        builder.addRow("", message("Server", server.name()));
        MountableButtonWidget preset = message("Permission Preset", "Loading Preset");
        builder.addRow("", preset);
        ScreenManager.getInstance().execute(() -> {
            if (!active.get()) return;
            CollaborationClient client = new CollaborationClient(provider);
            long deadline = System.currentTimeMillis() + 15_000;
            Async.withTimeout(client.access("SERVER", server.id()).thenCompose(access ->
                    joinSources(client, server.id(), participant.userId(), 0, deadline, active).thenApply(sources -> presetNames(access, sources))),
                    TaskSchedulers.current(), Duration.ofSeconds(15)).whenComplete((label, error) -> ScreenManager.getInstance().execute(() -> {
                if (active.get()) preset.setDescription(error == null ? label : "Preset Unavailable");
            }));
        });
        accessDetails(builder, participant);
        ToggleWidget review = toggle(server.policy().reviewRequired() || participant.reviewRequired());
        builder.addRow("Review Actions For This Person", review);
        builder.addRow("", message("Host Approval", "Review Adds Approval To Granted Features And Paths. It Does Not Grant Extra Access"));
        builder.addTitleAction("Accept", () -> accept.accept(review.getValue()), PopupWidget.TitleActionRole.PRIMARY);
        builder.addTitleAction("Deny", deny, PopupWidget.TitleActionRole.SECONDARY);
    }

    private static Async<List<Source>> joinSources(CollaborationClient client, String serverId, String userId, int page, long deadline, Supplier<Boolean> current) {
        if (!current.get() || System.currentTimeMillis() >= deadline) return Async.failed(new IllegalStateException("Preset Lookup Ended"));
        return client.peopleWithAccess("SERVER", serverId, page).thenCompose(people -> {
            for (var person : people.people()) if (person.user().id().equals(userId)) return Async.completed(person.sources());
            return page + 1 < people.totalPages() ? joinSources(client, serverId, userId, page + 1, deadline, current) : Async.completed(List.of());
        });
    }

    private static String presetNames(Access access, List<Source> sources) {
        List<String> names = sources.stream().map(source -> {
            Grant grant = access.grants().stream().filter(value -> value.id().equals(source.grantId())).findFirst().orElse(null);
            if (grant == null) return "CUSTOM".equals(source.role()) ? "Custom Permissions" : PermissionEditor.roleName(source.role());
            return !grant.presetName().isBlank() ? grant.presetName()
                    : "CUSTOM".equals(grant.role()) ? "Custom Permissions" : PermissionEditor.roleName(grant.role());
        }).distinct().toList();
        return names.isEmpty() ? "No Preset Assigned" : String.join(" · ", names);
    }

    private void showApproval(Server server, Session session, Approval approval) {
        if (busy || !currentApproval(session, approval) || popupOwner.get() == null) return;
        PopupWidget.Builder builder = form("Action Request", () -> currentApproval(session, approval));
        builder.addRow("", message(approval.displayName(), "Server: " + server.name()));
        builder.addRow("", message(actionName(approval.action()), approval.action()));
        actionPermissions(builder, approval.action());
        details(builder, "Path", approval.path());
        if (!approval.destination().isBlank()) details(builder, "Destination", approval.destination());
        builder.addRow("", message("Request", approval.requestId()));
        details(builder, "Arguments", approval.arguments().toString());
        TextInputWidget root = new TextInputWidget.Builder().text(approval.path()).placeholder("Allowed Path").size(250, 20).build();
        root.setMaxLength(4096);
        ToggleWidget recursive = toggle(false);
        builder.addRow("", message("Session Allowance", "Approve For Session Skips Review For This Action And Path. Permissions Still Apply"));
        builder.addRow("Allowed Path", root);
        builder.addRow("Include Subfolders", recursive);
        long stamp = form;
        builder.addRow("", button("Approve Once", () -> decide(session, approval, stamp, ApprovalDecision.ONCE, null)));
        builder.addRow("", button("Approve For Session", () -> {
            if (!currentForm(stamp)) return;
            try {
                Scope scope = new Scope(CollaborationWire.normalizePath(root.getText()), recursive.getValue(), List.of(approval.action()));
                if (!CollaborationWire.contains(scope, approval.action(), approval.path())
                        || !approval.destination().isBlank() && !CollaborationWire.contains(scope, approval.action(), approval.destination())) {
                    throw new IllegalArgumentException("The Allowance Must Include Every Requested Path");
                }
                decide(session, approval, stamp, ApprovalDecision.ALWAYS, scope);
            } catch (RuntimeException error) {
                failure("Approve For Session", error);
            }
        }));
        builder.addRow("", button("Deny", () -> decide(session, approval, stamp, ApprovalDecision.DENY, null)));
        show(builder);
    }

    private static void accessDetails(PopupWidget.Builder builder, Participant participant) {
        MountableButtonWidget permissions = message("Granted Features", PermissionEditor.summary(participant.permissions()) + " · Click To Expand");
        permissions.setOnClick(() -> {
            if (permissions.hasEmbeddedBody()) permissions.setEmbeddedBody(null, !permissions.isEmbeddedBodyVisible());
            else {
                List<AnimatedWidget> details = new ArrayList<>();
                participant.permissions().stream().distinct().sorted().forEach(key ->
                        details.add(message(PermissionEditor.brief(key), PermissionEditor.capability(key) + " · " + key)));
                permissions.setEmbeddedBody(details, true);
            }
        });
        builder.addRow("", permissions);
        builder.addRow("", message("Path Scopes", "A Feature Needs Both Its Permission And A Matching Path And Action"));
        if (participant.scopes().isEmpty()) builder.addRow("", message("No Paths Granted", "This Session Cannot Use Scoped Actions"));
        for (Scope scope : participant.scopes()) {
            MountableButtonWidget row = message(scope(scope), scope.actions().size() + " Allowed Actions · Click To Expand");
            row.setHint(scope(scope));
            row.setOnClick(() -> {
                if (row.hasEmbeddedBody()) row.setEmbeddedBody(null, !row.isEmbeddedBodyVisible());
                else {
                    List<AnimatedWidget> actions = new ArrayList<>();
                    scope.actions().forEach(action -> actions.add(scopeAction(action, participant.permissions())));
                    row.setEmbeddedBody(actions, true);
                }
            });
            builder.addRow("", row);
        }
    }

    private static MountableButtonWidget scopeAction(String action, List<String> effective) {
        List<String> required = CollaborationAccess.permissions(action);
        String state = required.isEmpty() ? "Scope Entry" : CollaborationAccess.permits(effective, required) ? "Permission Granted" : "Permission Missing";
        MountableButtonWidget row = message(actionName(action), state + " · " + action);
        row.setHint(required.isEmpty() ? "Uses Granted Features Within This Scope" : "Requires " + String.join(", ", required));
        return row;
    }

    private static void actionPermissions(PopupWidget.Builder builder, String action) {
        try {
            List<String> required = CollaborationAccess.permissions(action);
            builder.addRow("", message("Required Permissions", required.isEmpty() ? "Session And Scope Authorization" : String.join(", ", required)));
        } catch (IllegalArgumentException error) {
            builder.addRow("", message("Required Permissions", "Checked By The Host"));
        }
    }

    private static String actionName(String action) {
        return switch (action) {
            case "file.list" -> "Browse Files";
            case "file.read" -> "Read File Contents";
            case "file.write" -> "Save File Changes";
            case "file.create" -> "Create Files And Folders";
            case "file.delete" -> "Delete Files And Folders";
            case "file.move" -> "Move Or Rename Files";
            case "settings.read" -> "View Server Settings";
            case "settings.save" -> "Change Server Settings";
            case "settings.catalog" -> "View Version Choices";
            case "settings.java.refresh" -> "Refresh Java Choices";
            case "controller.operation" -> "Use Granted Server Controls";
            case "terminal.view" -> "Read Console";
            case "terminal.sendCommand" -> "Send Console Commands";
            default -> PermissionEditor.title(action.replace('.', ' '));
        };
    }

    private void details(PopupWidget.Builder builder, String title, String value) {
        builder.addRow("", message(title, ""));
        int width = Math.min(620, Math.max(280, popupOwner.get().width - 30)) - 30;
        for (int start = 0; start < value.length();) {
            int end = start;
            while (end < value.length()) {
                int next = end + Character.charCount(value.codePointAt(end));
                if (end > start && TextRenderer.tr.getWidth(value.substring(start, next)) > width) break;
                end = next;
            }
            builder.addRow("", message(value.substring(start, end), ""));
            start = end;
        }
    }

    private void decide(Session session, Approval approval, long stamp, ApprovalDecision decision, Scope scope) {
        if (!currentForm(stamp) || !currentApproval(session, approval)) return;
        run("Review Request", () -> runtime.approve(approval.id(), decision, scope).thenApply(ignored -> { ScreenManager.getInstance().execute(this::closePopup); return null; }));
    }

    private PopupWidget.Builder form(String title, Supplier<Boolean> current) {
        closePopup();
        popupCurrent = current;
        formOwner = popupOwner.get();
        popup = new PopupWidget.Builder(title).build();
        popup.setVisible(false);
        return new PopupWidget.Builder(popup).width(Math.min(620, Math.max(280, popupOwner.get().width - 30)))
                .setMinSize(280, 0).setAntiOutOfBound(true).setResizable(false).virtualizeRows(true)
                .padding(5).rowGap(4).onClose(this::closePopup);
    }

    private void show(PopupWidget.Builder builder) {
        popup = builder.build();
        popup.setOwnerScreen(popupOwner.get());
        popup.setAnimateLayout(false);
        popup.fitContentHeight(Math.max(120, ScreenManager.getInstance().getDesktopWorkArea().height() - 20));
        popup.centerOnOwner();
        popup.show();
    }

    private boolean currentForm(long stamp) {
        return !closed && !busy && form == stamp && popup != null && popup.isVisible() && popupOwner.get() == formOwner
                && popupCurrent != null && popupCurrent.get();
    }

    private void closePopup() {
        form++;
        popupCurrent = null;
        formOwner = null;
        PopupWidget old = popup;
        popup = null;
        if (old != null) {
            clearRows(old.getRows());
            old.hide();
        }
    }

    private boolean currentServer(Server server) {
        if (closed || runtime == null || server == null) return false;
        Binding binding = binding(runtime.snapshot());
        return binding != null && binding.bound() && !binding.busy() && binding.server() != null
                && server.id().equals(binding.server().id()) && server.revision().equals(binding.server().revision())
                && server.ownerId().equals(binding.server().ownerId());
    }

    private boolean currentSession(Session session) {
        if (closed || runtime == null || session == null) return false;
        Snapshot current = runtime.snapshot();
        Binding binding = binding(current);
        if (binding == null || !binding.bound() || binding.server() == null || !binding.server().id().equals(session.serverId())) return false;
        return current.sessions().stream().anyMatch(value -> value.id().equals(session.id()) && "ACTIVE".equals(value.state())
                && value.serverId().equals(session.serverId()) && value.ownerId().equals(session.ownerId())
                && value.generation().equals(session.generation()));
    }

    private boolean currentParticipant(Session session, Participant participant) {
        if (!currentSession(session)) return false;
        return runtime.snapshot().sessions().stream().filter(value -> value.id().equals(session.id()))
                .flatMap(value -> value.participants().stream()).anyMatch(participant::equals);
    }

    private boolean currentApproval(Session session, Approval approval) {
        return currentSession(session) && runtime.snapshot().approvals().stream()
                .anyMatch(value -> value.id().equals(approval.id()) && value.identity().equals(approval.identity()));
    }

    private void run(String title, Supplier<? extends Async<?>> action) {
        run(title, action, false);
    }

    private void run(String title, Supplier<? extends Async<?>> action, boolean approval) {
        if (closed || busy) return;
        busy = true;
        long stamp = ++operation;
        ServerCollaborationSettingsProvider selected = provider;
        ServerCollaborationOwner original = runtime;
        Screen owner = popupOwner.get();
        refresh();
        try {
            Async<?> pending = action.get();
            if (!approval) pending = AsyncTools.withTimeout(pending, TaskSchedulers.current(), Duration.ofSeconds(30));
            pending.whenComplete((ignored, error) ->
                    ScreenManager.getInstance().execute(() -> {
                        if (closed || operation != stamp || provider != selected || runtime != original || popupOwner.get() != owner || !selected.active()) return;
                        busy = false;
                        if (approval && selected.prepared() != null) adopt(selected.prepared().get());
                        if (error != null) failure(title, error);
                        snapshot = runtime.snapshot();
                        sourceBinding = binding(snapshot);
                        refresh();
                    }));
        } catch (RuntimeException error) {
            busy = false;
            failure(title, error);
            refresh();
        }
    }

    private void failure(String title, Throwable error) {
        new Notification.Builder().message(title + " Failed").description("The Collaboration Request Could Not Finish. Refresh And Try Again")
                .type(Notification.Type.ERROR).cause(error).key("collaboration.request.failed").build();
    }

    private void refreshTab() {
        if (popupOwner.get() instanceof SettingsScreen owner) owner.refreshTab("ReCollab");
    }

    private AnimatedButton button(String label, Runnable action) {
        return new AnimatedButton.Builder().label(label).fitContent().active(!busy).onClick(action).build();
    }

    private static ToggleWidget toggle(boolean value) {
        return new ToggleWidget.Builder().toggled(value).size(36, 18).build();
    }

    private static MountableButtonWidget message(String title, String description) {
        return new MountableButtonWidget.Builder(title).description(description).hiddenText(description).build();
    }

    private PopupRow row(String id, MountableButtonWidget widget) {
        return new PopupRow.Builder("", widget).id(id).build();
    }

    private static String name(Participant participant) {
        return !participant.displayName().isBlank() ? participant.displayName()
                : !participant.username().isBlank() ? participant.username() : participant.userId();
    }

    private static String scope(Scope scope) {
        return scope.root() + (scope.recursive() ? " · Includes Subfolders" : " · This Path Only");
    }

    private void clearRows(List<PopupRow> rows) {
        rows.forEach(row -> row.getWidgets().forEach(widget -> {
            if (widget instanceof MountableButtonWidget entry) portraits.remove(entry);
            WidgetCleanup.cleanup(widget);
        }));
    }

    private enum Sharing {
        OFF("Off"), OPEN("While Remotely Is Open"), ALWAYS("Always");

        private static final List<Sharing> OPTIONS = List.of(values());
        private final String label;

        Sharing(String label) { this.label = label; }
    }

    private record Portrait(ReStudioCommunityProvider provider, String account, String userId, String avatarUrl) {
    }

    private record ResidentRow(PopupRow row, MountableButtonWidget widget, ToggleWidget toggle, AnimatedButton button) {
    }

    private record ServerView(String id, String ownerId, String revision, String name, boolean enabled, Policy policy, boolean hostingAllowed, boolean bound, boolean busy, String error) {
    }

    private record SessionView(String id, String generation, List<Participant> participants, Map<String, Connection> connections) {
    }

    private record View(ServerView server, SessionView session, List<Approval> approvals, List<Allowance> allowances,
                        String error, boolean busy, boolean reviewRequired, boolean preparation) {
    }

    public void cleanup() {
        synchronized (this) {
            if (closed) return;
            closed = true;
            operation++;
            projection++;
            queued = null;
            sourceBinding = null;
        }
        if (runtime != null) runtime.removeListener(listener);
        closePopup();
        clearRows(setting.getRows());
        residents.clear();
        portraits.clear();
        sharing = null;
        setting.setRows(List.of());
    }
}
