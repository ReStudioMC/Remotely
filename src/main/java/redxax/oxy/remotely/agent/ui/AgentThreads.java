package redxax.oxy.remotely.agent.ui;

import redxax.oxy.remotely.agent.resync.ReSyncAgentScope;
import restudio.rebase.agent.AgentProfile;
import restudio.rebase.agent.AgentClient;
import restudio.rebase.agent.AgentThread;
import restudio.rebase.agent.AgentThreadStore;
import restudio.rebase.agent.AgentUpdate;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.PopupWidget.PopupRow;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.util.Notification;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

final class AgentThreads implements AutoCloseable {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("MMM d, HH:mm").withZone(ZoneId.systemDefault());
    private final Supplier<AgentClient> source;
    private final BooleanSupplier active;
    private final Runnable selected;
    private final Supplier<String> server;
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private final List<PopupRow> empty;
    private final MountableButtonWidget placeholder;
    private AgentClient service;
    private AgentThreadStore.Owner identity;
    private List<PopupRow> rows;
    private long revision;
    private long listing;
    private boolean deleteLocked;
    private int deleteLeft;
    private int deleteTop;
    private int deleteRight;
    private int deleteBottom;
    private boolean closed;

    AgentThreads(Supplier<AgentClient> source, Supplier<String> server, BooleanSupplier active, Runnable selected) {
        this.server = server;
        this.active = active;
        this.source = Objects.requireNonNull(source, "source");
        this.selected = Objects.requireNonNull(selected, "selected");
        placeholder = new MountableButtonWidget.Builder("No Conversations Yet").description("Send A Message To Start").build();
        placeholder.setEnableHoverColors(false);
        placeholder.setCursorHoverReactive(false);
        empty = List.of(new PopupRow.Builder("", placeholder).id("no-conversations").build());
        rows = empty;
    }

    List<PopupRow> rows() { return rows; }
    long revision() { return revision; }

    static boolean hasRun(AgentThread thread) {
        if (thread == null) return false;
        AgentThread.Transcript transcript = thread.transcript();
        if (transcript == null || !thread.transcriptCurrent(transcript)) return false;
        return transcript.hasEarlier() || thread.snapshot().turn().startedAt() > 0 || transcript.updates().stream().anyMatch(update -> update.truncated()
                || (update.type().equals("user_message_chunk") || update.type().equals("agent_message_chunk"))
                && (!update.text().isBlank() || !update.payload().content().isEmpty()));
    }

    void tick() {
        if (closed) return;
        AgentClient next = source.get();
        AgentThreadStore.Owner nextIdentity = next == null ? null : next.conversationOwner();
        if (service != next || !Objects.equals(identity, nextIdentity)) {
            entries.values().forEach(Entry::retire);
            entries.clear();
            service = next;
            identity = nextIdentity;
            deleteLocked = false;
        }
        AgentClient.History history = service == null ? null : service.historyState();
        boolean loading = history != null && history.state() == AgentClient.HistoryState.LOADING;
        boolean failed = history != null && history.state() == AgentClient.HistoryState.FAILED;
        List<AgentThread> sessions = service == null || failed || identity == null ? List.of() : service.sessions();
        AgentThread current = service == null ? null : service.session();
        String scope = server.get();
        listing++;
        List<PopupRow> visible = new ArrayList<>(sessions.size());
        for (int index = sessions.size() - 1; index >= 0; index--) {
            AgentThread owner = sessions.get(index);
            if (!ReSyncAgentScope.matches(scope, owner.settings())) continue;
            if (loading && !admitted(owner, history.state())) continue;
            AgentThread.Snapshot snapshot = owner.snapshot();
            Entry entry = entries.get(snapshot.id());
            if ((entry == null || entry.owner != owner || entry.admitted == null || !owner.transcriptCurrent(entry.admitted)) && !hasRun(owner)) continue;
            if (entry == null || entry.owner != owner) {
                if (entry != null) entry.retire();
                entry = new Entry(service, owner, snapshot.id());
                entries.put(snapshot.id(), entry);
            }
            entry.listed = listing;
            entry.update(snapshot, current == owner, index + 1);
            visible.add(entry.row);
        }
        entries.values().removeIf(entry -> {
            if (entry.listed == listing) return false;
            entry.retire();
            return true;
        });
        if (visible.isEmpty()) {
            placeholder.setName(loading ? "Loading Conversations" : failed ? "Conversations Unavailable" : "No Conversations Yet");
            placeholder.setDescription(loading || failed ? history.detail() : "Send A Message To Start");
        }
        List<PopupRow> nextRows = visible.isEmpty() ? empty : visible;
        if (!rows.equals(nextRows)) {
            rows = List.copyOf(nextRows);
            revision++;
        }
    }

