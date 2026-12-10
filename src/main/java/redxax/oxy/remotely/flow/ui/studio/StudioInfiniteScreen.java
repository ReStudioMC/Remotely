package redxax.oxy.remotely.flow.ui.studio;

import restudio.rebase.ui.widgets.editor.CodeEditorWidget;
import restudio.rebase.ui.widgets.editor.TextAreaWidget;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.render.PaintFragment;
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
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

public class StudioInfiniteScreen extends InfiniteScreen {
    private static final int DEFAULT_HISTORY_LIMIT = 50;
    private final List<StudioScreen.History<?>> histories = new ArrayList<>();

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

    private static final class PanelPaint {
        final PaintFragment header = new PaintFragment();
        long frame = -1;
        long revision;
    }

    private final Map<SidePanel, PanelPaint> panelPaint = new WeakHashMap<>();

    protected void prepareStudioPanel(SidePanel panel, IDrawContext context, int mouseX, int mouseY, float delta) {
        prepareStudioPanel(panel, context, mouseX, mouseY, delta, null);
    }

    protected void prepareStudioPanel(SidePanel panel, IDrawContext context, int mouseX, int mouseY, float delta, Runnable layout) {
        if (panel == null) return;
        PanelPaint paint = panelPaint.computeIfAbsent(panel, ignored -> new PanelPaint());
        long frame = ScreenManager.getInstance().frameRevision();
        if (frame == 0 || paint.frame != frame) {
            paint.frame = frame;
            panel.update();
            if (layout != null) layout.run();
            paint.revision++;
        }
        panel.container().advanceOwner(this, null, context, mouseX, mouseY, delta);
        paint.header.prepare(context, paint.revision, 0, 0, width, height, target -> panel.renderHeader(target, mouseX, mouseY));
    }

    protected void prepareStudioPanel(StudioPanel panel, IDrawContext context, int mouseX, int mouseY, float delta) {
        if (panel == null) return;
        panel.layout();
        prepareStudioPanel(panel.sidePanel(), context, mouseX, mouseY, delta);
    }

    protected void paintStudioPanel(SidePanel panel, IDrawContext context, int mouseX, int mouseY, float delta) {
        if (panel == null) return;
        panel.container().submitPrepared(context, mouseX, mouseY, delta);
        PanelPaint paint = panelPaint.get(panel);
        if (paint != null) context.drawFragment(paint.header, 0, 0);
    }

    protected void paintStudioPanel(StudioPanel panel, IDrawContext context, int mouseX, int mouseY, float delta) {
        if (panel != null) paintStudioPanel(panel.sidePanel(), context, mouseX, mouseY, delta);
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

    @Override
    public void removed() {
        for (PanelPaint paint : panelPaint.values()) paint.header.clear();
        panelPaint.clear();
        super.removed();
    }
}
