package redxax.oxy.remotely.collaboration;

import com.google.gson.JsonObject;
import restudio.rebase.backend.ServerExecutionRequests.Appearance;
import restudio.rebase.collaboration.CollaborationControllerCodecs;
import restudio.rebase.controller.ControllerCodec;
import restudio.rescreen.platform.KeyValueStore;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.util.JsonTreeParser;
import restudio.resync.contract.canonical.CanonicalDigests;
import restudio.rebase.collaboration.CollaborationWire;
import restudio.rebase.collaboration.CollaborationGuestAccess;
import restudio.rebase.collaboration.CollaborationGuestSessions;

import restudio.rebase.collaboration.ServerCollaborationModels.Authorization;
import restudio.rebase.collaboration.ServerCollaborationModels.Server;
import restudio.rebase.backend.CapabilityDescriptor;

import redxax.oxy.remotely.ui.server.ServerScreenHost.ServerState;
import redxax.oxy.remotely.ui.server.ServerIconProvider;
import restudio.rescreen.platform.Async;
import restudio.rebase.restudio.api.models.ServerModels.ClientServerView;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;

public final class CollaborationGuests implements CollaborationGuestSessions, AutoCloseable {
    private final Runnable appearanceChanged;
    private final Map<String, CollaborationGuestTarget> sessions = new LinkedHashMap<>();
    private final Map<String, ClientServerView> views = new LinkedHashMap<>();
    private final Map<String, Identity> identities = new LinkedHashMap<>();
    private static final ControllerCodec<Appearance> APPEARANCE = CollaborationControllerCodecs.create().require(Appearance.class);
    private final Map<String, Appearance> appearances = new LinkedHashMap<>();
    private final Map<String, Appearance> publishedAppearances = new LinkedHashMap<>();
    private final Map<String, AppearanceLoad> appearanceLoads = new LinkedHashMap<>();
    private record AppearanceLoad(String revision, long retryAt) { }
    private KeyValueStore store;
    private String subject = "";
    private record Identity(String owner, String source, String kind) {
        private static Identity of(Server server) { return new Identity(server.ownerId(), server.sourceId(), server.kind()); }
    }

    public CollaborationGuests(Runnable appearanceChanged) {
        this.appearanceChanged = Objects.requireNonNull(appearanceChanged);
    }

    public void discover(String account, List<Server> servers) {
        List<CollaborationGuestTarget> retired = new ArrayList<>();
        synchronized (sessions) {
            selectAccount(account, retired);
            for (String id : List.copyOf(views.keySet())) {
                if (servers.stream().noneMatch(server -> server.id().equals(id))) {
                    ServerIconProvider.releaseSharedIcon(views.remove(id));
                    identities.remove(id);
                    appearances.remove(id);
                    publishedAppearances.remove(id);
                    appearanceLoads.remove(id);
                    forget(id);
                    sessions.values().removeIf(target -> {
                        if (!target.id().equals(id)) return false;
                        retired.add(target);
                        return true;
                    });
                }
            }
            for (Server server : servers) {
                Identity identity = Identity.of(server);
                Identity previous = identities.put(server.id(), identity);
                if (previous != null && !identity.equals(previous)) {
                    ClientServerView old = views.remove(server.id());
                    if (old != null) ServerIconProvider.releaseSharedIcon(old);
                    appearances.remove(server.id());
                    publishedAppearances.remove(server.id());
                    appearanceLoads.remove(server.id());
                    forget(server.id());
                    sessions.values().removeIf(target -> {
                        if (!target.id().equals(server.id())) return false;
                        retired.add(target);
                        return true;
                    });
                }
                ClientServerView view = views.get(server.id());
                if (view == null) {
                    view = new ClientServerView();
                    view.identifier = server.id();
                    view.uuid = server.id();
                    view.backendType = "COLLABORATION";
                    view.nodeName = "ReCollab";
                    view.environment = new LinkedHashMap<>(Map.of("backend", "COLLABORATION"));
                    views.put(server.id(), view);
                    Appearance appearance = read(server);
                    if (appearance != null) {
                        appearances.put(server.id(), appearance);
                        apply(view, appearance);
                    }
                }
                view.name = server.name();
                if (connected(server.id())) continue;
                Appearance published = server.appearance();
                Appearance retained = publishedAppearances.get(server.id());
                if (published != null && retained != null && published.revision().equals(retained.revision())) published = retained;
                Appearance previousAppearance = appearances.get(server.id());
                if (published != null && (previousAppearance == null || !published.revision().equals(previousAppearance.revision()))) {
                    appearanceLoads.remove(server.id());
                    appearances.put(server.id(), published);
                    apply(view, published);
                }
            }
        }
        retired.forEach(CollaborationGuestTarget::close);
    }

