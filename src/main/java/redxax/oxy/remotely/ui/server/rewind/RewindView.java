package redxax.oxy.remotely.ui.server.rewind;

import restudio.rebase.rewind.RewindDiffDocument;

import java.util.List;
import java.util.Map;

public record RewindView(State state, boolean tracking, boolean recoveryRequired, String title, String subtitle, String selectedTitle, String selectedDescription, String selectedId,
                         String timelineHint, List<Event> events, List<Event> fileEvents, List<File> files, String inspectedPath, boolean browseable,
                         String diffTitle, String diffSummary, ContentState contentState, RewindDiffDocument document, String restoreTitle,
                         String restoreSummary, Action restoreAction, String notice, Map<Action, Control> controls) {
    public enum State { LOADING, UNAVAILABLE, DISABLED, EMPTY, HISTORY }
    public enum ContentState { EMPTY, IDLE, LOADING, FAILED, UNAVAILABLE, READY }
    public enum Action { ENABLE, SETTINGS, REFRESH, CAPTURE, ALL, PREVIEW, PREVIEW_FILE, RESTORE, RECOVER, RETRY, DETAILS, MENU, FILE_HISTORY, RETRY_DIFF }
    public record Control(String label, boolean active, boolean visible) {}
    public record Event(String id, double position, String label, String hint) {}
    public record File(String path, String kind, String description) {}

    public RewindView {
        events = List.copyOf(events);
        fileEvents = List.copyOf(fileEvents);
        files = List.copyOf(files);
        controls = Map.copyOf(controls);
    }
}
