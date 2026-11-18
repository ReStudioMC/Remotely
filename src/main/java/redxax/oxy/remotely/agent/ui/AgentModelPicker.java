package redxax.oxy.remotely.agent.ui;

import redxax.oxy.remotely.agent.transport.AgentControls.Choice;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.input.ReFocusEvent;
import restudio.rescreen.platform.input.ReKey;
import restudio.rescreen.platform.input.ReKeyEvent;
import restudio.rescreen.platform.input.ReMouseButton;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.platform.input.ReScrollEvent;
import restudio.rescreen.platform.input.ReTextInputEvent;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.render.TextRenderer;
import restudio.rescreen.theme.ThemeColor;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.core.Widget;
import restudio.rescreen.ui.core.WidgetCleanup;
import restudio.rescreen.ui.core.WidgetComposite;
import restudio.rescreen.ui.rescreen.Container;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.rescreen.layout.ManagedLayout;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.IconButton.LabelPart;
import restudio.rescreen.ui.widgets.ScrollSelectorWidget;
import restudio.rescreen.ui.widgets.SquareButtonWidget;
import restudio.rescreen.ui.widgets.TextInputWidget;
import restudio.rescreen.util.Identifier;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;

final class AgentModelPicker {
    record Options(List<Choice> choices, String current, boolean available) {
        private static final Options EMPTY = new Options(List.of(), "", false);

        private boolean selectable() { return available && !choices.isEmpty(); }

        private String selection() {
            return choices.stream().filter(choice -> choice.id().equals(current)).findFirst().map(Choice::name).orElse("");
        }
    }

    private static final int ROW_HEIGHT = 16;
    private static final int MAX_ROWS = 6;
    private static final int BACK = 16;
    private static final int GAP = 4;
    private static final int LIST_PAD = 2;

    private final ReScreen screen;
    private final BooleanSupplier available;
    private final IconButton button;
    private AgentComposer composer;
    private Options models = Options.EMPTY;
    private Options thinking;
    private Consumer<Choice> selectModel;
    private Function<Choice, Async<Void>> selectThinking;
    private Controls controls;

    AgentModelPicker(ReScreen screen, BooleanSupplier available) {
        this.screen = screen;
        this.available = available;
        button = new TextButton("Model", () -> screen.execute(this::open));
        button.setHeight(18);
        button.setActive(false);
    }

    AnimatedWidget button() { return button; }

    void attach(AgentComposer composer) { this.composer = Objects.requireNonNull(composer); }

    int preferredWidth() { return Math.min(156, TextRenderer.cachedWidth(button.getMessage()) + 8); }

    void bind(Options models, Consumer<Choice> selectModel, Options thinking, Function<Choice, Async<Void>> selectThinking) {
        this.selectModel = selectModel;
        this.selectThinking = selectThinking;
        if (this.models.equals(models) && Objects.equals(this.thinking, thinking)) return;
        this.models = models;
        this.thinking = thinking;
        String selected = models.selection();
        String level = thinking == null ? "" : thinking.selection();
        String label = selected.isEmpty() ? "Model" : selected;
        if (level.isEmpty()) button.setText(label);
        else button.setLabelParts(List.of(new LabelPart(label, false), new LabelPart(" · " + level, true)));
        button.setActive(models.selectable() || thinking != null && thinking.selectable());
        if (controls != null) controls.bind();
    }

    private void open() {
        if (!available.getAsBoolean() || !button.isActive() || !composer.canBeFocused()) return;
        if (controls == null) controls = new Controls();
        composer.openModelPicker(controls);
    }

    void dismiss() {
        if (composer != null) composer.closeModelPicker(false);
    }

    static IconButton accentButton(String label, Runnable action) {
        IconButton button = new QuietButton(label, action) {
            @Override protected int labelTarget() {
                if (!isActive() || !isSelected()) return ThemeManager.getColor(ThemeColor.textDark);
                return isHovered() || isFocused() ? visualAccent().getAccentHoverColor() : visualAccent().getAccentColor();
            }
        };
        button.selectable = true;
        return button;
    }

    private static class TextButton extends IconButton {
        private TextButton(String label, Runnable action) {
            super(0, 0, 100, ROW_HEIGHT, label, null);
            this.action = action;
            transparent = true;
            iconPadding = 3;
            entranceAnimationEnabled = false;
            retainContentPaint();
            setClickableSurface(false);
            setAnimateLayout(false);
            setAnimateElevation(false);
            setCollaborationEnabled(false);
        }

