package redxax.oxy.remotely.live;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.ui.server.ServerScreenHost;
import restudio.rebase.restudio.community.ReStudioInbox;
import restudio.rebase.restudio.live.LiveSession;
import restudio.rebase.restudio.live.ReactorSessions;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.util.Notification;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public final class ReactorNotices implements AutoCloseable {
    private final RemotelyClient client;
    private final ServerScreenHost host;
    private final Runnable authChanged = this::queueBind;
    private final List<AutoCloseable> subscriptions = new ArrayList<>();
    private final Set<String> delivered = new LinkedHashSet<>();
    private LiveSession session;
    private String authority = "";
    private long generation;
    private boolean closed;
    private boolean bindQueued;
    private boolean inboxQueued;

    public ReactorNotices(RemotelyClient client) {
        this.client = client;
        host = client.getHost().serverScreenHost(client);
        host.addAuthStateListener(authChanged);
        bind();
    }

    private void queueBind() {
        if (closed || bindQueued) return;
        bindQueued = true;
        ScreenManager.getInstance().execute(() -> {
            bindQueued = false;
            bind();
        });
    }

    private void bind() {
        if (closed) return;
        LiveSession next = null;
        if (host.accountIdentity().authenticated() && client.getApiClient() != null) {
            try {
                ReactorSessions sessions = client.getApiClient().reactorSessions();
                if (sessions != null) next = sessions.account();
            } catch (IllegalStateException ignored) { }
        }
        if (next == session) return;
        detach();
        session = next;
        if (next == null) return;
        authority = host.authenticationSession();
        long stamp = generation;
        for (String channel : List.of("servers", "pools", "notifications")) {
            subscriptions.add(next.subscribe(channel, message -> ScreenManager.getInstance().execute(() -> receive(stamp, message))));
        }
        next.start();
    }

    private void receive(long stamp, LiveSession.Message message) {
        if (closed || generation != stamp || !host.accountIdentity().authenticated() || !authority.equals(host.authenticationSession())) return;
        if ("notifications".equals(message.channel())) {
            refreshInbox();
            return;
        }
        if (!"servers".equals(message.channel()) || !"event".equals(message.op())) return;
        JsonObject payload = message.payload();
        String revision = value(payload, "revision");
        if (revision.isBlank()) return;
        String identity = message.channel() + ":" + revision;
        if (!delivered.add(identity)) return;
        if (delivered.size() > 512) delivered.remove(delivered.iterator().next());
        String type = value(payload, "type").toLowerCase(Locale.ROOT).replace('_', '.').replace('-', '.');
        String title = switch (type) {
            case "server.created", "created" -> "Server Created";
            case "server.deleted", "deleted" -> "Server Deleted";
            case "activation.pending", "draft.activating", "activation.admitted" -> "Activation Pending";
            case "activation.completed", "activation.settled", "draft.active" -> "Server Ready";
            case "activation.failed", "draft.failed" -> "Activation Failed";
            default -> "";
        };
        if (!title.isBlank()) new Notification(title, noticeDetail(type), Notification.Type.INFO);
    }

    private String noticeDetail(String type) {
        if (type.contains("pending") || type.contains("activating") || type.contains("admitted")) return "Your Reactor Is Waiting For Activation";
        if (type.contains("failed")) return "Open Resources To Check The Activation Status";
        return "Your Reactor List Has Updated";
    }

    private void refreshInbox() {
        if (inboxQueued) return;
        inboxQueued = true;
        ScreenManager.getInstance().execute(() -> {
            inboxQueued = false;
            if (!closed && host.accountIdentity().authenticated()) ReStudioInbox.current().invalidate();
        });
    }

    private static String value(JsonObject payload, String key) {
        JsonElement value = payload.get(key);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString() ? value.getAsString() : "";
    }

    private void detach() {
        generation++;
        List<AutoCloseable> previous = new ArrayList<>(subscriptions);
        subscriptions.clear();
        session = null;
        authority = "";
        delivered.clear();
        for (AutoCloseable subscription : previous) {
            try { subscription.close(); }
            catch (Exception ignored) { }
        }
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        host.removeAuthStateListener(authChanged);
        detach();
    }
}