    private boolean admitted(AgentThread thread, AgentClient.HistoryState state) {
        if (state == AgentClient.HistoryState.READY) return true;
        if (state != AgentClient.HistoryState.LOADING) return false;
        try {
            var context = thread.observedContext();
            return context != null && identity.userId().equals(context.userId()) && context.authority().current();
        } catch (IllegalStateException unavailable) { return false; }
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        entries.values().forEach(Entry::retire);
        entries.clear();
        service = null;
        rows = List.of();
        revision++;
    }

    private final class Entry {
        private final AgentClient host;
        private final AgentThread owner;
        private final String id;
        private long listed;
        private int ordinal;
        private AgentThread.State state;
        private int queued;
        private final ThreadButton button;
        private final PopupRow row;
        private AgentThread.Transcript admitted;
        private AgentProfile profile;
        private List<AgentUpdate> history;
        private String title = "";
        private String fallback = "";
        private String status = "";
        private String label = "";
        private boolean current;
        private AgentThread.Turn turn;
        private String prompts = "";
        private boolean retired;
        private boolean deleting;

        private Entry(AgentClient host, AgentThread owner, String id) {
            this.host = host;
            this.owner = owner;
            this.id = id;
            button = new ThreadButton(this);
            row = new PopupRow.Builder("", button).id("conversation-" + id).build();
        }

        private void update(AgentThread.Snapshot snapshot, boolean selected, int number) {
            AgentThread.Transcript projection = owner.transcript();
            boolean readable = owner.transcriptCurrent(projection);
            int count = readable ? owner.queuedCount() : 0;
            if (readable && admitted == projection && profile == snapshot.profile() && ordinal == number && current == selected
                    && snapshot.turn().equals(turn) && state == snapshot.state() && queued == count) return;
            current = selected;
            turn = snapshot.turn();
            state = snapshot.state();
            queued = count;
            if (profile != snapshot.profile() || ordinal != number) {
                profile = snapshot.profile();
                ordinal = number;
                fallback = "Conversation " + ordinal;
            }
            if (!readable) clearTitle();
            else {
                if (history != projection.updates() || admitted == null || !admitted.name().equals(projection.name())) {
                    history = projection.updates();
                    title = projection.name();
                    int countPrompts = 0;
                    long previous = -1;
                    boolean partial = projection.hasEarlier();
                    for (AgentUpdate update : history) {
                        partial |= update.truncated();
                        if (!update.type().equals("user_message_chunk")) continue;
                        if (title.isBlank() && !update.text().isBlank()) title = preview(update.text());
                        if (update.turnId() == 0 || update.turnId() != previous) countPrompts++;
                        previous = update.turnId();
                    }
                    prompts = countPrompts == 0 ? "" : countPrompts + (partial ? "+ Prompts" : countPrompts == 1 ? " Prompt" : " Prompts");
                }
                admitted = projection;
                List<String> info = new ArrayList<>();
                if (turn.pending()) info.add("Running");
                if (queued > 0) info.add(queued + " Queued");
                info.add(profile.title());
                if (!prompts.isEmpty()) info.add(prompts);
                long activity = Math.max(turn.endedAt(), turn.startedAt());
                if (activity > 0) info.add(TIME.format(Instant.ofEpochMilli(activity)));
                status = String.join(" · ", info);
            }
            label();
            boolean enabled = readable && snapshot.state() != AgentThread.State.CLOSED;
            button.setSelected(current);
            if (button.isActive() != enabled) {
                button.setActive(enabled);
                revision++;
            }
            button.delete.setActive(button.canDelete());
        }

        private void label() {
            String name = title.isBlank() ? fallback : title;
            String value = name + "\n" + status;
            if (!value.equals(label)) {
                label = value;
                button.setName(name);
                button.setDescription(status);
                revision++;
            }
        }

