package redxax.oxy.remotely.agent.ui;

import redxax.oxy.remotely.agent.resync.ReSyncAgentScope;
import restudio.rebase.agent.AgentProfile;
import restudio.rebase.agent.AgentClient;
import restudio.rebase.agent.AgentThread;
import restudio.rebase.agent.AgentUpdate;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.PopupWidget.PopupRow;
import restudio.rescreen.ui.widgets.SquareButtonWidget;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.Notification;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

final class AgentThreads implements AutoCloseable {
    private static final int MAX_TITLE_UPDATES = 64;
    private static final int MAX_TITLE = 72;
    private final Supplier<AgentClient> source;
    private final Runnable selected;
    private final Supplier<String> server;
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private final List<PopupRow> empty = List.of(new PopupRow.Builder("No Conversations Yet").id("no-conversations").build());
    private AgentClient service;
    private List<PopupRow> rows;
    private long revision;
    private long listing;
    private boolean deleteLocked;
    private int deleteLeft;
    private int deleteTop;
    private int deleteRight;
    private int deleteBottom;
    private boolean closed;

    AgentThreads(Supplier<AgentClient> source, Supplier<String> server, Runnable selected) {
        this.server = server;
        this.source = Objects.requireNonNull(source, "source");
        this.selected = Objects.requireNonNull(selected, "selected");
        rows = empty;
    }

    List<PopupRow> rows() { return rows; }
    long revision() { return revision; }

    void tick() {
        if (closed) return;
        AgentClient next = source.get();
        if (service != next) {
            entries.values().forEach(Entry::retire);
            entries.clear();
            service = next;
            deleteLocked = false;
        }
        List<AgentThread> sessions = service == null ? List.of() : service.sessions();
        AgentThread current = service == null ? null : service.session();
        String scope = server.get();
        listing++;
        List<PopupRow> visible = new ArrayList<>(sessions.size());
        for (int index = sessions.size() - 1; index >= 0; index--) {
            AgentThread owner = sessions.get(index);
            if (current != owner && !owner.started()) continue;
            if (!ReSyncAgentScope.matches(scope, owner.settings())) continue;
            AgentThread.Snapshot snapshot = owner.snapshot();
            Entry entry = entries.get(snapshot.id());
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
        List<PopupRow> nextRows = visible.isEmpty() ? empty : visible;
        if (!rows.equals(nextRows)) {
            rows = List.copyOf(nextRows);
            revision++;
        }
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
        private boolean running;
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
                    && running == snapshot.turn().pending() && state == snapshot.state() && queued == count) return;
            current = selected;
            running = snapshot.turn().pending();
            state = snapshot.state();
            queued = count;
            if (profile != snapshot.profile() || ordinal != number) {
                profile = snapshot.profile();
                ordinal = number;
                fallback = shortText(profile.title()) + " Conversation " + ordinal;
            }
            if (!readable) clearTitle();
            else {
                if (!projection.name().isBlank()) title = projection.name();
                else if (projection.updates() != history) title = title(projection.updates());
                admitted = projection;
                history = projection.updates();
            }
            String activity = running ? "Running" : switch (state) {
                case CONNECTING -> "Connecting";
                case READY -> "Ready";
                case NEW -> "Not Connected";
                case DISCONNECTED -> "Disconnected";
                case FAILED -> "Connection Failed";
                case CLOSED -> "Closed";
            };
            status = (current ? "Current · " : "") + activity + (queued > 0 ? " · " + queued + " Queued" : "");
            label();
            String hint = profile.title() + " · " + status;
            if (!hint.equals(button.getHint())) button.setHint(hint);
            boolean enabled = readable && snapshot.state() != AgentThread.State.CLOSED;
            button.setSelected(current);
            button.delete.setActive(enabled && !deleting && !deleteLocked);
            if (button.isActive() != enabled) {
                button.setActive(enabled);
                revision++;
            }
        }

        private void label() {
            String value = status + " · " + (title.isBlank() ? fallback : title);
            if (!value.equals(label)) {
                label = value;
                button.setName(title.isBlank() ? fallback : title);
                button.setDescription(status);
                revision++;
            }
        }

        private boolean current() {
            return !retired && !closed && service == host && source.get() == host && entries.get(id) == this
                    && admitted != null && host.conversationOwner() != null && owner.transcriptCurrent(admitted);
        }

        private boolean available() {
            return current() && host.sessions().contains(owner) && ReSyncAgentScope.matches(server.get(), owner.settings());
        }

        private void select() {
            try {
                if (!available()) {
                    clearTitle();
                    label();
                    return;
                }
                if (host.selectSession(id) == owner) selected.run();
            } catch (RuntimeException unavailable) {
                clearTitle();
                label();
            }
        }

        private void delete() {
            if (deleteLocked || deleting || !available()) return;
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
        private final SquareButtonWidget delete;

        private ThreadButton(Entry entry) {
            super("", null, null, new ArrayList<>(), entry::select);
            this.entry = entry;
            delete = new SquareButtonWidget.Builder().identifier(Identifier.icon("delete.png")).hint("Delete Conversation")
                    .onClick(entry::delete).animateLayout(false).animateElevation(false).entranceAnimation(false).build();
            delete.setCollaborationEnabled(false);
            addMountedWidget(delete);
            selectable = true;
            entranceAnimationEnabled = false;
            setAnimateLayout(false);
            setAnimateElevation(false);
            setCollaborationEnabled(false);
        }

        @Override
        public void tick() {
            delete.setActive(isActive() && !entry.deleting && !deleteLocked);
            if (entry.history != null && !entry.current()) {
                entry.clearTitle();
                entry.label();
            }
            super.tick();
        }

        private void pointer(double x, double y) {
            if (deleteLocked && (x < deleteLeft || x > deleteRight || y < deleteTop || y > deleteBottom)) deleteLocked = false;
            delete.setActive(isActive() && !entry.deleting && !deleteLocked);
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

    private static String title(List<AgentUpdate> history) {
        for (int index = 0; index < Math.min(MAX_TITLE_UPDATES, history.size()); index++) {
            AgentUpdate update = history.get(index);
            if (!update.type().equals("user_message_chunk")) continue;
            String text = shortText(update.text().replaceAll("@\\{([^{}|]+)\\|[^{}]+}", "@$1"));
            if (!text.isBlank()) return text;
        }
        return "";
    }

    private static String shortText(String text) {
        StringBuilder result = new StringBuilder();
        boolean space = false;
        int limit = Math.min(text.length(), MAX_TITLE * 4);
        int index = 0;
        while (index < limit && result.length() < MAX_TITLE) {
            int codePoint = text.codePointAt(index);
            index += Character.charCount(codePoint);
            if (Character.isWhitespace(codePoint) || Character.isISOControl(codePoint)) {
                space = !result.isEmpty();
                continue;
            }
            if (space && result.length() < MAX_TITLE - 1) result.append(' ');
            space = false;
            if (result.length() + Character.charCount(codePoint) > MAX_TITLE) break;
            result.appendCodePoint(codePoint);
        }
        if (index < text.length() && !result.isEmpty()) result.append('…');
        return result.toString();
    }
}
