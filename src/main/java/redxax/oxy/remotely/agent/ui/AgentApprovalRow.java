package redxax.oxy.remotely.agent.ui;

import com.google.gson.GsonBuilder;
import redxax.oxy.remotely.agent.AgentApproval;
import restudio.rebase.agent.PreparedInvocation;
import restudio.rebase.ui.widgets.editor.CodeEditorWidget;
import restudio.rebase.ui.widgets.editor.plugins.impl.DiffPlugin;
import restudio.rescreen.render.TextRenderer;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.widgets.AnimatedButton;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.PopupWidget.PopupRow;
import restudio.rescreen.ui.widgets.RowWidget;

import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.Locale;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

final class AgentApprovalRow {
    private final BiConsumer<String, Boolean> decide;
    private final MountableButtonWidget widget;
    private final CodeEditorWidget exact = new CodeEditorWidget(0, 0, 300, 120);
    private final CodeEditorWidget preview = new CodeEditorWidget(0, 0, 300, 160);
    private final Map<Integer, DiffPlugin.LineType> diffLines = new LinkedHashMap<>();
    private final PopupRow changes;
    private final AnimatedButton deny = action("Deny", () -> answer(false));
    private final AnimatedButton approve = action("Approve Once", () -> answer(true));
    private final List<PopupRow> rows;
    private AgentApproval approval;

    AgentApprovalRow(AgentApproval approval, BiConsumer<String, Boolean> decide, Supplier<Screen> screens, Consumer<AgentForm> present) {
        this.decide = decide;
        widget = new MountableButtonWidget.Builder(approval.invocation().capability().title()).build();
        widget.setEnableHoverColors(false);
        widget.setCursorHoverReactive(false);
        widget.setAnimateLayout(false);
        widget.entranceAnimationEnabled = false;
        exact.setReadOnly(true);
        exact.setActive(false);
        exact.setWordWrap(true);
        exact.setShowLineNumbers(false);
        exact.setShowCursorLineHighlight(false);
        exact.setAnimateLayout(false);
        preview.setReadOnly(true);
        preview.setMonospace(true);
        preview.setWordWrap(false);
        preview.setAnimateLayout(false);
        preview.registerPlugin(new DiffPlugin(diffLines));
        changes = new PopupRow.Builder("", preview).id("approval-diff:" + approval.id()).build();
        RowWidget actions = new RowWidget.Builder().padding(4).addWidget(deny, approve).size(260, 18).animateLayout(false).entranceAnimation(false).build();
        actions.setFixedWidth(deny, () -> TextRenderer.cachedWidth(deny.getMessage()) + 12);
        actions.setFixedWidth(approve, () -> TextRenderer.cachedWidth(approve.getMessage()) + 12);
        AnimatedButton label = new AnimatedButton.Builder().label("Exact Action").centered(false).transparent(true).enableHoverColors(false)
                .animateElevation(false).animateLayout(false).entranceAnimation(false).size(100, 18).build();
        label.setActive(false);
        rows = List.of(new PopupRow.Builder("", widget).id("approval:" + approval.id()).build(),
                new PopupRow.Builder("", label).id("approval-input-label:" + approval.id()).build(),
                new PopupRow.Builder("", exact).id("approval-input:" + approval.id()).build(),
                new PopupRow.Builder("", actions).id("approval-actions:" + approval.id()).build());
        update(approval);
    }

    MountableButtonWidget widget() { return widget; }

    List<PopupRow> rows() {
        if (approval == null || approval.state() != AgentApproval.State.PENDING) return List.of();
        if (diffLines.isEmpty()) return rows;
        List<PopupRow> visible = new ArrayList<>(rows);
        visible.add(1, changes);
        return List.copyOf(visible);
    }

    void update(AgentApproval value) {
        if (value.equals(approval)) return;
        approval = value;
        PreparedInvocation prepared = value.invocation();
        AgentContent.Diff diff = AgentContent.diff(prepared.invocation().arguments());
        diffLines.clear();
        if (diff != null) diffLines.putAll(diff.lines());
        preview.setText(diff == null ? "" : diff.text());
        String target = prepared.target() == null ? "Application" : prepared.target().id();
        widget.setName(prepared.capability().title());
        widget.setDescription(target + " · " + title(prepared.capability().effect().name()) + " · " + title(prepared.capability().risk().name()));
        widget.setHiddenText("Approve This Exact Action Once Or Deny It");
        exact.setText(String.join("\n", "Action: " + prepared.capability().title(), "Target: " + target,
                "Expected Revision: " + prepared.invocation().expectedRevision(), "Mutation: " + prepared.invocation().mutationId(),
                "Arguments:", new GsonBuilder().setPrettyPrinting().create().toJson(prepared.invocation().arguments())));
        exact.setHint("Accepted Actions Can Continue After Disconnect");
        boolean pending = value.state() == AgentApproval.State.PENDING;
        deny.setActive(pending);
        approve.setActive(pending);
    }

    private void answer(boolean allowed) {
        AgentApproval reviewed = approval;
        if (reviewed == null || reviewed.state() != AgentApproval.State.PENDING) return;
        decide.accept(reviewed.id(), allowed);
    }

    void close() {
        approval = null;
        exact.setText("");
        preview.setText("");
        diffLines.clear();
        deny.setActive(false);
        approve.setActive(false);
    }

    private static AnimatedButton action(String label, Runnable action) {
        return new AnimatedButton.Builder().label(label).onClick(action).size(TextRenderer.cachedWidth(label) + 12, 18)
                .animateElevation(false).animateLayout(false).entranceAnimation(false).build();
    }

    private static String title(String value) {
        return value.charAt(0) + value.substring(1).toLowerCase(Locale.ROOT);
    }
}