        @Override public boolean keyPressed(ReKeyEvent event) {
            if (action != null && isVisible() && isActive() && (event.key() == ReKey.ENTER || event.key() == ReKey.KP_ENTER)) {
                action.run();
                return event.finish(true);
            }
            return super.keyPressed(event);
        }
    }

    private static class QuietButton extends TextButton {
        private final ThemeManager.Color labelTint = new ThemeManager.Color();
        private int labelColor = ThemeManager.getColor(ThemeColor.textDark);
        private boolean tintMoving;

        private QuietButton(String label, Runnable action) {
            super(label, action);
        }

        protected int labelTarget() {
            boolean bright = isActive() && (isHovered() || isSelected() || isFocused());
            return ThemeManager.getColor(bright ? ThemeColor.text : ThemeColor.textDark);
        }

        @Override protected void advanceContent(int mouseX, int mouseY) {
            int next = labelTint.update(labelTarget(), .5);
            if (labelColor != next) {
                labelColor = next;
                invalidatePaint();
            }
            tintMoving = !labelTint.settled();
            if (tintMoving) FrameSchedule.animate();
        }

        @Override protected void prepareContent(int mouseX, int mouseY) { textColor = labelColor; }

        @Override public boolean needsSettlement() { return super.needsSettlement() || tintMoving; }
    }

    private static final class ModelRow extends QuietButton {
        private Choice choice;
        private String terms;

        private ModelRow(Choice choice, Consumer<Choice> select) {
            super(choice.name(), null);
            action = () -> select.accept(this.choice);
            bind(choice);
        }

        private void bind(Choice next) {
            if (next.equals(choice)) return;
            choice = next;
            terms = (next.name() + " " + next.id() + " " + next.group() + " " + next.description()).toLowerCase(Locale.ROOT);
            setText(next.name());
        }

        @Override public boolean canBeFocused() { return false; }
    }

    final class Controls extends AnimatedWidget implements WidgetComposite, WidgetCleanup {
        private final SquareButtonWidget back = new SquareButtonWidget.Builder().identifier(Identifier.icon("goback.png"))
                .onClick(() -> composer.closeModelPicker(true)).size(BACK, BACK).collaboration(false)
                .animateLayout(false).animateElevation(false).entranceAnimation(false).build();
        private final TextInputWidget filter = new TextInputWidget.Builder().placeholder("Filter Models").search(true).maxLength(120)
                .size(110, ROW_HEIGHT).onChange(() -> { cursor(null); filterModels(); }).collaboration(false).flat(true)
                .animateLayout(false).animateElevation(false).entranceAnimation(false).build();
        private final ScrollSelectorWidget effort = new ScrollSelectorWidget.Builder().size(120, ROW_HEIGHT)
                .transparent(true).clickableSurface(false).enableHoverColors(false).collaboration(false)
                .animateLayout(false).animateElevation(false).entranceAnimation(false).build();
        private final QuietButton empty = new QuietButton("Models Unavailable", null);
        private final Container list = new Container("Regen Models", 0, 0, 110, ROW_HEIGHT)
                .layout(new ManagedLayout()).padding(LIST_PAD).verticalSpacing(0).scrollbarInside(true)
                .scrolling(true).contentFade(true).backgroundTone(ThemeColor.inClickableBackground).enableSelecting(false)
                .enableDoubleClick(false).backgroundDrawing(false).reflowAnimation(false);
        private final List<AnimatedWidget> children = List.of(back, filter, effort, list);
        private final Map<String, ModelRow> rows = new LinkedHashMap<>();
        private List<Choice> admittedModels = List.of();
        private List<Choice> effortOptions = List.of();
        private List<String> effortLabels = List.of();
        private List<String> measuredEfforts;
        private List<ModelRow> matches = List.of();
        private ModelRow cursor;
        private int effortPlaceholder;
        private int acknowledgedEffort;
        private Async<Void> effortRequest;
        private String sendingEffort;
        private String requestedEffort;
        private int effortWidth;
        private int placedEffort;
        private int placedHeader;
        private long metrics = -1;
        private boolean filterFocused;

        private Controls() {
            super(0, 0, 140, 22, "");
            visible = false;
            transparent = true;
            setEnableHoverColors(false);
            setAnimateLayout(false);
            setAnimateElevation(false);
            setCollaborationEnabled(false);
            entranceAnimationEnabled = false;
            list.setAnimateLayout(false);
            list.setCollaborationEnabled(false);
            list.entranceAnimationEnabled = false;
            empty.setActive(false);
            bind();
        }

