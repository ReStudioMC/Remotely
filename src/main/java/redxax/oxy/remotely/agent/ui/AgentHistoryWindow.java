package redxax.oxy.remotely.agent.ui;

import restudio.rebase.agent.AgentThread;
import restudio.rebase.agent.AgentUpdate;
import restudio.rescreen.platform.Async;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

final class AgentHistoryWindow {
    private static final int LIMIT = 4;
    private record Page(List<AgentUpdate> updates, boolean more) {}
    private record Request(long cursor, long boundary, boolean older, Async<AgentThread.HistoryPage> result) {}

    private final Deque<Page> pages = new ArrayDeque<>();
    private List<AgentUpdate> tail = List.of();
    private List<AgentUpdate> window = List.of();
    private boolean hasEarlier;
    private boolean live = true;
    private long prefetch = -1;
    private Request pending;

    boolean matches(List<AgentUpdate> updates) { return tail == updates; }
    boolean live() { return live; }
    boolean loading() { return pending != null; }
    boolean hasOlder() { return pages.isEmpty() ? hasEarlier : pages.getFirst().more(); }
    List<AgentUpdate> updates() { return window; }

    void reset() {
        latest();
        tail = window = List.of();
        hasEarlier = false;
    }

    void latest() {
        pages.clear();
        live = true;
        pending = null;
        prefetch = -1;
        window = tail;
    }

    void accept(List<AgentUpdate> next, boolean earlier, boolean following) {
        if (tail == next && earlier == hasEarlier) return;
        List<AgentUpdate> previous = tail;
        boolean more = hasEarlier;
        tail = next;
        hasEarlier = earlier;
        if (!earlier || next.isEmpty() || previous.isEmpty() || next.getFirst().sequence() < previous.getFirst().sequence()) {
            latest();
            return;
        }
        if (!live) return;
        long boundary = next.getFirst().sequence();
        if (boundary != previous.getFirst().sequence()) {
            int split = 0;
            while (split < previous.size() && previous.get(split).sequence() < boundary) split++;
            if (split == previous.size() || previous.get(split).sequence() != boundary) {
                if (following || pages.isEmpty() && split <= 1) {
                    latest();
                    return;
                }
                split = Math.max(0, split - 1);
                live = false;
            }
            if (split > 0) pages.addLast(new Page(List.copyOf(previous.subList(0, split)), more));
            if (pages.size() > LIMIT) {
                if (following) pages.removeFirst();
                else {
                    pages.removeLast();
                    live = false;
                }
            }
        }
        compose();
    }

    void fill(AgentThread owner) {
        if (!live || pages.size() >= LIMIT || window.isEmpty() || !hasOlder() || pending != null) return;
        long first = window.getFirst().sequence();
        if (first == prefetch) return;
        prefetch = first;
        request(owner, true);
    }

    boolean request(AgentThread owner, boolean older) {
        if (pending != null || owner == null || window.isEmpty()) return false;
        if (older ? !hasOlder() : live) return false;
        long cursor = (older ? window.getFirst() : window.getLast()).sequence();
        pending = new Request(cursor, tail.getFirst().sequence(), older, older ? owner.earlier(cursor) : owner.later(cursor));
        return true;
    }

    void poll() {
        Request request = pending;
        if (request == null || !request.result().isDone()) return;
        pending = null;
        if (window.isEmpty() || (request.older() ? window.getFirst().sequence() != request.cursor()
                : live || window.getLast().sequence() != request.cursor())) return;
        AgentThread.HistoryPage page = request.result().join();
        List<AgentUpdate> updates = page.updates();
        if (request.older()) {
            if (updates.isEmpty() || updates.getLast().sequence() >= request.cursor()) throw new IllegalStateException("Conversation Page Is Unavailable");
            pages.addFirst(new Page(updates, page.hasMore()));
            if (pages.size() > LIMIT) {
                pages.removeLast();
                live = false;
            }
        } else {
            if (!updates.isEmpty() && updates.getFirst().sequence() <= request.cursor()) throw new IllegalStateException("Conversation Page Changed");
            long boundary = tail.getFirst().sequence();
            int end = updates.size();
            while (end > 0 && updates.get(end - 1).sequence() >= boundary) end--;
            if (end > 0) {
                pages.addLast(new Page(List.copyOf(updates.subList(0, end)), true));
                if (pages.size() > LIMIT) pages.removeFirst();
            }
            live = end < updates.size() || !page.hasMore() && boundary == request.boundary();
        }
        compose();
    }

    private void compose() {
        if (pages.isEmpty()) {
            window = tail;
            return;
        }
        List<AgentUpdate> joined = new ArrayList<>();
        for (Page page : pages) joined.addAll(page.updates());
        if (live) joined.addAll(tail);
        window = List.copyOf(joined);
    }
}
