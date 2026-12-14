package redxax.oxy.remotely.agent.ui;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import restudio.rebase.agent.AgentApproval;
import restudio.rebase.agent.AgentCapability;
import restudio.rebase.agent.PreparedInvocation;
import restudio.rebase.ui.widgets.editor.CodeEditorWidget;
import restudio.rebase.ui.widgets.editor.plugins.impl.DiffPlugin;
import restudio.rescreen.platform.Async;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.PopupWidget.PopupRow;
import restudio.rescreen.util.Notification;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.BiFunction;
import java.util.function.Consumer;

final class AgentApprovalRow {
    private static final Gson JSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private final BiFunction<String, Boolean, Async<Void>> decide;
    private final Consumer<AgentForm> present;
    private final MountableButtonWidget heading;
    private final IconButton primary;
    private final IconButton deny;
    private final List<PopupRow> rows;
    private final String title;
    private AgentApproval approval;
    private AgentForm review;
    private boolean submitting;

    AgentApprovalRow(AgentApproval approval, BiFunction<String, Boolean, Async<Void>> decide, Consumer<AgentForm> present) {
        this.approval = approval;
        this.decide = decide;
        this.present = present;
        PreparedInvocation prepared = approval.invocation();
        String target = prepared.target() == null ? "Application" : prepared.target().name().isBlank() ? prepared.target().id() : prepared.target().name();
        title = prepared.capability().title() + " · " + target;
        heading = new MountableButtonWidget.Builder(title).description(prepared.approvalReason()).onClick(this::review).build();
        boolean needsReview = !prepared.invocation().arguments().isEmpty() || prepared.capability().effect() != AgentCapability.Effect.READ;
        primary = needsReview ? AgentPane.icon("info.png", "Review Action", this::review)
                : AgentPane.icon("checkmark.png", "Approve Once", () -> answer(true));
        primary.setAccent(ThemeManager.getAccent("nice"));
        deny = AgentPane.icon("close.png", "Deny", () -> answer(false));
        deny.setAccent(ThemeManager.getAccent("danger"));
        if (!needsReview) heading.addMountedWidget(AgentPane.icon("info.png", "Review Action", this::review));
        heading.addMountedWidget(primary);
        heading.addMountedWidget(deny);
        rows = List.of(new PopupRow.Builder("", heading).id("approval:" + approval.id()).build());
    }

    List<PopupRow> rows() { return rows; }

    private void review() {
        if (approval == null || submitting) return;
        PreparedInvocation prepared = approval.invocation();
        AgentForm.Builder form = new AgentForm.Builder(title)
                .addTitleAction("Approve Once", () -> answer(true), AgentForm.Role.PRIMARY)
                .addTitleAction("Deny", () -> answer(false), AgentForm.Role.SECONDARY);
        List<String> details = new ArrayList<>();
        details.add(title);
        details.add(title(prepared.capability().effect().name()) + " · " + title(prepared.capability().risk().name()) + " Risk");
        details.add(prepared.capability().summary());
        if (!prepared.approvalReason().isBlank()) details.add(prepared.approvalReason());
        if (!prepared.invocation().expectedRevision().isBlank()) details.add("Expected Revision " + prepared.invocation().expectedRevision());
        if (!prepared.invocation().mutationId().isBlank()) details.add("Mutation " + prepared.invocation().mutationId());
        var arguments = prepared.invocation().arguments();
        if (!arguments.isEmpty()) details.add(JSON.toJson(arguments));
        CodeEditorWidget exact = editor();
        exact.setWordWrap(true);
        exact.setText(String.join("\n\n", details));
        form.addRow("exact", exact);
        AgentContent.Diff diff = AgentContent.diff(arguments);
        if (diff != null) {
            CodeEditorWidget preview = editor();
            preview.setMonospace(true);
            preview.setWordWrap(false);
            preview.registerPlugin(new DiffPlugin(diff.lines()));
            preview.setText(diff.text());
            form.addRow("diff", preview);
        }
        review = form.onClose(() -> review = null).build();
        present.accept(review);
    }

    private static CodeEditorWidget editor() {
        CodeEditorWidget editor = new CodeEditorWidget(0, 0, 280, 100);
        editor.setReadOnly(true);
        editor.setShowLineNumbers(false);
        editor.setShowCursorLineHighlight(false);
        return editor;
    }

    private void answer(boolean allowed) {
        if (approval == null || submitting) return;
        submitting = true;
        primary.setActive(false);
        deny.setActive(false);
        heading.setDescription(allowed ? "Approving…" : "Denying…");
        if (review != null) review.getTitleActions().forEach(action -> action.setActive(false));
        Async<Void> decision;
        try { decision = decide.apply(approval.id(), allowed); }
        catch (RuntimeException failure) { decision = Async.failed(failure); }
        decision.whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
            if (approval == null) return;
            if (failure == null) {
                if (review != null) review.hide();
                return;
            }
            submitting = false;
            primary.setActive(true);
            deny.setActive(true);
            heading.setDescription(approval.invocation().approvalReason());
            if (review != null) review.getTitleActions().forEach(action -> action.setActive(true));
            Notification.error("Approval Decision Failed", failure);
        }));
    }

    void close() {
        approval = null;
        if (review != null) review.hide();
        primary.setActive(false);
        deny.setActive(false);
    }

    private static String title(String value) {
        return value.charAt(0) + value.substring(1).toLowerCase(Locale.ROOT);
    }
}