    public void loadAppearances(String account, List<Server> servers, Predicate<Server> hostedLocally,
                                Function<Server, Async<Appearance>> load) {
        synchronized (sessions) {
            if (!subject.equals(account)) return;
            for (Server server : servers) {
                Appearance published = server.appearance();
                if (published == null || connected(server.id())) continue;
                Appearance retained = publishedAppearances.get(server.id());
                if (retained != null && retained.revision().equals(published.revision())) continue;
                AppearanceLoad previous = appearanceLoads.get(server.id());
                if (previous != null && previous.revision().equals(published.revision()) && previous.retryAt() > System.currentTimeMillis()) continue;
                ClientServerView view = views.get(server.id());
                if (view == null) continue;
                if (server.ownerId().equals(account) && hostedLocally.test(server)) continue;
                AppearanceLoad request = new AppearanceLoad(published.revision(), Long.MAX_VALUE);
                appearanceLoads.put(server.id(), request);
                load.apply(server).whenComplete((appearance, failure) -> ScreenManager.getInstance().execute(() -> {
                    synchronized (sessions) {
                        if (!subject.equals(account) || views.get(server.id()) != view || appearanceLoads.get(server.id()) != request
                                || !Identity.of(server).equals(identities.get(server.id()))) return;
                        if (failure != null || appearance == null || !published.revision().equals(appearance.revision())) {
                            appearanceLoads.put(server.id(), new AppearanceLoad(published.revision(), System.currentTimeMillis() + 30000));
                            return;
                        }
                        appearances.put(server.id(), appearance);
                        publishedAppearances.put(server.id(), appearance);
                        if (!connected(server.id())) apply(view, appearance);
                    }
                    appearanceChanged.run();
                }));
            }
        }
    }

    private boolean connected(String serverId) {
        return sessions.values().stream().anyMatch(target -> target.id().equals(serverId) && target.active());
    }

    private void selectAccount(String account, List<CollaborationGuestTarget> retired) {
        String selected = Objects.requireNonNullElse(account, "");
        if (subject.equals(selected)) return;
        retired.addAll(sessions.values());
        sessions.clear();
        views.values().forEach(ServerIconProvider::releaseSharedIcon);
        views.clear();
        identities.clear();
        appearances.clear();
        publishedAppearances.clear();
        appearanceLoads.clear();
        subject = selected;
        try { store = subject.isBlank() ? null : ScreenManager.getInstance().getHostActionHandler().persistentStore("collaboration.appearance." + subject); }
        catch (RuntimeException failure) { store = null; }
    }

    private static String key(String id) { return CanonicalDigests.hex(CanonicalDigests.sha256(id.getBytes(StandardCharsets.UTF_8))); }

    private void forget(String id) {
        if (store != null) try { store.remove(key(id)); } catch (RuntimeException ignored) { }
    }

    private Appearance read(Server server) {
        if (store == null) return null;
        try {
            String text = store.read(key(server.id()));
            if (text == null || text.length() > 400000) return null;
            JsonObject value = JsonTreeParser.parse(text).getAsJsonObject();
            if (!server.id().equals(value.get("server").getAsString()) || !server.ownerId().equals(value.get("owner").getAsString())
                    || !server.sourceId().equals(value.get("source").getAsString()) || !server.kind().equals(value.get("kind").getAsString())) return null;
            return APPEARANCE.decode(value.get("appearance"));
        } catch (RuntimeException failure) { return null; }
    }

    private void remember(String account, Server server, CollaborationGuestTarget target, Appearance value) {
        synchronized (sessions) {
            if (!subject.equals(account) || views.get(server.id()) != target.view() || !Identity.of(server).equals(identities.get(server.id()))) return;
            if (value.equals(appearances.put(server.id(), value))) return;
            if (store != null) {
                JsonObject record = new JsonObject();
                record.addProperty("server", server.id());
                record.addProperty("owner", server.ownerId());
                record.addProperty("source", server.sourceId());
                record.addProperty("kind", server.kind());
                record.add("appearance", APPEARANCE.encode(value));
                try { store.write(key(server.id()), JsonTreeParser.write(record)); } catch (RuntimeException ignored) { }
            }
        }
        appearanceChanged.run();
    }

