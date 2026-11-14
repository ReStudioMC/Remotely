package redxax.oxy.remotely.agent.ui;

import redxax.oxy.remotely.agent.AgentProfile;
import redxax.oxy.remotely.agent.AgentService;
import redxax.oxy.remotely.agent.AgentSession;
import redxax.oxy.remotely.agent.AgentUpdate;
import restudio.rebase.agent.AgentContext;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.PopupWidget.PopupRow;
import restudio.rescreen.ui.widgets.SquareButtonWidget;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.Notification;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

final class AgentThreads implements AutoCloseable {
    private static final int MAX_THREADS = 32;
    private static final int MAX_TITLE_UPDATES = 64;
    private static final int MAX_TITLE = 72;
    private final Supplier<AgentService> source;
    private final Runnable selected;
    private final Runnable newThread;
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private final MountableButtonWidget create;
    private final PopupRow createRow;
    private AgentService service;
    private List<PopupRow> rows;
    private long revision;
    private int sequence;
    private boolean deleteLocked;
    private int deleteLeft;
    private int deleteTop;
    private int deleteRight;
    private int deleteBottom;
    private boolean closed;

    AgentThreads(Supplier<AgentService> source, Runnable selected, Runnable newThread) {
        this.source = Objects.requireNonNull(source, "source");
        this.selected = Objects.requireNonNull(selected, "selected");
        this.newThread = Objects.requireNonNull(newThread, "newThread");
        create = new MountableButtonWidget.Builder("New Conversation").onClick(this::create).entranceAnimation(false).build();
        create.setAnimateLayout(false);
        create.setAnimateElevation(false);
        create.setCollaborationEnabled(false);
        create.setActive(false);
        createRow = new PopupRow.Builder("", create).id("new-conversation").build();
        rows = List.of(createRow);
    }

    List<PopupRow> rows() { return rows; }
    long revision() { return revision; }

    void tick() {
        if (closed) return;
        AgentService next = source.get();
        if (service != next) {
            entries.values().forEach(Entry::retire);
            entries.clear();
            service = next;
            sequence = 0;
            deleteLocked = false;
        }
        List<AgentSession> sessions = service == null ? List.of() : service.sessions();
        AgentSession current = service == null ? null : service.session();
        List<Entry> visible = new ArrayList<>();
        List<Entry> retained = new ArrayList<>();
        for (int index = 0; index < Math.min(MAX_THREADS, sessions.size()); index++) {
            AgentSession owner = sessions.get(index);
            AgentSession.Snapshot snapshot = owner.snapshot();
            Entry entry = entries.get(snapshot.id());
            if (entry == null || entry.owner != owner) {
                if (entry != null) entry.retire();
                entry = new Entry(service, owner, snapshot.id(), ++sequence);
                entries.put(snapshot.id(), entry);
            }
            entry.update(snapshot, current == owner);
            retained.add(entry);
            if (current == owner || owner.started()) visible.add(entry);
        }
        entries.values().removeIf(entry -> {
            if (retained.contains(entry)) return false;
            entry.retire();
            return true;
        });
        visible.sort(Comparator.comparingInt((Entry entry) -> entry.ordinal).reversed());
        List<PopupRow> nextRows = new ArrayList<>();
        nextRows.add(createRow);
        visible.forEach(entry -> nextRows.add(entry.row));
        if (!rows.equals(nextRows)) {
            rows = List.copyOf(nextRows);
            revision++;
        }
        boolean enabled = service != null && service.historyState().state() == AgentService.HistoryState.READY
                && (current == null || sessions.contains(current) && context(current) != null);
        if (create.active != enabled) {
            create.setActive(enabled);
            revision++;
        }
    }

    private void create() {
        AgentService captured = service;
        if (closed || captured == null || source.get() != captured || captured.historyState().state() != AgentService.HistoryState.READY) return;
        AgentSession owner = captured.session();
        if (owner != null) {
            if (!captured.sessions().contains(owner)) return;
            AgentContext context = context(owner);
            if (context == null || !context.authority().current()) return;
        }
        if (source.get() != captured || captured.session() != owner) return;
        newThread.run();
    }

    private static AgentContext context(AgentSession owner) {
        try {
            AgentContext context = owner.context();
            return context.authority().current() ? context : null;
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        entries.values().forEach(Entry::retire);
        entries.clear();
        service = null;
        create.setActive(false);
        rows = List.of();
        revision++;
    }

    private final class Entry {
        private final AgentService host;
        private final AgentSession owner;
        private final String id;
        private final int ordinal;
        private final ThreadButton button;
        private final PopupRow row;
        private AgentSession.Transcript admitted;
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

        private Entry(AgentService host, AgentSession owner, String id, int ordinal) {
            this.host = host;
            this.owner = owner;
            this.id = id;
            this.ordinal = ordinal;
            button = new ThreadButton(this);
            row = new PopupRow.Builder("", button).id("conversation-" + id).build();
        }

        private void update(AgentSession.Snapshot snapshot, boolean selected) {
            current = selected;
            running = snapshot.turn().pending();
            if (profile != snapshot.profile()) {
                profile = snapshot.profile();
                fallback = shortText(profile.title()) + " Conversation " + ordinal;
            }
            AgentSession.Transcript projection = owner.transcript();
            boolean readable = owner.transcriptCurrent(projection);
            if (!readable) clearTitle();
            else {
                if (!projection.name().isBlank()) title = projection.name();
                else if (projection.updates() != history) title = title(projection.updates());
                admitted = projection;
                history = projection.updates();
            }
            int queued = readable ? owner.queue().messages().size() : 0;
            String activity = running ? "Running" : switch (snapshot.state()) {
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
            boolean enabled = readable && snapshot.state() != AgentSession.State.CLOSED;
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
            if (retired || closed || service != host || source.get() != host || !host.sessions().contains(owner) || entries.get(id) != this) return false;
            return admitted != null && owner.transcriptCurrent(admitted);
        }

        private void select() {
            if (retired || closed || service != host || source.get() != host || !host.sessions().contains(owner)) return;
            if (history != null && !current()) {
                clearTitle();
                label();
                return;
            }
            try {
                if (!current()) return;
                if (host.selectSession(id) == owner) selected.run();
            } catch (RuntimeException unavailable) {
                clearTitle();
                label();
            }
        }

        private void delete() {
            if (deleteLocked || deleting || retired || closed || service != host || source.get() != host || !host.sessions().contains(owner)) return;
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
