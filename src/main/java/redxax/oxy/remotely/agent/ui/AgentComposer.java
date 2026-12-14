package redxax.oxy.remotely.agent.ui;

import restudio.rebase.ui.widgets.editor.EditorDocumentSnapshot;
import restudio.rebase.ui.widgets.editor.TextAreaWidget;
import restudio.rebase.ui.widgets.editor.plugins.EditorPlugin;
import restudio.rescreen.config.Config;
import restudio.rebase.agent.AgentPrompt;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.ClipboardHandler;
import restudio.rescreen.platform.HostActionHandler;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.platform.FadeMask;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.input.ReKey;
import restudio.rescreen.platform.input.ReFocusEvent;
import restudio.rescreen.platform.input.ReKeyEvent;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.platform.input.ReScrollEvent;
import restudio.rescreen.platform.input.ReTextInputEvent;
import restudio.rescreen.render.TextRenderer;
import restudio.rescreen.theme.ThemeColor;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.core.DirectScroll;
import restudio.rescreen.ui.core.IControlledScroll;
import restudio.rescreen.ui.core.IScrollable;
import restudio.rescreen.ui.core.ScrollController;
import restudio.rescreen.ui.core.Widget;
import restudio.rescreen.ui.core.WidgetCleanup;
import restudio.rescreen.ui.core.WidgetComposite;
import restudio.rescreen.ui.desktop.StartQueryWidget;
import restudio.rescreen.ui.text.EditableTarget;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.RowWidget;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.Notification;