        private void bind() {
            boolean modelChanged = !admittedModels.equals(models.choices());
            if (modelChanged) {
                admittedModels = models.choices();
                Map<String, ModelRow> previousRows = new LinkedHashMap<>(rows);
                rows.clear();
                for (Choice choice : admittedModels) {
                    if (rows.containsKey(choice.id())) continue;
                    ModelRow row = previousRows.remove(choice.id());
                    if (row == null) row = new ModelRow(choice, this::chooseModel);
                    else row.bind(choice);
                    rows.put(choice.id(), row);
                }
                filterModels();
                previousRows.values().forEach(row -> WidgetCleanup.cleanup(row));
            }

            for (ModelRow row : rows.values()) {
                row.setSelected(models.current().equals(row.choice.id()));
                row.setActive(models.selectable());
            }
            bindEffort();
            filter.setVisible(!rows.isEmpty());
            filter.setActive(models.selectable());
            empty.setText(rows.isEmpty() ? "Models Unavailable" : "No Matching Models");
            if (matches.isEmpty() && list.getWidgets().isEmpty()) list.replaceWidgetsFromIndex(0, List.of(empty), false);
            if (isVisible()) {
                if (!filter.isVisible() || !filter.isActive()) focusFilter(false);
                else if (!effort.isVisible() || !effort.isActive()) focusFilter(true);
                place(getX(), getY(), getWidth(), getHeight());
            }
        }

        private void measure() {
            long revision = TextRenderer.metricsRevision();
            if (metrics == revision && measuredEfforts == effortLabels) return;
            metrics = revision;
            measuredEfforts = effortLabels;
            effortWidth = Math.max(118, effortLabels.stream().mapToInt(TextRenderer::cachedWidth).max().orElse(0) + 76);
        }

        private void filterModels() {
            String query = filter.getText().strip().toLowerCase(Locale.ROOT);
            List<String> tokens = query.isEmpty() ? List.of() : List.of(query.split("\\s+"));
            List<ModelRow> filtered = rows.values().stream().filter(row -> tokens.stream().allMatch(row.terms::contains)).toList();
            if (matches.equals(filtered) && !list.getWidgets().isEmpty()) return;
            cursor(null);
            matches = filtered;
            list.replaceWidgetsFromIndex(0, matches.isEmpty() ? List.of(empty) : matches, false);
            list.resetScroll();
            if (isVisible()) place(getX(), getY(), getWidth(), getHeight());
        }

        private void chooseModel(Choice choice) {
            if (available.getAsBoolean() && models.selectable() && !models.current().equals(choice.id()) && selectModel != null) {
                selectModel.accept(choice);
            }
        }

        private void bindEffort() {
            List<Choice> options = thinking == null ? List.of() : thinking.choices();
            int current = thinking == null ? -1 : effortIndex(options, thinking.current());
            int placeholder = !options.isEmpty() && current < 0 ? 1 : 0;
            if (!effortOptions.equals(options) || effortPlaceholder != placeholder) {
                effortOptions = options;
                effortPlaceholder = placeholder;
                List<String> labels = new ArrayList<>(options.size() + placeholder);
                if (placeholder != 0) labels.add("Thinking");
                options.forEach(choice -> labels.add(choice.name()));
                effortLabels = List.copyOf(labels);
                effort.setOptions(effortLabels);
            }
            acknowledgedEffort = Math.max(0, current + placeholder);
            effort.setVisible(!options.isEmpty());
            effort.setActive(thinking != null && thinking.selectable() && effortLabels.size() > 1);
            if (!effort.isActive() || effortIndex(options, requestedEffort) < 0) requestedEffort = null;
            if (!effort.isActive() || effortIndex(options, sendingEffort) < 0) sendingEffort = null;
            syncEffort();
        }

        private int effortIndex(List<Choice> choices, String id) {
            if (id == null) return -1;
            for (int index = 0; index < choices.size(); index++) {
                if (choices.get(index).id().equals(id)) return index;
            }
            return -1;
        }

        private void syncEffort() {
            int target = effortIndex(effortOptions, requestedEffort == null ? sendingEffort : requestedEffort);
            effort.setSelectedIndex(target < 0 ? acknowledgedEffort : target + effortPlaceholder);
        }

        private void requestEffort(int previousIndex) {
            int index = effort.getSelectedIndex();
            if (index == previousIndex) return;
            if (index < effortPlaceholder || !available.getAsBoolean()) {
                syncEffort();
                return;
            }
            requestedEffort = effortOptions.get(index - effortPlaceholder).id();
            submitEffort();
        }