        private boolean current() {
            return !retired && !closed && service == host && source.get() == host && entries.get(id) == this
                    && admitted != null && identity != null && identity.equals(host.conversationOwner()) && owner.transcriptCurrent(admitted);
        }

        private boolean available() {
            return active.getAsBoolean() && current() && host.sessions().contains(owner) && ReSyncAgentScope.matches(server.get(), owner.settings());
        }

        private void select() {
            try {
                if (!available() || !admitted(owner, host.historyState().state())) {
                    clearTitle();
                    label();
                    return;
                }
                if (host.selectSession(id) != owner) return;
            } catch (RuntimeException unavailable) {
                clearTitle();
                label();
                return;
            }
            selected.run();
        }

        private void delete() {
            if (deleteLocked || deleting || !available() || host.historyState().state() != AgentClient.HistoryState.READY) return;
            deleteLocked = true;
            deleteLeft = button.delete.getX() - 2;
            deleteTop = button.delete.getY() - 2;
            deleteRight = button.delete.getX() + button.delete.getWidth() + 2;
            deleteBottom = button.delete.getY() + button.delete.getHeight() + 2;
            deleting = true;
            button.delete.setActive(false);
            try {
                host.deleteSession(id).whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
                    if (closed || source.get() != host) return;
                    deleting = false;
                    if (failure != null) new Notification.Builder().message("Conversation Deletion Not Saved").description(Objects.requireNonNullElse(failure.getMessage(), "Retry Saving Conversations Before Closing"))
                            .type(Notification.Type.INFO).cause(failure).build();
                }));
            } catch (RuntimeException unavailable) {
                deleting = false;
                button.delete.setActive(!deleteLocked);
                new Notification.Builder().message("Conversation Not Deleted").description(Objects.requireNonNullElse(unavailable.getMessage(), "The Conversation Is Unavailable")).type(Notification.Type.INFO).cause(unavailable).build();
            }
        }

        private void clearTitle() {
            title = "";
            status = "";
            prompts = "";
            history = null;
            admitted = null;
        }

        private void retire() {
            retired = true;
            clearTitle();
            button.setActive(false);
            button.delete.setActive(false);
            label();
        }
    }

    private final class ThreadButton extends MountableButtonWidget {
        private final Entry entry;
        private final IconButton delete;

        private ThreadButton(Entry entry) {
            super("", null, null, new ArrayList<>(), entry::select);
            entrySurface = true;
            this.entry = entry;
            delete = AgentPane.icon("delete.png", "Delete Conversation", entry::delete);
            addMountedWidget(delete);
            selectable = true;
            entranceAnimationEnabled = false;
            setAnimateLayout(false);
            setAnimateElevation(false);
            setCollaborationEnabled(false);
        }

        @Override
        public void tick() {
            delete.setActive(canDelete());
            if (entry.history != null && !entry.current()) {
                entry.clearTitle();
                entry.label();
            }
            super.tick();
        }

        private void pointer(double x, double y) {
            if (deleteLocked && (x < deleteLeft || x > deleteRight || y < deleteTop || y > deleteBottom)) deleteLocked = false;
            delete.setActive(canDelete());
        }

        private boolean canDelete() {
            return isActive() && !entry.deleting && !deleteLocked && entry.host.historyState().state() == AgentClient.HistoryState.READY;
        }

        @Override
        protected void drawContent(IDrawContext context, int mouseX, int mouseY) {
            pointer(mouseX, mouseY);
            super.drawContent(context, mouseX, mouseY);
        }

        @Override
        public boolean mouseClicked(ReMouseEvent event) {
            pointer(event.x(), event.y());
            if (delete.isMouseOver(event.x(), event.y()) && deleteLocked) return event.finish(true);
            return super.mouseClicked(event);
        }
    }

    private static String preview(String message) {
        String text = message.replaceAll("@\\{([^{}|]+)\\|[^{}]+}", "@$1");
        StringBuilder result = new StringBuilder();
        boolean space = false;
        int index = 0;
        while (index < text.length()) {
            int codePoint = text.codePointAt(index);
            index += Character.charCount(codePoint);
            if (Character.isWhitespace(codePoint) || Character.isISOControl(codePoint)) {
                space = !result.isEmpty();
                continue;
            }
            if (space) result.append(' ');
            space = false;
            result.appendCodePoint(codePoint);
        }
        return result.toString();
    }
}
