package redxax.oxy.remotely.ui.server;

import restudio.rebase.restudio.ReStudioAccount;
import restudio.rebase.restudio.api.ReStudioAdminClient;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.rescreen.Container;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.rescreen.layout.ManagedLayout;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.TextInputWidget;
import restudio.rescreen.util.Notification;

import java.util.ArrayList;
import java.util.List;

public final class AdminUsersScreen extends ReScreen {
    private final Screen parent;
    private final ServerScreenHost host;
    private final ReStudioAdminClient admin;
    private final String actor;
    private Container container;
    private TextInputWidget search;
    private List<ReStudioAccount> users = List.of();
    private int page;
    private boolean more;
    private boolean pending;
    private boolean switching;
    private boolean closed;
    private long generation;
    private String query = "";
    private String error = "";

    public AdminUsersScreen(Screen parent, ServerScreenHost host) {
        this.parent = parent;
        this.host = host;
        this.admin = host.adminClient();
        this.actor = host.accountIdentity().subjectId();
    }

    public String getDesktopAppId() {
        return "impersonate-user";
    }

    public String getDesktopAppTitle() {
        return "Impersonate User";
    }

    public String getDesktopAppIconPath() {
        return "person.png";
    }

    @Override
    public void init() {
        super.init();
        closed = false;
        header().navigation("goback.png", this::close, "Back").utilities("reload.png", () -> load(0), "Search Users").build();
        container = createContainer("admin_users", 6, 38, width - 12, Math.max(80, height - 44))
                .columns(1).padding(8).layout(new ManagedLayout()).scrolling(true).backgroundDrawing(false);
        setActiveContainer(container);
        search = new TextInputWidget.Builder().text(query).placeholder("Name Or Email").size(260, 22).onEnter(() -> load(0)).build();
        refresh();
        if (!pending && users.isEmpty()) load(0);
    }

    private boolean current(long stamp) {
        return !closed && generation == stamp && actor.equals(host.accountIdentity().subjectId()) && !host.impersonating();
    }

    private void load(int requestedPage) {
        if (pending || switching || admin == null || !current(generation)) return;
        query = search.getText().trim();
        page = requestedPage;
        pending = true;
        error = "";
        long stamp = ++generation;
        refresh();
        admin.users(query, page).whenComplete((result, failure) -> ScreenManager.getInstance().execute(() -> {
            if (!current(stamp)) return;
            pending = false;
            if (failure == null) {
                users = result.users();
                more = result.more();
            } else error = message(failure);
            refresh();
        }));
    }

    private void refresh() {
        if (container == null || closed) return;
        List<AnimatedWidget> rows = new ArrayList<>();
        rows.add(search);
        rows.add(button("Search Users", "Choose An Account To Use For Up To 15 Minutes", () -> load(0), !pending && !switching));
        if (pending || switching) rows.add(button(switching ? "Switching Account" : "Loading Users", "", null, false));
        if (!error.isBlank()) rows.add(button("Request Failed", error, null, false));
        if (!pending && users.isEmpty()) rows.add(button("No Users Found", "Try A Different Name Or Email", null, false));
        for (ReStudioAccount user : users) {
            String name = user.displayName.isBlank() ? user.username.isBlank() ? user.email : user.username : user.displayName;
            rows.add(button(name, user.email, () -> impersonate(user), !pending && !switching && !actor.equals(user.id)));
        }
        if (page > 0) rows.add(button("Previous Page", "", () -> load(page - 1), !pending && !switching));
        if (more) rows.add(button("Next Page", "", () -> load(page + 1), !pending && !switching));
        container.replaceWidgets(rows);
    }

    private MountableButtonWidget button(String title, String description, Runnable action, boolean active) {
        MountableButtonWidget button = new MountableButtonWidget.Builder(title).description(description).onClick(action == null ? () -> {} : action).build();
        button.setActive(active);
        return button;
    }

    private void impersonate(ReStudioAccount user) {
        if (pending || switching || !current(generation)) return;
        switching = true;
        long stamp = ++generation;
        refresh();
        admin.start(user.id).whenComplete((session, failure) -> ScreenManager.getInstance().execute(() -> {
            if (!current(stamp)) return;
            if (failure != null) {
                switching = false;
                error = message(failure);
                refresh();
                return;
            }
            host.applyImpersonation(session).whenComplete((ignored, switchFailure) -> ScreenManager.getInstance().execute(() -> {
                if (closed || generation != stamp) return;
                switching = false;
                if (switchFailure != null) {
                    error = message(switchFailure);
                    refresh();
                } else {
                    new Notification("Impersonating User", user.email, Notification.Type.INFO);
                    close();
                }
            }));
        }));
    }

    private static String message(Throwable failure) {
        Throwable cause = failure;
        while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
        return cause.getMessage() == null ? "Request Failed" : cause.getMessage();
    }

    @Override
    public void close() {
        if (switching) return;
        closed = true;
        generation++;
        ScreenManager.getInstance().goBack(this, parent);
    }

    @Override
    public void removed() {
        closed = true;
        generation++;
        super.removed();
    }
}
