package redxax.oxy.remotely.flow.ui;

import com.google.gson.JsonObject;
import redxax.oxy.remotely.flow.data.ReSyncResourceDragPayload;
import redxax.oxy.remotely.flow.ui.studio.StudioPanel;
import redxax.oxy.remotely.flow.ui.studio.StudioScreen;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.input.ReKeyEvent;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.platform.input.ReTextInputEvent;
import restudio.rescreen.render.Render;
import restudio.rescreen.theme.ThemeColor;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.Widget;
import restudio.rescreen.ui.rescreen.Container;
import restudio.rescreen.ui.rescreen.PanelContent;
import restudio.rescreen.ui.rescreen.layout.FreeLayout;
import restudio.rescreen.ui.widgets.AnimatedButton;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.ui.widgets.TabSwitchWidget;
import restudio.rescreen.ui.widgets.TextInputWidget;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class ChatDesignerScreen extends FocusedJsonResourceDesignerScreen {
    private static final List<String> PREVIEW_MODES = List.of("Public", "Private", "Mention");
    private static final List<String> RULE_ACTIONS = List.of("none", "block", "replace", "flow", "redirect");
    private static final List<String> LEGACY_RULE_ACTIONS = List.of("none", "block", "replace", "flow", "redirect", "channel");
    private static final int PANEL_GAP = 12;
    private static final int PREVIEW_PADDING = 12;
    private static final int CONTROL_HEIGHT = 22;
    private static final int CONTROL_GAP = 6;
    private static final int ACTIONS_WIDTH = 182;
    private static final int MAX_PREVIEW_WIDTH = 760;
    private static final int MAX_PREVIEW_HEIGHT = 400;
    private static final int SEND_WIDTH = 54;

    private StudioPanel standaloneInspector;
    private List<AnimatedWidget> chatHeaderActions;
    private Container preview;
    private AnimatedButton previewTitle;
    private TabSwitchWidget previewTabs;
    private AnimatedButton samplesButton;
    private AnimatedButton guideButton;
    private ChatPreviewWidget previewWidget;
    private TextInputWidget composer;
    private AnimatedButton sendButton;
    private PopupWidget previewPopup;
    private TabSwitchWidget popupTabs;
    private ChatPreviewWidget popupMessages;
    private long previewVersion = Long.MIN_VALUE;
    private String sampleSender = "Steve";
    private String sampleReceiver = "Alex";
    private String sampleMessage = "Hello @Alex";

    public ChatDesignerScreen(StudioScreen owner, String resourceId, JsonObject resource, String serverId, Object parent) {
        super(owner, ReSyncResourceDragPayload.CHAT, resourceId, resource, serverId, parent);
    }

    @Override
    public void init() {
        super.init();
        if (standalone && standaloneInspector == null) {
            standaloneInspector = new StudioPanel(this, "chat-inspector", false).collapsible("Resource Inspector").layout().show();
            standaloneInspector.sidePanel().inputPriority(true);
            configurePanel(standaloneInspector);
        }
        if (preview == null) {
            preview = new Container("chat-preview", 0, 0, 0, 0);
            preview.layout(new FreeLayout()).padding(0).scrolling(false).backgroundDrawing(true).enableSelecting(false);
            preview.setCollaborationEnabled(false);
            previewTitle = PanelContent.caption("Chat Preview", 1);
            previewWidget = new ChatPreviewWidget();
            previewTabs = new TabSwitchWidget.Builder()
                .options(PREVIEW_MODES)
                .entranceAnimation(false)
                .onChange(() -> selectPreviewMode(previewTabs.getCurrentIndex()))
                .build();
            samplesButton = new AnimatedButton.Builder()
                .label("Preview Data")
                .hint("Edit Sample Messages")
                .animateElevation(false)
                .entranceAnimation(false)
                .onClick(this::showPreviewDataPopup)
                .build();
            guideButton = new AnimatedButton.Builder()
                .label("Placeholders")
                .hint("View Format Placeholders")
                .animateElevation(false)
                .entranceAnimation(false)
                .onClick(this::showPlaceholderPopup)
                .build();
            composer = new TextInputWidget.Builder().placeholder("Type A Sample Message").forcePlaceholder(false)
                .entranceAnimation(false).onEnter(this::sendSample).build();
            composer.setCollaborationEnabled(false);
            sendButton = new AnimatedButton.Builder().label("Send").hint("Send A Preview Message")
                .animateElevation(false).entranceAnimation(false).onClick(this::sendSample).build();
            preview.addWidget(previewTitle);
            preview.addWidget(previewTabs);
            preview.addWidget(samplesButton);
            preview.addWidget(guideButton);
            preview.addWidget(previewWidget);
            preview.addWidget(composer);
            preview.addWidget(sendButton);
        }
        addHudWidget(preview);
        layoutPreview();
    }

    @Override
    public List<AnimatedWidget> headerButtons() {
        if (chatHeaderActions == null) {
            List<AnimatedWidget> actions = new ArrayList<>(super.headerButtons());
            actions.add(headerButton("chat.png", "Open Chat Preview", this::showPreview));
            chatHeaderActions = List.copyOf(actions);
        }
        return chatHeaderActions;
    }

    @Override
    public void render(IDrawContext context, int mouseX, int mouseY, float delta) {
        settleResourceDraft();
        layoutPreview();
        long version = collaborationEditVersion();
        if (previewWidget != null && previewVersion != version) {
            previewVersion = version;
            invalidatePreview();
        }
    }

    private void layoutPreview() {
        if (preview == null) return;
        int left = standalone ? 0 : host.studioContentBrowserPanelWidth();
        int right = standalone ? getRightSidePanelLayoutWidth() : host.studioRightPanelWidth();
        int top = studioPanelTop();
        int bottom = studioPanelBottomReserve() + (standalone ? getTotalBottomSidePanelHeight() : host.getTotalBottomSidePanelHeight());
        int availableWidth = Math.max(0, getWidth() - left - right - 2 * PANEL_GAP);
        int availableHeight = Math.max(0, getHeight() - top - bottom - 2 * PANEL_GAP);
        if (standaloneInspector != null) standaloneInspector.layout();
        int width = Math.min(MAX_PREVIEW_WIDTH, availableWidth);
        int height = Math.min(MAX_PREVIEW_HEIGHT, availableHeight);
        boolean visible = width >= 220 && height >= 170;
        preview.setVisible(visible);
        if (!visible && composer.isFocused()) setFocusedWidget(null);
        if (!visible) return;

        int x = left + PANEL_GAP + (availableWidth - width) / 2;
        int y = top + PANEL_GAP + (availableHeight - height) / 3;
        preview.bounds(x, y, width, height);
        int innerX = x + PREVIEW_PADDING;
        int innerY = y + PREVIEW_PADDING;
        int innerWidth = width - 2 * PREVIEW_PADDING;
        int actionWidth = Math.min(ACTIONS_WIDTH, innerWidth / 2);
        int actionX = innerX + innerWidth - actionWidth;
        int dataWidth = (actionWidth - CONTROL_GAP) / 2;
        int modesY = innerY + CONTROL_HEIGHT + CONTROL_GAP;
        int messagesY = modesY + CONTROL_HEIGHT + CONTROL_GAP;
        int composerY = y + height - PREVIEW_PADDING - CONTROL_HEIGHT;

        previewTitle.setPosition(innerX, innerY);
        previewTitle.setSize(actionX - innerX - CONTROL_GAP, CONTROL_HEIGHT);
        samplesButton.setMessage(actionWidth >= 148 ? "Preview Data" : "Data");
        samplesButton.setPosition(actionX, innerY);
        samplesButton.setSize(dataWidth, CONTROL_HEIGHT);
        guideButton.setMessage(actionWidth >= 148 ? "Placeholders" : "Guide");
        guideButton.setPosition(actionX + dataWidth + CONTROL_GAP, innerY);
        guideButton.setSize(actionWidth - dataWidth - CONTROL_GAP, CONTROL_HEIGHT);
        previewTabs.setPosition(innerX, modesY);
        previewTabs.setSize(innerWidth, CONTROL_HEIGHT);
        previewWidget.setPosition(innerX, messagesY);
        previewWidget.setSize(innerWidth, composerY - messagesY - CONTROL_GAP);
        composer.setPosition(innerX, composerY);
        composer.setSize(innerWidth - SEND_WIDTH - CONTROL_GAP, CONTROL_HEIGHT);
        sendButton.setPosition(innerX + innerWidth - SEND_WIDTH, composerY);
        sendButton.setSize(SEND_WIDTH, CONTROL_HEIGHT);
    }

    private void sendSample() {
        String message = composer.getText().strip();
        if (message.isEmpty()) return;
        sampleMessage = message;
        composer.setText("");
        invalidatePreview();
    }

    private Screen previewHost() {
        return standalone ? this : host;
    }

    private void showPreview() {
        if (previewPopup == null) {
            popupTabs = new TabSwitchWidget.Builder().options(PREVIEW_MODES)
                .entranceAnimation(false).onChange(() -> selectPreviewMode(popupTabs.getCurrentIndex())).build();
            popupMessages = new ChatPreviewWidget();
            popupMessages.setSize(400, 172);
            previewPopup = new PopupWidget.Builder("Chat Preview")
                .width(440).setResizable(false).setAntiOutOfBound(true)
                .addRow("", popupTabs)
                .addRow("", popupMessages)
                .build().setOwnerScreen(previewHost());
        }
        selectPreviewMode(previewTabs.getCurrentIndex());
        previewPopup.show();
    }

    @Override
    public void deselected() {
        if (previewPopup != null) previewPopup.hide();
        super.deselected();
    }

    @Override
    public void closed() {
        if (previewPopup != null) previewPopup.hide();
        super.closed();
    }

    @Override
    protected boolean handleResourceMouseClicked(ReMouseEvent event) {
        return !standalone && preview != null && preview.isVisible() && Widget.dispatchMouseClicked(preview, event);
    }

    @Override
    protected boolean handleResourceMouseReleased(ReMouseEvent event) {
        return preview != null && preview.isVisible() && Widget.dispatchMouseReleased(preview, event);
    }

    @Override
    protected boolean handleResourceMouseDragged(ReMouseEvent event) {
        return preview != null && preview.isVisible() && composer.isFocused() && Widget.dispatchMouseDragged(preview, event);
    }

    @Override
    protected boolean handleResourceKeyPressed(ReKeyEvent event) {
        return preview != null && preview.isVisible() && Widget.dispatchKeyPressed(preview, event);
    }

    @Override
    public boolean textInput(ReTextInputEvent event) {
        return super.textInput(event) || preview != null && preview.isVisible() && Widget.dispatchTextInput(preview, event);
    }

    private void showPreviewDataPopup() {
        PopupWidget.Builder builder = new PopupWidget.Builder("Preview Data")
            .width(390)
            .setResizable(false)
            .setAntiOutOfBound(true);
        builder.addTextField("Sender", sampleSender, value -> {
            sampleSender = previewValue(value, "Steve");
            invalidatePreview();
        });
        builder.addTextField("Receiver", sampleReceiver, value -> {
            sampleReceiver = previewValue(value, "Alex");
            invalidatePreview();
        });
        builder.addTextField("Message", sampleMessage, value -> {
            sampleMessage = previewValue(value, "Hello @Alex");
            invalidatePreview();
        });
        PopupWidget popup = builder.build();
        previewHost().addDrawableChild(popup);
        popup.show();
    }

    private void showPlaceholderPopup() {
        String markdown = """
            ### Public Chat
            `{prefix}` Channel prefix
            `{sender}` Sender name
            `{message}` Message text

            ### Private Messages
            `{sender}` Sender name
            `{receiver}` Receiver name
            `{message}` Message text

            ### Mentions
            `{player}` Mentioned player
            """;
        PopupWidget popup = new PopupWidget.Builder("Placeholders")
            .width(420)
            .setResizable(false)
            .setAntiOutOfBound(true)
            .addMarkdown("", markdown)
            .build();
        previewHost().addDrawableChild(popup);
        popup.show();
    }

    private String previewValue(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    @Override
    protected boolean retainResourcePanelRows() {
        return true;
    }

    @Override
    protected boolean remountPanelOnFieldReload() {
        return true;
    }

    @Override
    protected void onResourceSnapshotRestored() {
        invalidatePreview();
    }

    @Override
    protected List<String> editorFields() {
        List<String> fields = new ArrayList<>(List.of(
            "format.template", "channel.prefix", "channel.range", "channel.speakPermission", "channel.readPermission", "channel.allowMiniMessage"
        ));
        if (Boolean.parseBoolean(jsonPathText("channel.allowMiniMessage"))) {
            fields.add("channel.miniMessagePermission");
        }
        fields.addAll(List.of("rule.contains", "rule.action"));
        switch (jsonPathText("rule.action").strip().toLowerCase(Locale.ROOT)) {
            case "replace" -> fields.add("rule.replacement");
            case "channel", "redirect" -> fields.add("rule.channel");
            case "flow" -> fields.add("rule.flowId");
            default -> { }
        }
        fields.addAll(List.of(
            "privateMessages.sender", "privateMessages.receiver", "privateMessages.spy", "privateMessages.privateMessageFlow",
            "mention.template", "mention.mentionFlow", "ignorePlayersText"
        ));
        return fields;
    }

    @Override
    protected List<ResourcePanelSection> editorSections(List<String> fields) {
        return List.of(
            new ResourcePanelSection("Public Chat", fields.stream().filter(field -> field.startsWith("format.") || field.startsWith("channel.")).toList(), true,
                () -> selectPreviewMode(0)),
            new ResourcePanelSection("Filter Rule", fields.stream().filter(field -> field.startsWith("rule.")).toList()),
            new ResourcePanelSection("Private Messages", fields.stream().filter(field -> field.startsWith("privateMessages.")).toList(), false,
                () -> selectPreviewMode(1)),
            new ResourcePanelSection("Mentions", fields.stream().filter(field -> field.startsWith("mention.")).toList(), false,
                () -> selectPreviewMode(2)),
            new ResourcePanelSection("Ignore", List.of("ignorePlayersText"))
        );
    }

    private void selectPreviewMode(int index) {
        if (previewTabs == null) return;
        previewTabs.setCurrentIndex(index);
        if (popupTabs != null) popupTabs.setCurrentIndex(index);
        invalidatePreview();
    }

    private void invalidatePreview() {
        if (previewWidget != null) previewWidget.invalidatePaint();
        if (popupMessages != null) popupMessages.invalidatePaint();
    }

    @Override
    protected List<String> customSelectorOptions(String field) {
        if (!"rule.action".equals(field)) return null;
        return "channel".equalsIgnoreCase(jsonPathText(field).strip()) ? LEGACY_RULE_ACTIONS : RULE_ACTIONS;
    }

    @Override
    protected boolean customDropdownField(String field) {
        return "rule.action".equals(field);
    }

    @Override
    protected boolean customRebuildOnSelection(String field) {
        return "rule.action".equals(field);
    }

    @Override
    protected Object resourcePanelFieldIdentity(String field) {
        return "rule.action".equals(field) ? customSelectorOptions(field) : super.resourcePanelFieldIdentity(field);
    }

    @Override
    protected void putJsonText(String field, String value) {
        super.putJsonText(field, "rule.action".equals(field) && "none".equals(value) ? "" : value);
    }

    @Override
    protected String jsonResourceDescription(String field, String label) {
        return switch (field) {
            case "rule.action" -> "Block stops the message. Replace rewrites it. Flow runs logic. Redirect sends to another channel.";
            case "rule.channel" -> "Channel ID used by the Redirect action.";
            default -> super.jsonResourceDescription(field, label);
        };
    }

    @Override
    protected void onToggleChanged(String field) {
        if ("channel.allowMiniMessage".equals(field)) reloadFields();
    }

    @Override
    protected boolean customCodeField(String field) {
        return List.of(
            "format.template",
            "rule.replacement",
            "privateMessages.sender",
            "privateMessages.receiver",
            "privateMessages.spy",
            "mention.template",
            "ignorePlayersText"
        ).contains(field);
    }

    @Override
    protected int customCodeFieldHeight(String field) {
        return switch (field) {
            case "format.template" -> 78;
            case "ignorePlayersText" -> 68;
            default -> customCodeField(field) ? 58 : -1;
        };
    }

    @Override
    protected String resourceDisplayName() {
        return "Chat";
    }

    @Override
    protected String mentionPreviewTemplate() {
        return jsonPathText("mention.template");
    }

    private void renderChatPreview(IDrawContext context, int x, int y, int width, int height) {
        int inset = 8;
        if (width <= inset * 2 || height <= inset * 2) return;
        List<PreviewLine> lines = previewLines();
        int ink = ThemeManager.getColor(ThemeColor.text);
        int muted = ThemeManager.getColor(ThemeColor.textDark);
        int messageBackground = ThemeManager.getColor(ThemeColor.inClickableBackground);
        Render.drawLayeredBox(context, x, y, width, height, ThemeManager.getColor(ThemeColor.innerBackground),
            ThemeManager.getColor(ThemeColor.innerBorder));
        int visibleLines = Math.clamp((height - inset * 2) / 22, 1, lines.size());
        int rowHeight = Math.max(18, (height - inset * 2) / visibleLines);
        int lineY = y + inset;
        context.pushScissorState();
        try {
            context.enableLocalScissor(x + inset, y + inset, x + width - inset, y + height - inset);
            for (PreviewLine line : lines.subList(lines.size() - visibleLines, lines.size())) {
                context.fill(x + inset, lineY, x + width - inset, lineY + rowHeight - 4, messageBackground);
                int textX = x + inset + 8;
                int textY = lineY + (rowHeight - 12) / 2;
                if (!line.role().isEmpty() && rowHeight >= 32) {
                    context.drawText(line.role(), textX, textY - 7, muted, false);
                    textY += 7;
                }
                drawFormattedLine(context, line.text(), textX, textY, line.muted() ? muted : ink, true);
                lineY += rowHeight;
            }
        } finally {
            context.popScissorState();
        }
    }

    private List<PreviewLine> previewLines() {
        return switch (previewTabs.getCurrentIndex()) {
            case 1 -> privatePreviewLines();
            case 2 -> mentionPreviewLines();
            default -> publicPreviewLines();
        };
    }

    private List<PreviewLine> publicPreviewLines() {
        String template = firstFilled(jsonPathText("format.template"), "{prefix}{sender}: {message}");
        String prefix = jsonPathText("channel.prefix");
        return List.of(
            new PreviewLine("", expand(template, prefix, sampleReceiver, sampleSender, "Anyone heading to the mines?"), false),
            new PreviewLine("", expand(template, prefix, sampleSender, sampleReceiver, "I'm at spawn."), false),
            new PreviewLine("", expand(template, prefix, sampleReceiver, sampleSender, "I'll bring torches."), false),
            new PreviewLine("", expand(template, prefix, sampleSender, sampleReceiver, "Meet at the bridge."), false),
            new PreviewLine("", expand(template, prefix, sampleSender, sampleReceiver, sampleMessage), false)
        );
    }

    private List<PreviewLine> privatePreviewLines() {
        String sender = firstFilled(jsonPathText("privateMessages.sender"), "<gray>You -> {receiver}: {message}");
        String receiver = firstFilled(jsonPathText("privateMessages.receiver"), "<gray>{sender} -> You: {message}");
        String spy = firstFilled(jsonPathText("privateMessages.spy"), "<dark_gray>[Spy] {sender} -> {receiver}: {message}");
        return List.of(
            new PreviewLine("Sender", expand(sender, "", sampleSender, sampleReceiver, sampleMessage), false),
            new PreviewLine("Receiver", expand(receiver, "", sampleSender, sampleReceiver, sampleMessage), false),
            new PreviewLine("Spy", expand(spy, "", sampleSender, sampleReceiver, sampleMessage), true)
        );
    }

    private List<PreviewLine> mentionPreviewLines() {
        String template = firstFilled(jsonPathText("format.template"), "{prefix}{sender}: {message}");
        String prefix = jsonPathText("channel.prefix");
        String line = expand(template, prefix, sampleSender, sampleReceiver, sampleMessage);
        return List.of(
            new PreviewLine("", expand(template, prefix, sampleSender, sampleReceiver, "The farm is ready."), false),
            new PreviewLine("", applySampleMention(expand(template, prefix, sampleReceiver, sampleSender, "Thanks @" + sampleSender), sampleSender), false),
            new PreviewLine("", applySampleMention(expand(template, prefix, sampleSender, sampleReceiver, "I saved some seeds for @" + sampleReceiver), sampleReceiver), false),
            new PreviewLine("", applySampleMention(line, sampleReceiver), false)
        );
    }

    private String applySampleMention(String line, String player) {
        String template = firstFilled(jsonPathText("mention.template"), "<yellow>@{player}</yellow>");
        return line.replace("@" + player, template.replace("{player}", player));
    }

    private String expand(String template, String prefix, String sender, String receiver, String message) {
        return template
            .replace("{prefix}", prefix)
            .replace("{sender}", sender)
            .replace("{receiver}", receiver)
            .replace("{player}", receiver)
            .replace("{message}", message);
    }

    private record PreviewLine(String role, String text, boolean muted) {
    }

    private final class ChatPreviewWidget extends AnimatedWidget {
        private ChatPreviewWidget() {
            super(0, 0, 0, 0, "");
            entranceAnimationEnabled = false;
            animateElevation = false;
            enableHoverColors = false;
        }

        @Override
        public boolean canBeFocused() {
            return false;
        }

        @Override
        protected void drawContent(IDrawContext context, int mouseX, int mouseY) {
            renderChatPreview(context, getX(), getY(), getWidth(), getHeight());
        }

        @Override
        protected void drawBackground(IDrawContext context) {
        }

        @Override
        protected void drawBorder(IDrawContext context) {
        }
    }
}