        private void submitEffort() {
            if (effortRequest != null || requestedEffort == null) return;
            int index = effortIndex(effortOptions, requestedEffort);
            String requested = requestedEffort;
            requestedEffort = null;
            if (!isVisible() || !effort.isActive() || !available.getAsBoolean() || selectThinking == null
                    || index < 0 || index + effortPlaceholder == acknowledgedEffort) {
                syncEffort();
                return;
            }
            sendingEffort = requested;
            Async<Void> request = selectThinking.apply(effortOptions.get(index));
            effortRequest = request;
            request.whenComplete((ignored, failure) -> screen.execute(() -> {
                if (effortRequest != request) return;
                effortRequest = null;
                sendingEffort = null;
                if (failure != null) requestedEffort = null;
                syncEffort();
                submitEffort();
            }));
        }

        private boolean stepEffort(int direction) {
            int previous = effort.getSelectedIndex();
            if (!effort.scroll(effort.getX() + effort.getWidth() / 2d, effort.getY() + effort.getHeight() / 2d, -direction)) return false;
            requestEffort(previous);
            return true;
        }

        private int headerHeight(int width) {
            measure();
            return effort.isVisible() && filter.isVisible() && width < BACK + effortWidth + 68 ? 2 * ROW_HEIGHT + GAP : ROW_HEIGHT;
        }

        int preferredHeight(int width) {
            int visibleRows = Math.clamp(rows.size(), 1, MAX_ROWS);
            return headerHeight(width) + GAP + visibleRows * (ROW_HEIGHT + LIST_PAD) + 3 * LIST_PAD;
        }

        void place(int x, int y, int width, int height) {
            int header = headerHeight(width);
            boolean stacked = header > ROW_HEIGHT;
            int controlWidth = stacked ? width : (effort.isVisible() ? Math.min(effortWidth, Math.max(0, width - BACK - GAP)) : 0);
            int filterWidth = Math.max(0, width - BACK - GAP - (controlWidth > 0 && !stacked ? controlWidth + GAP : 0));
            if (getX() == x && getY() == y && getWidth() == width && getHeight() == height
                    && filter.getWidth() == filterWidth && placedEffort == controlWidth && placedHeader == header) return;
            placedEffort = controlWidth;
            placedHeader = header;
            setPosition(x, y);
            setSize(width, height);
            back.setPosition(x, y);
            back.setWidth(Math.min(BACK, width));
            filter.setPosition(x + BACK + GAP, y);
            filter.setWidth(filterWidth);
            effort.setPosition(x + width - controlWidth, y + (stacked ? ROW_HEIGHT + GAP : 0));
            effort.setWidth(controlWidth);
            list.bounds(x, y + header + GAP, width, Math.max(0, height - header - GAP));
        }

        void open() {
            filter.setText("");
            filterModels();
            list.resetScroll();
            cursor(null);
            focusFilter(filter.isVisible() && filter.isActive());
            setVisible(true);
        }

        void revealCurrent() {
            ModelRow selected = rows.get(models.current());
            if (selected != null) list.scrollToWidgetCentered(selected);
        }

        void hide() {
            if (!isVisible()) return;
            list.mouseReleased(currentMouseEvent(ReMouseEvent.Action.RELEASED, getX(), getY(), 0, 0, 0));
            setVisible(false);
            setFocused(false);
            cursor(null);
            requestedEffort = null;
            sendingEffort = null;
            syncEffort();
        }

        @Override protected boolean paintsWhenHidden() { return composer.showingModelPicker(); }

        @Override protected void prepareChildren(IDrawContext context, int mouseX, int mouseY, float delta) {
            commitPaintChildren(children);
            int x = isVisible() ? mouseX : -9999;
            int y = isVisible() ? mouseY : -9999;
            for (AnimatedWidget child : children) {
                if (child.isVisible()) advanceAttached(child, this, context, x, y, delta);
            }
        }

        @Override protected void drawContent(IDrawContext context, int mouseX, int mouseY) {
            for (AnimatedWidget child : children) {
                if (child.isVisible()) child.submitPrepared(context, mouseX, mouseY, 0f);
            }
        }

        @Override public List<AnimatedWidget> getChildWidgets() { return children; }

        @Override public void renderHintOverlay(IDrawContext context) {
            for (AnimatedWidget child : children) {
                if (child.isVisible()) child.renderHintOverlay(context);
            }
        }

        @Override public Widget getFocusedDescendant() {
            if (!isFocused()) return null;
            if (filterFocused) return filter;
            return effort.isVisible() && effort.isActive() ? effort : this;
        }

        @Override public boolean focusChanged(ReFocusEvent event) {
            boolean changed = super.focusChanged(event);
            syncFocus();
            return changed;
        }

        private void focusFilter(boolean value) {
            filterFocused = value;
            syncFocus();
        }