import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class AgentComposer extends AnimatedWidget implements EditableTarget, WidgetComposite, WidgetCleanup, IScrollable {
    public record Suggestion(String id, String label, String detail, Identifier icon) {
        public Suggestion {
            id = Objects.requireNonNull(id);
            label = label == null ? "" : label;
            detail = detail == null ? "" : detail;
        }
    }

    private static final int PAD = 8;
    private static final int ROW_HEIGHT = 18;
    private static final int ROW_GAP = 5;
    private static final Pattern MENTION = Pattern.compile("@\\{[^{}\\r\\n|]+\\|[^{}\\r\\n]+\\}");
    private final TextAreaWidget editor;
    private final Chips chips = new Chips();
    private AgentGallery gallery;
    private final Body body = new Body();
    private final List<Widget> paintChildren = List.of(body);
    private AgentPrompt payload = AgentPrompt.EMPTY;
    private Consumer<AgentPrompt> attachmentsChanged = value -> {};
    private Object contextIdentity;
    private long importGeneration;
    private boolean reading;
    public record Context(String key, String label, Identifier icon, String hint) {}
    private List<Context> contexts = List.of();
    private final Completions completionList = new Completions();
    private String tokens = "";
    private final Consumer<String> changed;
    private final Consumer<Boolean> submit;
    private final Consumer<String> queryChanged;
    private final Consumer<String> choose;
    private Function<String, List<StartQueryWidget.Tag>> resolver = value -> List.of();
    private List<StartQueryWidget.Tag> tags = List.of();
    private List<Widget> children = List.of();
    private List<Widget> draftChildren = List.of();
    private List<Widget> pickerChildren = List.of();
    private AgentModelPicker.Controls modelControls;
    private boolean showingModel;
    private boolean fittingDraft;
    private RowWidget footer;
    private RowWidget status;
    private Widget focusedChild;
    private Consumer<Widget> focusOwner = value -> {};
    private String query = "";
    private String admittedText = "";
    private int queryStart = -1;
    private char prefix;
    private boolean changing;
    private long focusRevision;
    private int bottom;
    private boolean anchored;
    private boolean cleaned;
    private boolean placed;
    private long placementGeneration;
    private long chipRevision;
    private long placedChipRevision;
    private long placedMetrics;
    private int placedX;
    private int placedY;
    private int placedWidth;
    private int placedHeight;
    private int placedTargetHeight;
    private int placedContentHeight;
    private int placedLineHeight;
    private int placedRetainedHeight;
    private int placedPreferredHeight;
    private boolean placedChipsVisible;
    private boolean placedFooterVisible;
    private boolean placedStatusVisible;
    private RowWidget placedFooter;
    private RowWidget placedStatus;
    private long editorLayout;
    private long editorPlacement;
    private long completionsLayout;
    private long completionsPlacement;
    private long chipsLayout;
    private long chipsPlacement;
    private long footerLayout;
    private long footerPlacement;
    private long statusLayout;
    private long statusPlacement;

    public AgentComposer(Consumer<String> changed, Consumer<Boolean> submit, Consumer<String> queryChanged, Consumer<String> choose) {
        super(0, 0, 280, 64, "");
        this.changed = Objects.requireNonNull(changed);
        this.submit = Objects.requireNonNull(submit);
        this.queryChanged = Objects.requireNonNull(queryChanged);
        this.choose = Objects.requireNonNull(choose);
        setAnimateLayout(true);
        setAnimateLayoutPosition(false);
        setAnimateElevation(false);
        setEnableHoverColors(false);
        setClickableSurface(false);
        entranceAnimationEnabled = false;
        roundedCorners = false;
        editor = new TextAreaWidget.Builder().size(280, 32).maxLength(24576).placeholder("Ask Regen. @ Context. / Commands").wordWrap(true)
                .showLineNumbers(false).animateLayout(false).animateElevation(false).entranceAnimation(false).enableHoverColors(false)
                .clickableSurface(false).roundedCorners(false).transparent(true).build();
        editor.setRainbowBracketsEnabled(false);
        editor.setShowCursorLineHighlight(false);
        editor.setShowSearchMatchHighlight(false);
        editor.setShowSearchNavigation(false);
        editor.setMarkdownImagePreview(false);
        editor.setContentFade(true);
        editor.onChange = this::edited;
        editor.registerPlugin(new Input());
        editor.setFileHandler(new TextAreaWidget.FileHandler() {
            @Override public boolean insert(List<?> files) { return insertEditableFiles(files); }
            @Override public boolean paste() { return pasteFiles(); }
        });
        rebuildChildren();
    }

    public AgentPrompt prompt() { return payload; }
    public boolean busy() { return reading; }
    void gallery(AgentGallery gallery) { this.gallery = gallery; }
    public void attachmentsChanged(Consumer<AgentPrompt> listener) { attachmentsChanged = Objects.requireNonNull(listener); }
    public void contextIdentity(Object identity) {
        if (Objects.equals(contextIdentity, identity)) return;
        contextIdentity = identity;
        importGeneration++;
        reading = false;
    }
    public void setPrompt(AgentPrompt value) {
        importGeneration++;
        reading = false;
        AgentPrompt next = Objects.requireNonNull(value);
        boolean mediaChanged = !payload.attachments().equals(next.attachments());
        payload = next;
        setText(next.text());
        if (mediaChanged) chips.rebuild();
    }
    public void clearPrompt() { setPrompt(AgentPrompt.EMPTY); }
    public void restoreQueuedPrompt(AgentPrompt value) {
        closeModelPicker(false);
        setPrompt(value);
        focusEditor();
    }

    public void selectFiles() {
        if (cleaned || !active || !visible || reading || pickingModel()) return;
        HostActionHandler host = ScreenManager.getInstance().hostActions();
        HostActionHandler.FileSelection selection = host.fileSelection();
        if (!selection.available()) { fileError(new IllegalStateException(selection.detail())); return; }
        if (payload.attachments().size() >= AgentPrompt.MAX_ATTACHMENTS) { fileError(new IllegalArgumentException("Attach Up To Four Files")); return; }
        long generation = importGeneration;
        reading = true;
        host.selectFiles(AgentPrompt.MAX_ATTACHMENTS - payload.attachments().size(), AgentPrompt.MAX_FILE_BYTES, AgentPrompt.MAX_BYTES - payload.size())
                .thenApplyAsync(files -> files.stream().map(AgentPrompt.Attachment::from).toList())
                .whenComplete((files, failure) -> ScreenManager.getInstance().execute(() -> finishFiles(generation, files, failure)));
    }

    @Override public boolean insertEditableFiles(List<?> files) {
        if (files == null || files.isEmpty()) return false;
        HostActionHandler host = ScreenManager.getInstance().hostActions();
        if (cleaned || !active || !visible || reading || pickingModel()) { host.releaseFiles(files); return true; }
        if (files.size() + payload.attachments().size() > AgentPrompt.MAX_ATTACHMENTS) {
            host.releaseFiles(files);
            fileError(new IllegalArgumentException("Attach Up To Four Files"));
            return true;
        }
        long generation = importGeneration;
        reading = true;
        host.readFiles(files, AgentPrompt.MAX_FILE_BYTES, AgentPrompt.MAX_BYTES - payload.size())
                .thenApplyAsync(values -> values.stream().map(AgentPrompt.Attachment::from).toList())
                .whenComplete((values, failure) -> ScreenManager.getInstance().execute(() -> finishFiles(generation, values, failure)));
        return true;
    }

    private void finishFiles(long generation, List<AgentPrompt.Attachment> files, Throwable failure) {
        if (generation != importGeneration) return;
        reading = false;
        if (cleaned || !active || !visible) return;
        if (failure != null) { fileError(failure); return; }
        if (files == null || files.isEmpty()) return;
        ArrayList<AgentPrompt.Attachment> next = new ArrayList<>(payload.attachments());
        next.addAll(files);
        try { payload = new AgentPrompt(getText(), next); }
        catch (RuntimeException invalid) { fileError(invalid); return; }
        chips.rebuild();
        attachmentsChanged.accept(payload);
        focusEditor();
    }

    private boolean pasteFiles() {
        ClipboardHandler clipboard = ScreenManager.getInstance().clipboardHandler();
        if (!clipboard.capabilities().contains(ClipboardHandler.Capability.FILE_READ)) return false;
        if (cleaned || !active || reading) return true;
        long generation = importGeneration;
        State before = editor.editableState();
        String captured;
        try { captured = Objects.requireNonNullElse(clipboard.getClipboard(), ""); }
        catch (RuntimeException unavailable) { captured = ""; }
        String text = captured;
        reading = true;
        Async<ClipboardHandler.FileContent> request;
        try { request = clipboard.readFiles(); }
        catch (RuntimeException failure) {
            reading = false;
            if (!pasteText(before, text)) fileError(failure);
            return true;
        }
        request.whenComplete((content, failure) -> ScreenManager.getInstance().execute(() -> {
            if (generation != importGeneration || cleaned || !active || !visible || !editor.isFocused()) {
                if (content != null) ScreenManager.getInstance().hostActions().releaseFiles(content.files());
                if (generation == importGeneration) reading = false;
                return;
            }
            reading = false;
            if (failure != null) {
                if (!pasteText(before, text)) fileError(failure);
                return;
            }
            if (content != null && !content.files().isEmpty()) { insertEditableFiles(content.files()); return; }
            pasteText(before, text);
        }));
        return true;
    }

    private boolean pasteText(State before, String text) {
        if (text.isEmpty()) return false;
        State now = editor.editableState();
        if (!before.value().equals(now.value()) || before.selectionStart() != now.selectionStart() || before.selectionEnd() != now.selectionEnd()) return false;
        editor.insertEditableText(text);
        return true;
    }

    private void fileError(Throwable failure) {
        String detail = failure.getMessage();
        new Notification("Attachment Unavailable", detail == null || detail.isBlank() ? "The File Could Not Be Read" : detail, Notification.Type.INFO);
    }

    private int chipsHeight() { return chips.isVisible() ? chips.getHeight() + 4 : 0; }

    public String getText() { return tokens + editor.getDocumentSnapshot().text(); }
    public char queryPrefix() { return prefix; }
    public boolean hasMentionQuery() { return queryStart >= 0 && prefix == '@'; }
    public void focusOwner(Consumer<Widget> owner) { focusOwner = Objects.requireNonNull(owner); }

    public void focusEditor() {
        if (!canBeFocused() || pickingModel()) return;
        focusRevision++;
        if (footer != null) footer.setFocused(false);
        focusedChild = editor;
        setFocused(true);
    }

    private boolean pickingModel() { return modelControls != null && modelControls.isVisible(); }
    boolean showingModelPicker() { return showingModel; }

    void openModelPicker(AgentModelPicker.Controls controls) {
        if (!canBeFocused() || pickingModel()) return;
        if (modelControls == null) {
            modelControls = controls;
            pickerChildren = List.of(controls);
            rebuildChildren();
        }
        focusRevision++;
        clearFocus();
        modelControls.open();
        focusedChild = modelControls;
        setFocused(true);
        switchBody(true);
    }

    void closeModelPicker(boolean restoreFocus) {
        if (!pickingModel()) {
            if (!restoreFocus && !body.isVisible()) showBody(false);
            return;
        }
        modelControls.hide();
        focusedChild = null;
        if (restoreFocus) focusEditor();
        else setFocused(false);
        switchBody(restoreFocus);
    }

    private void switchBody(boolean animate) {
        if (!animate || !Config.animationsEnabled || !isVisible()) {
            showBody(false);
        } else if (body.isVisible() && showingModel != pickingModel()) {
            super.setHeight(getHeight());
            body.hide();
        }
    }

    private void showBody(boolean animate) {
        boolean nextModel = pickingModel();
        if (showingModel != nextModel) fittingDraft = !nextModel;
        showingModel = nextModel;
        placed = false;
        body.show(animate);
        layout();
        if (showingModel) modelControls.revealCurrent();
    }

    public void setText(String value) {
        String next = value == null ? "" : value;
        if (next.length() > 24576) { reject(); return; }
        if (next.equals(getText())) return;
        project(next, true);
        updateQuery();
    }

    public void restoreQueuedPrompt(String value) {
        closeModelPicker(false);
        setText(value);
        focusEditor();
    }

    public void setResolver(Function<String, List<StartQueryWidget.Tag>> value) {
        resolver = value == null ? text -> List.of() : value;
        refreshTags();
    }

    private List<StartQueryWidget.Tag> resolveTags(String value) {
        List<StartQueryWidget.Tag> resolved = resolver.apply(value);
        ArrayList<StartQueryWidget.Tag> accepted = new ArrayList<>();
        if (resolved != null) {
            int previous = 0;
            for (StartQueryWidget.Tag tag : resolved.stream().filter(Objects::nonNull).sorted(Comparator.comparingInt(StartQueryWidget.Tag::start)).toList()) {
                if (tag.start() < previous || tag.start() < 0 || tag.end() <= tag.start() || tag.end() > value.length() || tag.token() == null
                        || !value.substring(tag.start(), tag.end()).equals(tag.token())) continue;
                accepted.add(tag);
                previous = tag.end();
            }
        }
        Matcher matcher = MENTION.matcher(value);
        while (matcher.find()) {
            int start = matcher.start();
            int finish = matcher.end();
            if (accepted.stream().anyMatch(tag -> start < tag.end() && finish > tag.start())) continue;
            String token = matcher.group();
            String label = token.substring(2, token.lastIndexOf('|'));
            accepted.add(new StartQueryWidget.Tag(start, finish, token, Identifier.icon("link.png"), label));
        }
        accepted.sort(Comparator.comparingInt(StartQueryWidget.Tag::start));
        return List.copyOf(accepted);
    }

    public void refreshTags() {
        if (!changing) project(getText(), false);
    }

    private void project(String value, boolean end) {
        List<StartQueryWidget.Tag> resolved = resolveTags(value);
        if (value.length() > 24576 || resolved.size() > 32) { reject(); return; }
        State state = editor.editableState();
        int start = end ? value.length() : tokens.length() + state.selectionStart();
        int finish = end ? value.length() : tokens.length() + state.selectionEnd();
        StringBuilder selected = new StringBuilder();
        StringBuilder body = new StringBuilder();
        int position = 0;
        for (StartQueryWidget.Tag tag : resolved) {
            body.append(value, position, tag.start());
            position = tag.end() < value.length() && value.charAt(tag.end()) == ' ' ? tag.end() + 1 : tag.end();
            selected.append(tag.token()).append(' ');
        }
        body.append(value, position, value.length());
        String text = body.toString();
        if (selected.length() + text.length() > 24576) { reject(); return; }
        changing = true;
        try {
            tokens = selected.toString();
            tags = resolveTags(tokens);
            chips.rebuild();
            if (!editor.getDocumentSnapshot().text().equals(text)) editor.setText(text);
            editor.setEditableSelection(Math.max(0, bodyIndex(start, resolved, value)), Math.max(0, bodyIndex(finish, resolved, value)));
        } finally {
            changing = false;
        }
        admittedText = getText();
        payload = payload.withText(admittedText);
        layout();
    }

    private void reject() {
        new Notification("Message Limit Reached", "A Message Can Hold 32 References And 24576 Characters", Notification.Type.INFO);
        if (!admittedText.equals(getText())) project(admittedText, true);
    }

    private int bodyIndex(int offset, List<StartQueryWidget.Tag> selected, String value) {
        int result = offset;
        for (StartQueryWidget.Tag tag : selected) {
            int end = tag.end() < value.length() && value.charAt(tag.end()) == ' ' ? tag.end() + 1 : tag.end();
            result -= Math.max(0, Math.min(offset, end) - tag.start());
        }
        return result;
    }

    public void footer(RowWidget value) {
        if (footer == value) return;
        if (footer != null) throw new IllegalStateException("Composer Footer Already Assigned");
        footer = Objects.requireNonNull(value);
        footer.setAnimateLayout(false);
        footer.setHeight(18);
        rebuildChildren();
        layout();
    }

    public void status(RowWidget value) {
        if (status == value) return;
        if (status != null) throw new IllegalStateException("Composer Status Already Assigned");
        status = Objects.requireNonNull(value);
        status.setAnimateLayout(false);
        status.setHeight(18);
        rebuildChildren();
        layout();
    }

    private int statusHeight() { return status != null && status.isVisible() ? 22 : 0; }

    public void context(String value, Identifier icon, String hint) {
        contexts(value == null || value.isBlank() ? List.of() : List.of(new Context("screen", value, icon, hint)));
    }

    public void contexts(List<Context> values) {
        List<Context> next = List.copyOf(values);
        if (contexts.equals(next)) return;
        contexts = next;
        chips.rebuild();
    }

    private void removeTag(StartQueryWidget.Tag tag) {
        if (tag.start() < 0 || tag.end() > tokens.length() || !tokens.substring(tag.start(), tag.end()).equals(tag.token())) return;
        int end = tag.end() < tokens.length() && tokens.charAt(tag.end()) == ' ' ? tag.end() + 1 : tag.end();
        tokens = tokens.substring(0, tag.start()) + tokens.substring(end);
        tags = resolveTags(tokens);
        chips.rebuild();
        admittedText = getText();
        payload = payload.withText(admittedText);
        changed.accept(admittedText);
        focusEditor();
    }

    public void suggestions(List<Suggestion> values) {
        completionList.admit(values);
        layout();
    }

    public boolean insertMention(String token) {
        if (token != null && tags.stream().anyMatch(tag -> token.equals(tag.token()))) { insertQuery(""); return true; }
        if (tags.size() >= 32 || token == null || getText().length() + token.length() + 1 > 24576) { reject(); return false; }
        insertQuery(token);
        return true;
    }
    public void insertCommand(String command) { if (command != null && !command.isBlank()) insertQuery(command.startsWith("/") ? command : "/" + command); }

    private void insertQuery(String value) {
        if (value == null) return;
        updateQuery();
        State state = editor.editableState();
        int cursor = cursor();
        int start = queryStart >= 0 ? queryStart : state.selectionStart();
        int end = queryStart >= 0 ? cursor : state.selectionEnd();
        String replacement = value.isEmpty() ? "" : value + " ";
        editor.replaceEditableRange(start, end, replacement, start + replacement.length(), start + replacement.length());
        focusEditor();
    }

    public int minimumHeight() {
        if (!body.isVisible()) return getHeight();
        if (showingModel) return 64;
        return Math.max(64, PAD * 2 + chipsHeight() + editor.getLineHeight() + 10 + (footer == null ? 0 : 22) + statusHeight());
    }

    public int preferredHeight(int maximum) {
        if (!body.isVisible()) return Math.min(Math.max(1, maximum), getHeight());
        if (showingModel) {
            int height = PAD * 2 + modelControls.preferredHeight(Math.max(1, getWidth() - PAD * 2));
            return Math.min(Math.max(1, maximum), Math.max(64, height));
        }
        return draftPreferredHeight(maximum);
    }

    private int draftPreferredHeight(int maximum) {
        int lines = Math.clamp((editor.getTotalContentHeight() + editor.getLineHeight() - 1) / Math.max(1, editor.getLineHeight()), 1, 4);
        int height = Math.max(64, PAD * 2 + chipsHeight() + lines * editor.getLineHeight() + 10 + (footer == null ? 0 : 22) + statusHeight()) + completionList.preferredHeight();
        return Math.max(1, Math.min(Math.max(1, maximum), Math.max(64, height)));
    }

    private void edited(String value) {
        if (changing) return;
        refreshTags();
        updateQuery();
        changed.accept(getText());
    }

    private int cursor() {
        return editor.getDocumentSnapshot().offset(editor.getCursorLine(), editor.getCursorCol());
    }

    private void updateQuery() {
        String value = editor.getDocumentSnapshot().text();
        int cursor = Math.min(cursor(), value.length());
        int start = cursor;
        while (start > 0 && !Character.isWhitespace(value.charAt(start - 1))) start--;
        char nextPrefix = start < cursor ? value.charAt(start) : 0;
        boolean active = (nextPrefix == '@' || nextPrefix == '/') && !editor.hasActiveSelection();
        int nextStart = active ? start : -1;
        String next = active ? value.substring(start + 1, cursor) : "";
        if (queryStart == nextStart && prefix == (active ? nextPrefix : 0) && query.equals(next)) return;
        queryStart = nextStart;
        prefix = active ? nextPrefix : 0;
        query = next;
        completionList.chosen = 0;
        if (!active) completionList.admit(List.of());
        queryChanged.accept(next);
    }

    private void rebuildChildren() {
        ArrayList<Widget> next = new ArrayList<>();
        next.add(editor);
        next.add(completionList);
        next.add(chips);
        if (footer != null) next.add(footer);
        if (status != null) next.add(status);
        draftChildren = List.copyOf(next);
        next.addAll(pickerChildren);
        children = List.copyOf(next);
    }

    private void layout() {
        if (editor == null) return;
        body.setPosition(getX(), getY());
        body.setSize(getWidth(), getHeight());
        if (showingModel) {
            modelControls.place(getX() + PAD, getY() + PAD, Math.max(1, getWidth() - PAD * 2), Math.max(1, getHeight() - PAD * 2));
            return;
        }
        long generation = ++placementGeneration;
        int x = getX();
        int outerWidth = getWidth();
        int height = getHeight();
        int targetHeight = getTargetHeight();
        if (fittingDraft) {
            targetHeight = draftPreferredHeight(targetHeight);
            height = Math.min(height, targetHeight);
            fittingDraft = height != getHeight() || targetHeight != getHeight();
        }
        int y = getY() + getHeight() - height;
        int contentHeight = editor.getTotalContentHeight();
        int lineHeight = editor.getLineHeight();
        long metrics = TextRenderer.metricsRevision();
        long revision = chipRevision;
        int retainedHeight = completionList.retainedHeight();
        int preferredHeight = completionList.preferredHeight();
        boolean chipsVisible = chips.isVisible();
        RowWidget currentFooter = footer;
        RowWidget currentStatus = status;
        boolean footerVisible = currentFooter != null && currentFooter.isVisible();
        boolean statusVisible = currentStatus != null && currentStatus.isVisible();
        if (placed && placedX == x && placedY == y && placedWidth == outerWidth && placedHeight == height
                && placedTargetHeight == targetHeight && placedContentHeight == contentHeight && placedLineHeight == lineHeight
                && placedMetrics == metrics && placedChipRevision == revision && placedChipsVisible == chipsVisible
                && placedRetainedHeight == retainedHeight && placedPreferredHeight == preferredHeight
                && placedFooter == currentFooter && placedStatus == currentStatus
                && placedFooterVisible == footerVisible && placedStatusVisible == statusVisible
                && editorLayout == editor.layoutRevision() && editorPlacement == editor.placementRevision()
                && completionsLayout == completionList.layoutRevision() && completionsPlacement == completionList.placementRevision()
                && chipsLayout == chips.layoutRevision() && chipsPlacement == chips.placementRevision()
                && chips.placementCurrent()
                && (currentFooter == null || footerLayout == currentFooter.layoutRevision() && footerPlacement == currentFooter.placementRevision())
                && (currentStatus == null || statusLayout == currentStatus.layoutRevision() && statusPlacement == currentStatus.placementRevision())) return;
        placed = false;
        int width = Math.max(1, outerWidth - PAD * 2);
        int top = y + PAD;
        chips.setPosition(getX() + PAD, top);
        if (generation != placementGeneration) return;
        chips.setWidth(width);
        if (generation != placementGeneration) return;
        chips.position(generation);
        if (generation != placementGeneration) return;
        top += chipsHeight();
        int footerHeight = (footer == null ? 0 : 22) + statusHeight();
        int available = Math.max(1, y + height - PAD - footerHeight - top);
        int lines = Math.clamp((contentHeight + lineHeight - 1) / Math.max(1, lineHeight), 1, 4);
        int editorHeight = lines * lineHeight + 10;
        int baseHeight = Math.max(64, PAD * 2 + chipsHeight() + editorHeight + footerHeight);
        int suggestionHeight = Math.min(completionList.retainedHeight(), Math.max(0, height - baseHeight));
        int targetAvailable = Math.max(1, targetHeight - PAD * 2 - chipsHeight() - footerHeight);
        int targetSuggestions = Math.min(completionList.preferredHeight(), Math.max(0, targetHeight - baseHeight));
        completionList.setPosition(getX() + PAD, top);
        if (generation != placementGeneration) return;
        completionList.setWidth(width);
        if (generation != placementGeneration) return;
        completionList.setHeight(suggestionHeight);
        if (generation != placementGeneration) return;
        completionList.setVisible(suggestionHeight > 0);
        if (generation != placementGeneration) return;
        top += suggestionHeight;
        editor.setPosition(getX() + PAD - 4, top);
        if (generation != placementGeneration) return;
        editor.setWidth(width + 8);
        if (generation != placementGeneration) return;
        editor.setHeight(Math.max(1, available - suggestionHeight));
        if (generation != placementGeneration) return;
        editor.setScrollViewportHeight(Math.max(1, targetAvailable - targetSuggestions));
        if (generation != placementGeneration) return;
        if (status != null) {
            status.setPosition(getX() + PAD, y + height - PAD - (footer == null ? 0 : 22) - 18);
            if (generation != placementGeneration) return;
            status.setWidth(width);
            if (generation != placementGeneration) return;
        }
        if (footer != null) {
            footer.setPosition(getX() + PAD, y + height - PAD - 18);
            if (generation != placementGeneration) return;
            footer.setWidth(width);
            if (generation != placementGeneration) return;
            footer.setHeight(18);
            if (generation != placementGeneration) return;
        }
        placedX = x;
        placedY = y;
        placedWidth = outerWidth;
        placedHeight = height;
        placedTargetHeight = targetHeight;
        placedContentHeight = contentHeight;
        placedLineHeight = lineHeight;
        placedMetrics = metrics;
        placedChipRevision = revision;
        placedChipsVisible = chipsVisible;
        placedRetainedHeight = retainedHeight;
        placedPreferredHeight = preferredHeight;
        placedFooter = currentFooter;
        placedStatus = currentStatus;
        placedFooterVisible = footerVisible;
        placedStatusVisible = statusVisible;
        editorLayout = editor.layoutRevision();
        editorPlacement = editor.placementRevision();
        completionsLayout = completionList.layoutRevision();
        completionsPlacement = completionList.placementRevision();
        chipsLayout = chips.layoutRevision();
        chipsPlacement = chips.placementRevision();
        footerLayout = currentFooter == null ? 0 : currentFooter.layoutRevision();
        footerPlacement = currentFooter == null ? 0 : currentFooter.placementRevision();
        statusLayout = currentStatus == null ? 0 : currentStatus.layoutRevision();
        statusPlacement = currentStatus == null ? 0 : currentStatus.placementRevision();
        placed = true;
    }

    @Override protected void drawContent(IDrawContext context, int mouseX, int mouseY) {
        context.pushScissorState();
        try {
            context.enableScissor(getX(), getY(), getX() + getWidth(), getY() + getHeight());
            body.submitPrepared(context, mouseX, mouseY, 0f);
            float fade = 1f - body.alpha();
            if (fade > 0f && getWidth() > 2 && getHeight() > 2) context.fill(getX() + 1, getY() + 1, getX() + getWidth() - 1,
                    getY() + getHeight() - 1, applyAlpha(bgColor, fade));
        } finally {
            context.popScissorState();
        }
    }

    @Override public void tick() {
        super.tick();
        if (cleaned) return;
        anchor();
        if (!body.isVisible() && !body.exiting()) showBody(Config.animationsEnabled);
        layout();
        if (pickingModel()) return;
        editor.tick();
        completionList.tick();
        if (footer != null) footer.tick();
        if (status != null) status.tick();
        chips.tick();
        updateQuery();
    }

    @Override public List<Widget> getChildWidgets() { return children; }
    private List<Widget> shownChildren() { return body.isVisible() ? bodyChildren() : List.of(); }
    private List<Widget> bodyChildren() { return showingModel ? pickerChildren : draftChildren; }
    @Override public List<Widget> getPaintChildren() { return paintChildren; }
    @Override public List<Widget> getHoverChildren() { return shownChildren(); }
    @Override public List<Widget> getOverlayChildren() { return shownChildren(); }
    @Override public List<Widget> getCollaborationChildren() { return shownChildren(); }
    @Override public Widget getFocusedDescendant() {
        if (!isFocused()) return null;
        if (pickingModel()) return modelControls.getFocusedDescendant();
        return focusedChild == footer && footer != null ? footer.getFocusedDescendant() : editor;
    }
    @Override public boolean canBeFocused() { return active && visible && !cleaned; }
    @Override public boolean isFocused() {
        return canBeFocused() && super.isFocused() && (pickingModel() ? modelControls.isFocused() : editor != null && (editor.isFocused() || footer != null && footer.isFocused()));
    }
    @Override public void setFocused(boolean value) {
        super.setFocused(value);
        if (focusOwner != null) focusOwner.accept(value ? this : null);
    }
    @Override public boolean focusChanged(ReFocusEvent event) {
        boolean changed = super.focusChanged(event);
        if (event.focused() && editor != null) {
            if (pickingModel()) modelControls.setFocused(true);
            else if (focusedChild == footer && footer != null) footer.setFocused(true);
            else {
                focusedChild = editor;
                editor.setFocused(true);
            }
        }
        return changed;
    }
    @Override public void clearFocus() {
        if (editor == null) return;
        editor.setFocused(false);
        if (footer != null) footer.setFocused(false);
        if (modelControls != null) modelControls.setFocused(false);
        focusedChild = null;
    }
    private void anchor() {
        if (anchored) super.setY(bottom - getHeight());
        float offset = anchored && Config.animationsEnabled ? getHeight() - animatedHeight : 0f;
        setRenderPositionAdjustment(0f, offset);
        if (footer != null) footer.setRenderPositionAdjustment(0f, -offset);
        if (status != null) status.setRenderPositionAdjustment(0f, -offset);
    }

    @Override public void setPosition(int x, int y) {
        super.setPosition(x, y);
        bottom = y + getHeight();
        anchored = true;
        anchor();
        layout();
    }
    @Override public void setWidth(int value) {
        targetWidth = animatedWidth = value;
        if (width != value) {
            width = value;
            recomputeRelativeScissor();
            markLayoutChanged();
        }
        layout();
    }
    @Override public void setHeight(int value) { super.setHeight(value); anchor(); layout(); }
    @Override public void snapLayout() { super.snapLayout(); anchor(); layout(); }
    @Override public void setSize(int width, int height) { setWidth(width); setHeight(height); }
    @Override public void setVisible(boolean value) {
        boolean hidden = isVisible() && !value;
        super.setVisible(value);
        if (!value && editor != null) {
            setFocused(false);
            if (hidden && !body.isVisible()) showBody(false);
        }
    }
    @Override public void setActive(boolean value) {
        super.setActive(value);
        if (editor != null) {
            chips.setActive(value);
            editor.setActive(value);
            editor.setReadOnly(!value);
            if (!value) setFocused(false);
        }
    }

    @Override public State editableState() { return editor.editableState(); }
    @Override public void replaceEditableRange(int start, int end, String value, int selectionStart, int selectionEnd) {
        editor.replaceEditableRange(start, end, value, selectionStart, selectionEnd);
        updateQuery();
    }
    @Override public void setEditableSelection(int start, int end) { editor.setEditableSelection(start, end); updateQuery(); }
    @Override public void deleteEditableBackward() { if (!removeMention()) editor.deleteEditableBackward(); updateQuery(); }
    @Override public void deleteEditableForward() { editor.deleteEditableForward(); updateQuery(); }
    @Override public void insertEditableLineBreak() { editor.insertEditableLineBreak(); updateQuery(); }
    @Override public int getContentHeight() { return editor.getTotalContentHeight(); }
    @Override public int getVisibleHeight() { return Math.max(0, editor.getHeight() - 10); }
    @Override public float getScrollOffset() { return editor.getTargetScrollOffsetY(); }
    @Override public void setScrollOffset(float value) { editor.setTargetScrollOffsetY(value); }
    @Override public boolean canScroll() { return editor.getMaxScrollOffsetY() > 0; }

    @Override public boolean keyPressed(ReKeyEvent event) {
        if (!isFocused()) return false;
        if (pickingModel()) return modelControls.keyPressed(event.retarget(modelControls));
        return focusedChild == footer && footer != null ? footer.keyPressed(event.retarget(footer)) : editor.keyPressed(event.retarget(editor));
    }
    @Override public boolean keyReleased(ReKeyEvent event) {
        if (!isFocused()) return false;
        if (pickingModel()) return modelControls.keyReleased(event.retarget(modelControls));
        return focusedChild == footer && footer != null ? footer.keyReleased(event.retarget(footer)) : editor.keyReleased(event.retarget(editor));
    }
    @Override public boolean textInput(ReTextInputEvent event) {
        if (!isFocused()) return false;
        if (pickingModel()) return modelControls.textInput(event.retarget(modelControls));
        return focusedChild == footer && footer != null ? footer.textInput(event.retarget(footer)) : editor.textInput(event.retarget(editor));
    }
    @Override public boolean mouseClicked(ReMouseEvent event) {
        if (!visible || !active || !isMouseOver(event.x(), event.y())) return false;
        if (!body.isVisible()) return event.finish(true);
        layout();
        ReMouseEvent local = body.local(event);
        if (pickingModel()) {
            if (!isFocused()) setFocused(true);
            modelControls.mouseClicked(local.retarget(modelControls, local.x(), local.y()));
            return event.finish(true);
        }
        if (chips.isVisible() && chips.mouseClicked(local.retarget(chips, local.x(), local.y()))) return event.finish(true);
        if (status != null && status.isVisible() && status.mouseClicked(local.retarget(status, local.x(), local.y()))) { focusEditor(); return event.finish(true); }
        long beforeFocus = focusRevision;
        if (footer != null && footer.mouseClicked(local.retarget(footer, local.x(), local.y()))) {
            if (pickingModel()) { footer.setFocused(false); return event.finish(true); }
            if (beforeFocus != focusRevision) {
                footer.setFocused(false);
                focusedChild = editor;
                editor.setFocused(true);
                return event.finish(true);
            }
            editor.setFocused(false);
            focusedChild = footer;
            super.setFocused(true);
            footer.setFocused(true);
            return event.finish(true);
        }
        if (completionList.mouseClicked(local.retarget(completionList, local.x(), local.y()))) return event.finish(true);
        focusEditor();
        editor.mouseClicked(local.retarget(editor, local.x(), local.y()));
        return event.finish(true);
    }
    @Override public boolean mouseReleased(ReMouseEvent event) {
        if (!body.isVisible()) return false;
        event = body.local(event);
        if (pickingModel()) return modelControls.mouseReleased(event.retarget(modelControls, event.x(), event.y()));
        if (editor.mouseReleased(event.retarget(editor, event.x(), event.y()))) return true;
        return footer != null && footer.mouseReleased(event.retarget(footer, event.x(), event.y()));
    }
    @Override public boolean mouseDragged(ReMouseEvent event) {
        if (!body.isVisible()) return false;
        event = body.local(event);
        if (pickingModel()) return modelControls.mouseDragged(event.retarget(modelControls, event.x(), event.y(), event.deltaX(), event.deltaY()));
        if (editor.isFocused() && editor.mouseDragged(event.retarget(editor, event.x(), event.y()))) return true;
        return footer != null && footer.mouseDragged(event.retarget(footer, event.x(), event.y()));
    }
    @Override public boolean mouseScrolled(ReScrollEvent event) {
        if (!visible || !active) return false;
        if (!body.isVisible()) return event.finish(isMouseOver(event.x(), event.y()));
        ReScrollEvent local = body.local(event);
        if (pickingModel()) return event.finish(modelControls.mouseScrolled(local.retarget(modelControls, local.x(), local.y())));
        return event.finish(completionList.mouseScrolled(local) || footer != null && footer.mouseScrolled(local)
                || status != null && status.isVisible() && status.mouseScrolled(local) || editor.mouseScrolled(local) || local.isConsumed());
    }
    @Override public void mouseMoved(ReMouseEvent event) {
        if (!body.isVisible() || pickingModel()) return;
        event = body.local(event);
        editor.mouseMoved(event.retarget(editor, event.x(), event.y()));
        if (footer != null) footer.mouseMoved(event.retarget(footer, event.x(), event.y()));
    }
    @Override public void renderHintOverlay(IDrawContext context) {
        for (Widget widget : shownChildren()) if (widget instanceof AnimatedWidget animated && widget.isVisible()) animated.renderHintOverlay(context);
    }
    @Override public void cleanup() {
        if (cleaned) return;
        cleaned = true;
        importGeneration++;
        reading = false;
        payload = AgentPrompt.EMPTY;
        setFocused(false);
        editor.setReadOnly(true);
        for (Widget child : children) WidgetCleanup.cleanup(child);
        completionList.clear();
    }

    private boolean removeMention() {
        State state = editor.editableState();
        if (tags.isEmpty() || state.selectionStart() != 0 || state.selectionEnd() != 0) return false;
        removeTag(tags.getLast());
        return true;
    }

    private record ChipPlacement(IconButton chip, String label, long layout, long placement) {}

    private final class Body extends AnimatedWidget {
        private Body() {
            super(0, 0, 280, 64, "");
            transparent = true;
            autoSetHovered = false;
            setEnableHoverColors(false);
            setAnimateLayout(false);
            setAnimateElevation(false);
            setCollaborationEnabled(false);
            setEntranceAnimationType(EntranceAnimationType.CENTER_LIFT);
            setAnimatePresence(true);
            entranceAnimationStrength = .3f;
            entranceAnimationSpeed = 1.45f;
            entranceAnimationEnabled = false;
        }

        private void hide() {
            if (!entranceAnimationEnabled) {
                entranceAnimationEnabled = true;
                startPresenceExit();
            }
            setVisible(false);
        }

        private void show(boolean animate) {
            entranceAnimationEnabled = animate;
            if (animate) restartEntranceAnimation();
            setVisible(true);
        }

        private boolean exiting() { return paintsWhenHidden(); }
        private float alpha() { return getEntranceAlpha(); }

        private ReMouseEvent local(ReMouseEvent event) {
            return event.retarget(AgentComposer.this, contentPointerX(event.x()), contentPointerY(event.y()));
        }

        private ReScrollEvent local(ReScrollEvent event) {
            return event.retarget(AgentComposer.this, contentPointerX(event.x()), contentPointerY(event.y()));
        }

        @Override protected void prepareChildren(IDrawContext context, int mouseX, int mouseY, float delta) {
            List<Widget> content = bodyChildren();
            commitPaintChildren(content);
            int x = isVisible() ? (int) Math.floor(contentPointerX(mouseX)) : -9999;
            int y = isVisible() ? (int) Math.floor(contentPointerY(mouseY)) : -9999;
            for (Widget child : content) {
                child.advanceOwner(paintOwner(), this, context, x, y, delta);
            }
        }

        @Override protected void drawContent(IDrawContext context, int mouseX, int mouseY) {
            context.pushImageOpacity(1f);
            try {
                if (showingModel) {
                    modelControls.submitPrepared(context, mouseX, mouseY, 0f);
                    return;
                }
                chips.submitPrepared(context, mouseX, mouseY, 0f);
                editor.submitPrepared(context, mouseX, mouseY, 0f);
                completionList.submitPrepared(context, mouseX, mouseY, 0f);
                if (footer != null) footer.submitPrepared(context, mouseX, mouseY, 0f);
                if (status != null) status.submitPrepared(context, mouseX, mouseY, 0f);
            } finally {
                context.popImageOpacity();
            }
        }
    }

    private final class Chips extends AnimatedWidget implements WidgetComposite, WidgetCleanup {
        private final Map<Object, IconButton> buttons = new LinkedHashMap<>();
        private List<Widget> children = List.of();
        private List<ChipPlacement> placements = List.of();
        private Chips() {
            super(0, 0, 280, 0, "");
            transparent = true;
            roundedCorners = false;
            entranceAnimationEnabled = false;
            setAnimateLayout(false);
            setAnimateElevation(false);
            setEnableHoverColors(false);
            setVisible(false);
        }
        private void rebuild() {
            placements = List.of();
            Map<Object, IconButton> next = new LinkedHashMap<>();
            for (Context value : contexts) {
                String key = "context:" + value.key();
                IconButton chip = reuse(key, value.label(), value.icon(), null);
                chip.setHint(value.hint() == null || value.hint().isBlank() ? "Current Screen" : "Current Screen\n" + value.hint());
                next.put(key, chip);
            }
            for (StartQueryWidget.Tag tag : tags) {
                String label = tag.token().length() > 3 && tag.token().contains("|") ? tag.token().substring(2, tag.token().lastIndexOf('|')) : tag.token();
                IconButton chip = reuse("tag:" + tag.token(), label, tag.icon() == null ? Identifier.icon("link.png") : tag.icon(), () -> removeTag(tag));
                chip.setHint((tag.hint() == null || tag.hint().isBlank() ? label : tag.hint()) + "\nClick To Remove");
                next.put("tag:" + tag.token(), chip);
            }
            for (AgentPrompt.Attachment file : payload.attachments()) {
                Object key = file;
                boolean fresh = !buttons.containsKey(key);
                boolean preview = file.image() && gallery != null;
                IconButton chip = reuse(key, file.name(), Identifier.icon(file.image() ? "image.png" : "file.png"), preview
                        ? () -> gallery.open(file.name(), file.mimeType(), () -> Async.supplyAsync(() -> Base64.getDecoder().decode(file.data())),
                                () -> !cleaned && active && buttons.containsKey(file))
                        : () -> removeAttachment(file));
                if (preview) chip.setOnRightClick(event -> removeAttachment(file));
                chip.setHint(file.name() + " · " + ((file.size() + 1023) / 1024) + " KiB\n" + file.mimeType()
                        + (preview ? "\nClick To Preview · Right Click To Remove" : "\nClick To Remove"));
                if (fresh) thumbnail(file, chip);
                next.put(key, chip);
            }
            buttons.forEach((key, chip) -> { if (!next.containsKey(key)) WidgetCleanup.cleanup(chip); });
            buttons.clear();
            buttons.putAll(next);
            children = List.copyOf(buttons.values());
            setVisible(!buttons.isEmpty());
            chipRevision++;
            AgentComposer.this.layout();
        }
        private IconButton reuse(Object key, String label, Identifier icon, Runnable remove) {
            IconButton chip = buttons.get(key);
            if (chip == null) {
                chip = new IconButton.Builder().label(label).iconSize(16).size(TextRenderer.cachedWidth(label) + 22, 18)
                        .animateLayout(false).animateElevation(false).entranceAnimation(false).roundedCorners(false).build();
                chip.setIcon(icon);
                chip.setCollaborationEnabled(false);
            } else {
                if (!chip.getMessage().equals(label)) chip.setMessage(label);
                if (!(key instanceof AgentPrompt.Attachment) && !Objects.equals(chip.getIconId(), icon)) chip.setIcon(icon);
            }
            chip.setOnClick(remove);
            chip.setClickableSurface(remove != null);
            chip.setCursorHoverReactive(remove != null);
            return chip;
        }
        private void thumbnail(AgentPrompt.Attachment file, IconButton chip) {
            if (!List.of("image/png", "image/jpeg", "image/webp", "image/gif").contains(file.mimeType())) return;
            HostActionHandler host = ScreenManager.getInstance().hostActions();
            Async.supplyAsync(() -> {
                host.resizeImageAsPng("data:" + file.mimeType() + ";base64," + file.data(), 32, 32, image -> ScreenManager.getInstance().execute(() -> {
                    if (cleaned || image == null || image.isBlank() || buttons.get(file) != chip) return;
                    Identifier icon = ScreenManager.getInstance().imageAssets().registerRemoteImage(image);
                    if (icon != null) chip.setGeneratedIcon(icon);
                }));
                return null;
            });
        }
        private boolean placementCurrent() {
            if (placements.size() != children.size()) return false;
            for (int index = 0; index < placements.size(); index++) {
                ChipPlacement placement = placements.get(index);
                IconButton chip = placement.chip();
                if (children.get(index) != chip || !Objects.equals(placement.label(), chip.getMessage())
                        || placement.layout() != chip.layoutRevision() || placement.placement() != chip.placementRevision()) return false;
            }
            return true;
        }
        private void position(long generation) {
            ArrayList<ChipPlacement> next = new ArrayList<>(children.size());
            int width = Math.max(1, getWidth());
            int x = getX();
            int y = getY();
            int lines = buttons.isEmpty() ? 0 : 1;
            for (IconButton chip : buttons.values()) {
                String label = chip.getMessage();
                int chipWidth = Math.min(width, TextRenderer.cachedWidth(label) + 22);
                if (x > getX() && x + chipWidth > getX() + width) { x = getX(); y += 22; lines++; }
                chip.setPosition(x, y);
                if (generation != placementGeneration) return;
                chip.setWidth(chipWidth);
                if (generation != placementGeneration) return;
                chip.setHeight(18);
                if (generation != placementGeneration) return;
                next.add(new ChipPlacement(chip, label, chip.layoutRevision(), chip.placementRevision()));
                x += chipWidth + 4;
            }
            int height = lines == 0 ? 0 : lines * 22 - 4;
            if (getHeight() != height) setHeight(height);
            if (generation != placementGeneration) return;
            placements = List.copyOf(next);
        }
        @Override protected void drawContent(IDrawContext context, int mouseX, int mouseY) {
            for (IconButton chip : buttons.values()) chip.render(context, mouseX, mouseY, 0);
        }
        @Override public void tick() {
            super.tick();
            for (IconButton chip : buttons.values()) chip.tick();
        }
        @Override public void setActive(boolean value) {
            super.setActive(value);
            if (buttons != null) for (IconButton chip : buttons.values()) chip.setActive(value);
        }
        @Override public List<Widget> getChildWidgets() { return children; }
        @Override public boolean mouseClicked(ReMouseEvent event) {
            if (!visible || !active || !isMouseOver(event.x(), event.y())) return false;
            for (IconButton chip : new ArrayList<>(buttons.values())) if (chip.isMouseOver(event.x(), event.y()) && chip.mouseClicked(event.retarget(chip, event.x(), event.y()))) return event.finish(true);
            return false;
        }
        @Override public void cleanup() {
            buttons.values().forEach(button -> WidgetCleanup.cleanup(button));
            buttons.clear();
            children = List.of();
            placements = List.of();
        }
    }

    private void removeAttachment(AgentPrompt.Attachment file) {
        ArrayList<AgentPrompt.Attachment> next = new ArrayList<>(payload.attachments());
        if (!next.remove(file)) return;
        payload = new AgentPrompt(getText(), next);
        importGeneration++;
        reading = false;
        chips.rebuild();
        attachmentsChanged.accept(payload);
        focusEditor();
    }

    private final class Input implements EditorPlugin {
        @Override public void onDocumentChanged(EditorDocumentSnapshot document) { if (editor != null && !changing) updateQuery(); }
        @Override public void onCursorMoved(int line, int column) { if (!changing) updateQuery(); }
        @Override public boolean keyPressed(ReKeyEvent event) {
            if (!editor.isFocused() || !active || !visible) return false;
            ReKey key = event.key();
            if (queryStart >= 0 && completionList.accepting && !completionList.rows.isEmpty()) {
                if (key == ReKey.UP || key == ReKey.DOWN) {
                    completionList.move(key == ReKey.UP ? -1 : 1);
                    return event.finish(true);
                }
                if (key == ReKey.TAB || (key == ReKey.ENTER || key == ReKey.KP_ENTER) && !event.modifiers().shift()) {
                    completionList.accept();
                    return event.finish(true);
                }
                if (key == ReKey.ESCAPE) {
                    completionList.admit(List.of());
                    return event.finish(true);
                }
            }
            if ((key == ReKey.ENTER || key == ReKey.KP_ENTER) && !event.modifiers().shift()) {
                submit.accept(event.modifiers().control());
                return event.finish(true);
            }
            return key == ReKey.BACKSPACE && !event.modifiers().shift() && !event.modifiers().control() && removeMention() && event.finish(true);
        }
    }

    private final class Completions extends AnimatedWidget implements WidgetComposite, IControlledScroll, WidgetCleanup {
        private final Map<String, Completion> rows = new LinkedHashMap<>();
        private final ScrollController scroll = new ScrollController();
        private List<Widget> children = List.of();
        private int chosen;
        private boolean accepting;
        private Completions() {
            super(0, 0, 280, 0, "");
            transparent = true;
            roundedCorners = false;
            entranceAnimationEnabled = false;
            setAnimateLayout(false);
            setAnimateElevation(false);
            setEnableHoverColors(false);
        }
        private int retainedHeight() { return rows.isEmpty() ? 0 : Math.min(4, rows.size()) * (ROW_HEIGHT + ROW_GAP) - ROW_GAP + 8; }
        private int preferredHeight() { return accepting ? retainedHeight() : 0; }
        private void admit(List<Suggestion> suggestions) {
            accepting = suggestions != null && !suggestions.isEmpty();
            if (!accepting && !rows.isEmpty() && getHeight() > 0) return;
            LinkedHashMap<String, Completion> next = new LinkedHashMap<>();
            if (suggestions != null) for (Suggestion suggestion : suggestions) {
                if (suggestion == null || next.containsKey(suggestion.id())) continue;
                if (next.size() >= 8) break;
                Completion row = rows.get(suggestion.id());
                if (row == null) row = new Completion(suggestion);
                else row.bind(suggestion);
                next.put(suggestion.id(), row);
            }
            if (!new ArrayList<>(rows.keySet()).equals(new ArrayList<>(next.keySet()))) {
                rows.forEach((id, row) -> { if (!next.containsKey(id)) row.cleanup(); });
                rows.clear();
                rows.putAll(next);
                children = List.copyOf(rows.values());
                chosen = Math.clamp(chosen, 0, Math.max(0, rows.size() - 1));
            }
            scroll.setExtent(rows.size() * (ROW_HEIGHT + ROW_GAP) - (rows.isEmpty() ? 0 : ROW_GAP) + 8, getHeight());
            position();
        }
        private void clear() {
            accepting = false;
            rows.values().forEach(row -> row.cleanup());
            rows.clear();
            children = List.of();
        }
        private void move(int direction) {
            chosen = Math.floorMod(chosen + direction, rows.size());
            int y = 4 + chosen * (ROW_HEIGHT + ROW_GAP);
            if (y < scroll.target()) scroll.setTarget(y);
            else if (y + ROW_HEIGHT > scroll.target() + getHeight()) scroll.setTarget(y + ROW_HEIGHT - getHeight());
            position();
        }
        private void accept() {
            if (!accepting || rows.isEmpty()) return;
            Completion row = new ArrayList<>(rows.values()).get(Math.clamp(chosen, 0, rows.size() - 1));
            choose.accept(row.value.id());
            focusEditor();
        }
        private void position() {
            scroll.setExtent(rows.size() * (ROW_HEIGHT + ROW_GAP) - (rows.isEmpty() ? 0 : ROW_GAP) + 8, getHeight());
            int index = 0;
            for (Completion row : rows.values()) {
                float y = getY() + 4 + index * (ROW_HEIGHT + ROW_GAP) - scroll.offset();
                row.setPosition(getX() + 1, Math.round(y));
                row.setRenderPositionAdjustment(0f, y - Math.round(y));
                row.setWidth(Math.max(1, getWidth() - 2));
                row.setActive(accepting && active);
                row.selected = index++ == chosen;
            }
        }
        @Override protected void drawContent(IDrawContext context, int mouseX, int mouseY) {
            position();
            context.pushScissorState();
            try {
                context.enableScissor(getX(), getY(), getX() + getWidth(), getY() + getHeight());
                int background = ThemeManager.getColor(ThemeColor.inClickableBackground);
                FadeMask mask = new FadeMask(getX(), getY(), getWidth(), getHeight(), 0, 0, 6, 6, 0, 0, scroll.startFade(6), scroll.endFade(6), background);
                context.renderFaded(mask, () -> { for (Completion row : rows.values()) row.render(context, mouseX, mouseY, 0); });
            } finally {
                context.popScissorState();
            }
        }
        @Override public void tick() {
            super.tick();
            scroll.tick(Config.animationsEnabled, Config.globalScrollSpeed, Config.deltaTime);
            if (!accepting && getHeight() == 0 && !rows.isEmpty()) clear();
            for (Completion row : rows.values()) row.tick();
        }
        @Override public List<Widget> getChildWidgets() { return children; }
        @Override public ScrollController scrollController() { return scroll; }
        @Override public boolean mouseScrolled(ReScrollEvent event) {
            if (!visible || !accepting || !isMouseOver(event.x(), event.y()) || !scroll.canScroll()) return false;
            if (event.isDirect()) {
                DirectScroll.Result result = DirectScroll.apply(scroll.target(), event.verticalAmount(), scroll.maximum());
                scroll.snap(result.offset());
                position();
                return event.finish(result.changed());
            }
            scroll.move((float) -event.verticalAmount() * (ROW_HEIGHT + ROW_GAP));
            position();
            return event.finish(true);
        }
        @Override public boolean mouseClicked(ReMouseEvent event) {
            if (!visible || !accepting || !isMouseOver(event.x(), event.y())) return false;
            for (Completion row : rows.values()) if (row.mouseClicked(event.retarget(row, event.x(), event.y()))) return true;
            return event.finish(true);
        }
        @Override public void cleanup() { clear(); }
    }

    private final class Completion extends IconButton {
        private Suggestion value;
        private Completion(Suggestion value) {
            super(0, 0, 280, 18, "", (Identifier) null);
            iconSize = 14;
            iconPadding = 6;
            entranceAnimationEnabled = false;
            roundedCorners = false;
            selectable = true;
            setAnimateLayout(false);
            setAnimateElevation(false);
            action = () -> { choose.accept(this.value.id()); focusEditor(); };
            bind(value);
        }
        private void bind(Suggestion value) {
            if (value.equals(this.value)) return;
            this.value = value;
            setMessage(value.label());
            setIcon(value.icon());
            setHint(value.detail());
        }
    }
}