    private static void apply(ClientServerView view, Appearance value) {
        view.software = value.software();
        view.loader = value.loader().isBlank() || "NONE".equalsIgnoreCase(value.loader()) ? value.software() : value.loader();
        view.version = value.version();
        view.environment.put("collaboration.icon", value.icon());
    }

    public List<ClientServerView> views() { synchronized (sessions) { return List.copyOf(views.values()); } }

    public CollaborationGuestTarget admit(String accountId, Server server, Authorization authorization,
                                          Map<String, CapabilityDescriptor> hostActions, CollaborationGuestAccess access,
                                          int maxMessageBytes, BooleanSupplier active) {
        Objects.requireNonNull(authorization);
        CollaborationGuestTarget previous;
        List<CollaborationGuestTarget> retired = new ArrayList<>();
        synchronized (sessions) {
            selectAccount(access.participant().userId(), retired);
            previous = sessions.get(authorization.sessionId());
        }
        retired.forEach(CollaborationGuestTarget::close);
        if (previous != null && previous.matches(accountId, server, authorization)) {
            previous.refresh(server, hostActions);
            return previous;
        }
        CollaborationGuestTarget target = new CollaborationGuestTarget(accountId, server, authorization, hostActions, access, maxMessageBytes, active);
        boolean changed;
        synchronized (sessions) {
            changed = sessions.get(authorization.sessionId()) != previous;
            if (!changed) {
                sessions.put(authorization.sessionId(), target);
                views.put(server.id(), target.view());
                appearanceLoads.remove(server.id());
                Identity identity = Identity.of(server);
                Identity previousIdentity = identities.put(server.id(), identity);
                if (previousIdentity != null && !previousIdentity.equals(identity)) {
                    appearances.remove(server.id());
                    publishedAppearances.remove(server.id());
                    forget(server.id());
                }
                Appearance appearance = appearances.get(server.id());
                if (appearance == null) appearance = server.appearance();
                if (appearance == null) appearance = read(server);
                if (appearance != null) {
                    appearances.put(server.id(), appearance);
                    target.restoreAppearance(appearance);
                }
                String expected = subject;
                target.observeAppearance(value -> remember(expected, server, target, value));
            }
        }
        if (changed) {
            target.close();
            throw new IllegalStateException("Collaboration Session Changed. Try Again");
        }
        if (previous != null) previous.close();
        target.refreshMetadata();
        return target;
    }

    public CollaborationGuestTarget get(String sessionId) {
        CollaborationGuestTarget target = retained(sessionId);
        return target != null && target.active() ? target : null;
    }

    CollaborationGuestTarget retained(String sessionId) {
        synchronized (sessions) { return sessions.get(sessionId); }
    }

    @Override public boolean needsState(String sessionId) {
        CollaborationGuestTarget target = get(sessionId);
        return target != null && target.state() == ServerState.UNKNOWN;
    }

    @Override public Async<Void> refreshState(String sessionId) {
        CollaborationGuestTarget target = get(sessionId);
        if (target == null || !target.capabilities().action("server.state").available()) return Async.completed(null);
        return target.capabilities().status(target.view()).thenApply(ignored -> null);
    }

    public List<CollaborationGuestTarget> targets() {
        List<CollaborationGuestTarget> snapshot;
        synchronized (sessions) { snapshot = List.copyOf(sessions.values()); }
        return snapshot.stream().filter(CollaborationGuestTarget::active).toList();
    }

    public void event(CollaborationWire.Message message) {
        CollaborationGuestTarget target = get(message.sessionId());
        if (target != null) target.event(message);
    }

    public void remove(String sessionId) {
        CollaborationGuestTarget target;
        synchronized (sessions) { target = sessions.remove(sessionId); }
        if (target != null) {
            target.close();
            synchronized (sessions) {
                if (views.get(target.id()) == target.view()) {
                    Map<String, String> environment = new LinkedHashMap<>(target.view().environment);
                    environment.remove("collaboration.session");
                    environment.put("state", "UNKNOWN");
                    environment.put("currentState", "UNKNOWN");
                    target.view().environment = environment;
                }
            }
        }
    }

    public void clear() {
        List<CollaborationGuestTarget> previous;
        synchronized (sessions) { previous = List.copyOf(sessions.values()); sessions.clear(); views.values().forEach(ServerIconProvider::releaseSharedIcon); views.clear(); identities.clear(); appearances.clear(); publishedAppearances.clear(); appearanceLoads.clear(); store = null; subject = ""; }
        previous.forEach(CollaborationGuestTarget::close);
    }

    @Override public void close() { clear(); }
}
