package redxax.oxy.remotely.flow.ui.studio;

import restudio.rebase.ui.widgets.editor.CodeEditorWidget;
import restudio.rebase.ui.widgets.editor.TextAreaWidget;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.input.ReKey;
import restudio.rescreen.platform.input.ReKeyEvent;
import restudio.rescreen.platform.input.ReModifierState;
import restudio.rescreen.ui.core.InfiniteScreen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.core.Widget;
import restudio.rescreen.ui.rescreen.SidePanel;
import restudio.rescreen.ui.widgets.ItemSelectorWidget;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.ui.widgets.TextInputWidget;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

public class StudioInfiniteScreen extends InfiniteScreen {
    private static final int DEFAULT_HISTORY_LIMIT = 50;
    private final List<StudioScreen.History<?>> histories = new ArrayList<>();
    private StudioPanel documentInspector;
    private String documentTitle = "";

    protected <T> StudioScreen.History<T> history(Supplier<T> snapshotSupplier, Consumer<T> restoreConsumer) {
        return history(snapshotSupplier, restoreConsumer, DEFAULT_HISTORY_LIMIT);
    }

    protected <T> StudioScreen.History<T> history(Supplier<T> snapshotSupplier, Consumer<T> restoreConsumer, int limit) {
        StudioScreen.History<T> history = new StudioScreen.History<>(snapshotSupplier, restoreConsumer, limit);
        histories.add(history);
        return history;
    }

    protected <T> StudioScreen.History<T> documentHistory(Supplier<T> snapshot, Consumer<T> restore, LongSupplier contentVersion) {
        return documentHistory(snapshot, restore, contentVersion, Objects::equals);
    }

    protected <T> StudioScreen.History<T> documentHistory(Supplier<T> snapshot, Consumer<T> restore,
                                                          LongSupplier contentVersion, BiPredicate<T, T> equality) {
        StudioScreen.History<T> history = new DocumentHistory<>(snapshot, restore, contentVersion, equality);
        histories.add(history);
        return history;
    }

    private static final class DocumentHistory<T> extends StudioScreen.History<T> {
        private final LongSupplier contentVersion;
        private final BiPredicate<T, T> equality;
        private long comparedGeneration;
        private long comparedVersion;
        private boolean dirty;

        private DocumentHistory(Supplier<T> snapshot, Consumer<T> restore, LongSupplier contentVersion, BiPredicate<T, T> equality) {
            super(snapshot, restore, DEFAULT_HISTORY_LIMIT);
            this.contentVersion = contentVersion;
            this.equality = equality;
        }

        @Override
        public boolean isDirty() {
            long generation = generation();
            long version = contentVersion.getAsLong();
            if (generation != comparedGeneration || version != comparedVersion) {
                dirty = isDirty(equality);
                comparedGeneration = generation;
                comparedVersion = version;
            }
            return dirty;
        }
    }

    protected StudioPanel studioPanel(String id) {
        return new StudioPanel(this, id);
    }

    protected StudioPanel rightStudioPanel(String id) {
        return studioPanel(id).right();
    }

    protected StudioPanel leftStudioPanel(String id) {
        return studioPanel(id).left();
    }

    protected void titleStudioInspector(StudioPanel panel, String fallback, String iconPath) {
        documentInspector = panel;
        panel.title(documentTitle.isBlank() ? fallback : documentTitle, iconPath);
    }

    void studioDocumentTitle(String title) {
        if (documentTitle.equals(title)) return;
        documentTitle = title;
        if (documentInspector != null && !title.isBlank()) documentInspector.title(title);
    }

    protected int studioPanelTop() {
        return ReSyncContentBrowserWidget.STUDIO_CONTENT_BROWSER_TOP;
    }

    protected int studioPanelBottomReserve() {
        return ReSyncContentBrowserWidget.STUDIO_CONTENT_BROWSER_BOTTOM;
    }

    protected boolean handleStudioHistoryShortcut(ReKeyEvent event) {
        if (!isStudioHistoryShortcutAllowed(event.modifiers())) {
            return false;
        }
        if (event.key() == ReKey.Z) {
            if (event.modifiers().shift()) {
                return redoActiveHistory();
            }
            return undoActiveHistory();
        }
        if (event.key() == ReKey.Y) {
            return redoActiveHistory();
        }
        return false;
    }