        private void syncFocus() {
            filter.setFocused(isFocused() && filterFocused);
            effort.setFocused(isFocused() && !filterFocused && effort.isVisible() && effort.isActive());
        }

        private void cursor(ModelRow row) {
            if (cursor == row) return;
            if (cursor != null) cursor.setFocused(false);
            cursor = row;
            if (row != null) row.setFocused(true);
        }

        private boolean moveModel(int direction) {
            if (matches.isEmpty() || !models.selectable()) return false;
            int index = matches.indexOf(cursor);
            if (index < 0 && filter.getText().isBlank()) index = matches.indexOf(rows.get(models.current()));
            int target = index < 0 ? (direction > 0 ? 0 : matches.size() - 1) : Math.floorMod(index + direction, matches.size());
            ModelRow row = matches.get(target);
            cursor(row);
            if (row.getY() < list.getY() || row.getY() + ROW_HEIGHT > list.getY() + list.getHeight()) list.scrollToWidgetCentered(row);
            return true;
        }

        @Override public boolean keyPressed(ReKeyEvent event) {
            return switch (event.key()) {
                case ESCAPE -> { composer.closeModelPicker(true); yield true; }
                case TAB -> {
                    if (filter.isVisible() && filter.isActive() && effort.isVisible() && effort.isActive()) focusFilter(!filterFocused);
                    yield true;
                }
                case UP, DOWN -> filterFocused && moveModel(event.key() == ReKey.UP ? -1 : 1);
                case LEFT, RIGHT -> filterFocused ? dispatchKeyPressed(filter, event) : stepEffort(event.key() == ReKey.LEFT ? -1 : 1);
                case ENTER, KP_ENTER -> {
                    if (!filterFocused) yield stepEffort(1);
                    else if (!matches.isEmpty()) chooseModel((cursor == null ? matches.getFirst() : cursor).choice);
                    yield true;
                }
                default -> filterFocused && dispatchKeyPressed(filter, event);
            };
        }

        @Override public boolean keyReleased(ReKeyEvent event) { return filterFocused && dispatchKeyReleased(filter, event); }

        @Override public boolean textInput(ReTextInputEvent event) { return filterFocused && dispatchTextInput(filter, event); }

        @Override public boolean mouseClicked(ReMouseEvent event) {
            if (!isMouseOver(event.x(), event.y())) return false;
            ReMouseEvent local = localEvent(event);
            for (AnimatedWidget child : children) {
                if (!child.isVisible() || !child.isMouseOver(local.x(), local.y())) continue;
                if (child == effort && local.button() != ReMouseButton.LEFT) break;
                if (child == filter) cursor(null);
                if (child == filter || child == list) focusFilter(filter.isVisible() && filter.isActive());
                else if (child == effort && effort.isActive()) focusFilter(false);
                int previousIndex = effort.getSelectedIndex();
                dispatchMouseClicked(child, local);
                if (child == effort) requestEffort(previousIndex);
                break;
            }
            return event.finish(true);
        }

        @Override public boolean mouseDragged(ReMouseEvent event) {
            ReMouseEvent local = localEvent(event);
            return event.finish(dispatchMouseDragged(filter, local) || dispatchMouseDragged(list, local));
        }

        @Override public boolean mouseReleased(ReMouseEvent event) {
            ReMouseEvent local = localEvent(event);
            boolean filterReleased = dispatchMouseReleased(filter, local);
            return event.finish(dispatchMouseReleased(list, local) || filterReleased);
        }

        @Override public boolean mouseScrolled(ReScrollEvent event) {
            double x = contentPointerX(event.x());
            double y = contentPointerY(event.y());
            if (effort.isVisible() && effort.isMouseOver(x, y)) {
                int previousIndex = effort.getSelectedIndex();
                boolean consumed = effort.mouseScrolled(event.retarget(effort, x, y));
                requestEffort(previousIndex);
                return event.finish(consumed);
            }
            return event.finish(list.mouseScrolled(event.retarget(list, x, y)));
        }

        private ReMouseEvent localEvent(ReMouseEvent event) {
            return event.retarget(this, contentPointerX(event.x()), contentPointerY(event.y()));
        }

        @Override public void cleanup() {
            effortRequest = null;
            requestedEffort = null;
            sendingEffort = null;
            list.replaceWidgetsFromIndex(0, List.of(), false);
            rows.values().forEach(row -> WidgetCleanup.cleanup(row));
            children.forEach(child -> WidgetCleanup.cleanup(child));
            WidgetCleanup.cleanup(empty);
            rows.clear();
        }
    }
}