    protected boolean isStudioHistoryShortcutAllowed(ReModifierState modifiers) {
        return modifiers.control() && !isStudioKeyboardInputFocused();
    }

    protected boolean isStudioKeyboardInputFocused() {
        Widget focused = getFocusedDescendant();
        if (keyboardInput(focused)) {
            return true;
        }
        Widget overlayFocused = ScreenManager.getInstance().getPopupOverlay().getFocusedDescendant();
        if (keyboardInput(overlayFocused)) {
            return true;
        }
        PopupWidget popup = ScreenManager.getInstance().getPopupOverlay().getActivePopup();
        return popup != null && popup.hasFocusedWidget() && keyboardInput(popup.getFocusedDescendant());
    }

    static boolean keyboardInput(Widget focused) {
        return focused instanceof TextInputWidget
            || focused instanceof TextAreaWidget
            || focused instanceof CodeEditorWidget
            || focused instanceof ItemSelectorWidget;
    }

    protected boolean undoActiveHistory() {
        StudioScreen.History<?> history = activeHistory();
        return history != null && history.undo();
    }

    protected boolean redoActiveHistory() {
        StudioScreen.History<?> history = activeHistory();
        return history != null && history.redo();
    }

    protected StudioScreen.History<?> activeHistory() {
        if (histories.isEmpty()) {
            return null;
        }
        return histories.getLast();
    }

    public boolean hasUnsavedChanges() {
        StudioScreen.History<?> history = activeHistory();
        return history != null && history.isDirty();
    }

    public void markChangesSaved() {
        StudioScreen.History<?> history = activeHistory();
        if (history != null) {
            history.markSaved();
        }
    }

    public void markChangesSaving(long sequence) {
        StudioScreen.History<?> history = activeHistory();
        if (history != null) {
            history.markSaving(sequence);
        }
    }

    public void markChangesSaved(long sequence) {
        StudioScreen.History<?> history = activeHistory();
        if (history != null) {
            history.markSaved(sequence);
        }
    }

    public void discardUnsavedChanges() {
        StudioScreen.History<?> history = activeHistory();
        if (history != null) {
            history.discardChanges();
        }
    }

    protected void prepareStudioPanel(SidePanel panel, IDrawContext context, int mouseX, int mouseY, float delta) {
        prepareStudioPanel(panel, context, mouseX, mouseY, delta, null);
    }

    protected void prepareStudioPanel(SidePanel panel, IDrawContext context, int mouseX, int mouseY, float delta, Runnable layout) {
        if (panel != null) panel.prepareOwnerPaint(context, mouseX, mouseY, delta, layout);
    }

    protected void prepareStudioPanel(StudioPanel panel, IDrawContext context, int mouseX, int mouseY, float delta) {
        if (panel != null) panel.prepareOwnerPaint(context, mouseX, mouseY, delta);
    }

    protected void paintStudioPanel(SidePanel panel, IDrawContext context, int mouseX, int mouseY, float delta) {
        if (panel != null) panel.paintPrepared(context, mouseX, mouseY, delta);
    }

    protected void paintStudioPanel(StudioPanel panel, IDrawContext context, int mouseX, int mouseY, float delta) {
        if (panel != null) panel.paintPrepared(context, mouseX, mouseY, delta);
    }

    protected void renderStudioPanelHints(SidePanel panel, IDrawContext context) {
        if (panel != null && panel.isVisible()) panel.container().renderHintOverlay(context);
    }

    protected void renderStudioPanelHints(StudioPanel panel, IDrawContext context) {
        if (panel != null) panel.renderHintOverlay(context);
    }

    protected void renderStudioPanel(SidePanel panel, IDrawContext context, int mouseX, int mouseY, float delta) {
        prepareStudioPanel(panel, context, mouseX, mouseY, delta);
        paintStudioPanel(panel, context, mouseX, mouseY, delta);
    }

    protected void renderStudioPanel(StudioPanel panel, IDrawContext context, int mouseX, int mouseY, float delta) {
        prepareStudioPanel(panel, context, mouseX, mouseY, delta);
        paintStudioPanel(panel, context, mouseX, mouseY, delta);
        if (!isRecordingOwner()) renderStudioPanelHints(panel, context);
    }
}
