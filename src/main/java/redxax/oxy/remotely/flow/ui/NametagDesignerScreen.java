package redxax.oxy.remotely.flow.ui;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import redxax.oxy.remotely.flow.data.ReSyncResourceDragPayload;
import redxax.oxy.remotely.flow.ui.studio.StudioScreen;
import redxax.oxy.remotely.host.ApplicationHost;
import redxax.oxy.remotely.host.ApplicationHostRegistry;
import redxax.restudio.Remodel.minecraft.MinecraftGameEntities;
import redxax.restudio.Remodel.minecraft.MinecraftPlayerPose;
import restudio.rebase.ui.widgets.EntityPreviewWidget;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.ITextRenderer;
import restudio.rescreen.render.TextRenderer;
import restudio.rescreen.text.rich.RichText;
import restudio.rescreen.text.rich.RichSprites;
import restudio.rescreen.text.rich.GameAssetSprites;
import restudio.rescreen.util.Notification;
import restudio.resync.nametag.NametagDefinition;

import java.util.ArrayList;
import java.util.List;

public final class NametagDesignerScreen extends FocusedJsonResourceDesignerScreen {
    private static final double PLAYER_HEIGHT = 1.8;
    private static final double TEXT_PIXEL = 0.025;
    private static final double MODEL_PROJECTION = 5 / (2 * Math.tan(Math.toRadians(MinecraftPlayerPose.PREVIEW_FOV / 2)) * (MinecraftPlayerPose.PREVIEW_ZOOM - 0.02));
    private final JsonObject defaults;
    private final PreviewSubject subject;
    private final EntityPreviewWidget entityPreview = new EntityPreviewWidget();
    private long previewVersion = Long.MIN_VALUE;
    private long previewMetrics = Long.MIN_VALUE;
    private ITextRenderer previewRenderer;
    private RichSprites previewSprites;
    private long previewSpriteRevision = Long.MIN_VALUE;
    private boolean previewHasSprites;
    private NametagDefinition previewDefinition;
    private List<List<RichText.Glyph>> parsedLines = List.of();
    private List<PreviewLine> previewLines = List.of();
    private int previewWidth;
    private int backgroundColor;
    private String previewError = "";

    private record PreviewGlyph(RichText.Glyph glyph, int width, RichSprites.Image image) {
    }

    private record PreviewLine(List<PreviewGlyph> glyphs, int width) {
    }

    private record PreviewSubject(String name, String uuid) {
        private static PreviewSubject current() {
            ApplicationHost host = ApplicationHostRegistry.current();
            String name = host != null ? host.getGameUserName() : null;
            String uuid = host != null ? host.getGameUUID() : null;
            return new PreviewSubject(name != null && !name.isBlank() ? name.trim() : "RedxAx",
                uuid != null && !uuid.isBlank() ? uuid.trim() : "00000000-0000-0000-0000-000000000000");
        }
    }

    public NametagDesignerScreen(StudioScreen owner, String resourceId, JsonObject resource, String serverId, Object parent) {
        super(owner, ReSyncResourceDragPayload.NAMETAG_DEFINITION, resourceId, resource, serverId, parent);
        defaults = NametagDefinition.defaults(resourceId);
        subject = PreviewSubject.current();
        entityPreview.setPreviewPadding(0);
        entityPreview.setMaximumSize(Integer.MAX_VALUE);
        entityPreview.setPreviewScale(1f);
        entityPreview.setSkinName(subject.name());
        entityPreview.setPlayerEffects(List.of());
        entityPreview.setEntity(MinecraftGameEntities.player(subject.name()));
    }

    @Override
    protected boolean hasResourceHistory() {
        return true;
    }

    @Override
    protected int previewLeftReserve() {
        return host != null ? host.studioContentBrowserWidth() : 0;
    }

    @Override
    protected List<String> editorFields() {
        return List.of("lines", "permission", "priority", "offsetY", "scale", "lineWidth", "alignment", "backgroundColor", "textShadow", "seeThrough", "billboard", "viewRange", "refreshTicks");
    }

    @Override
    protected boolean resourcePanelSummaryVisible() {
        return false;
    }

    @Override
    protected boolean resourcePanelSaveButtonVisible() {
        return false;
    }

    @Override
    protected boolean customCodeField(String field) {
        return "lines".equals(field);
    }

    @Override
    protected int customCodeFieldHeight(String field) {
        return "lines".equals(field) ? 160 : -1;
    }

    @Override
    protected boolean toggleField(String field) {
        return "textShadow".equals(field) || "seeThrough".equals(field) || super.toggleField(field);
    }

    @Override
    protected boolean customDropdownField(String field) {
        return "alignment".equals(field) || "billboard".equals(field);
    }

    @Override
    protected List<String> customSelectorOptions(String field) {
        return switch (field) {
            case "alignment" -> List.of("left", "center", "right");
            case "billboard" -> List.of("center", "vertical", "horizontal", "fixed");
            default -> null;
        };
    }

    @Override
    protected String jsonPathText(String field) {
        if (("lineWidth".equals(field) || "refreshTicks".equals(field) || "priority".equals(field)) && resource.has(field)) {
            JsonElement value = resource.get(field);
            if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
                try {
                    return Integer.toString(value.getAsBigDecimal().intValueExact());
                } catch (ArithmeticException | NumberFormatException ignored) {
                }
            }
        }
        if ("lines".equals(field)) {
            JsonElement value = resource.has(field) ? resource.get(field) : defaults.get(field);
            if (value == null || !value.isJsonArray()) {
                return "";
            }
            List<String> lines = new ArrayList<>();
            for (JsonElement line : value.getAsJsonArray()) {
                lines.add(line.isJsonPrimitive() ? line.getAsString() : "");
            }
            return String.join("\n", lines);
        }
        if (!resource.has(field) && defaults != null && defaults.has(field)) {
            return defaults.get(field).getAsString();
        }
        return super.jsonPathText(field);
    }

    @Override
    protected boolean handleSpecialJsonTextWrite(String field, String value) {
        String text = value != null ? value : "";
        switch (field) {
            case "lines" -> {
                JsonArray lines = new JsonArray();
                for (String line : text.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1)) {
                    lines.add(line);
                }
                resource.add(field, lines);
            }
            case "offsetY", "scale", "viewRange" -> {
                try {
                    double number = Double.parseDouble(text);
                    if (Double.isFinite(number)) {
                        resource.addProperty(field, number);
                    } else {
                        resource.addProperty(field, text);
                    }
                } catch (NumberFormatException ignored) {
                    resource.addProperty(field, text);
                }
            }
            case "lineWidth", "refreshTicks", "priority" -> {
                try {
                    resource.addProperty(field, Integer.parseInt(text));
                } catch (NumberFormatException ignored) {
                    resource.addProperty(field, text);
                }
            }
            case "backgroundColor" -> resource.addProperty(field, text);
            case "permission" -> resource.addProperty(field, text.trim());
            default -> {
                return false;
            }
        }
        return true;
    }

    @Override
    protected void onResourceSnapshotRestored() {
        previewVersion = Long.MIN_VALUE;
    }

    @Override
    protected void save() {
        refreshPreview();
        if (!previewError.isEmpty()) {
            new Notification("Check Nametag", previewError, Notification.Type.ERROR);
            return;
        }
        super.save();
    }

    @Override
    protected String fieldLabel(String field) {
        return switch (field) {
            case "lines" -> "Lines";
            case "permission" -> "Permission";
            case "priority" -> "Priority";
            case "offsetY" -> "Height Offset";
            case "scale" -> "Scale";
            case "lineWidth" -> "Line Width";
            case "alignment" -> "Alignment";
            case "billboard" -> "Facing";
            case "backgroundColor" -> "Background";
            case "textShadow" -> "Text Shadow";
            case "seeThrough" -> "See Through";
            case "viewRange" -> "View Range";
            case "refreshTicks" -> "Refresh Ticks";
            default -> super.fieldLabel(field);
        };
    }

    @Override
    protected String jsonResourceDescription(String field, String label) {
        return switch (field) {
            case "lines" -> "One formatted line per row, from 1 to 16 rows.\nSupports colors and styles such as <gold> and <bold>.\nTarget values: {entity_name}, {entity_uuid}, {player_name}, {health}, {max_health}.\nThe preview uses " + subject.name() + " with 20 health. Other ReText placeholders resolve on the server.";
            case "permission" -> "Automatically applies this nametag to players with this permission.\nLeave empty to use explicit assignments only.\nAn explicit player assignment overrides permission selection.";
            case "priority" -> "The highest priority wins when a player has several matching permissions.\nEqual priorities use the first nametag ID in alphabetical order.\nFrom -1000000 to 1000000.";
            case "offsetY" -> "Distance in blocks above the entity's full height.\nFrom -8 to 16. Negative values lower the nametag.";
            case "scale" -> "Text size multiplier, from 0.1 to 8.";
            case "lineWidth" -> "Width in text pixels before a line wraps, from 1 to 2048.";
            case "alignment" -> "Aligns each row within the nametag.";
            case "billboard" -> "Center faces the viewer. Vertical turns around the upright axis.\nHorizontal tilts around the horizontal axis. Fixed keeps the entity's facing.\nThe preview shows the text from the front.";
            case "backgroundColor" -> "Background color as #AARRGGBB.\nThe first two digits control opacity, from 00 to FF.\nUse #00000000 for a transparent background.";
            case "textShadow" -> "Draws a shadow behind the formatted text.";
            case "seeThrough" -> "Allows players to see the nametag through blocks on the server.";
            case "viewRange" -> "Maximum viewing distance in blocks, from 1 to 128.";
            case "refreshTicks" -> "Ticks between target text updates, from 1 to 1200.\n20 ticks is one second.";
            default -> super.jsonResourceDescription(field, label);
        };
    }

    @Override
    protected String resourceDisplayName() {
        return "Nametag";
    }

    private void refreshPreview() {
        long version = collaborationEditVersion();
        if (previewVersion != version) {
            previewVersion = version;
            previewMetrics = Long.MIN_VALUE;
            try {
                NametagDefinition definition = NametagDefinition.from(resource);
                List<List<RichText.Glyph>> lines = new ArrayList<>();
                for (String line : definition.lines()) {
                    lines.add(List.copyOf(RichText.parse(sampleText(line)).glyphs()));
                }
                backgroundColor = (int) Long.parseLong(definition.backgroundColor().substring(1), 16);
                previewDefinition = definition;
                parsedLines = List.copyOf(lines);
                previewHasSprites = parsedLines.stream().flatMap(List::stream).anyMatch(glyph -> glyph.sprite() != null);
                previewError = "";
            } catch (RuntimeException exception) {
                previewError = exception.getMessage() != null ? exception.getMessage() : "Check Nametag Values";
                previewDefinition = null;
                parsedLines = List.of();
                previewHasSprites = false;
                previewLines = List.of();
            }
        }
        ITextRenderer renderer = TextRenderer.getTr();
        long metrics = TextRenderer.metricsRevision();
        RichSprites sprites = previewHasSprites ? GameAssetSprites.of(ApplicationHostRegistry.gameAssets()) : RichSprites.NONE;
        long spriteRevision = sprites.revision();
        if (previewDefinition == null || previewMetrics == metrics && previewRenderer == renderer && previewSprites == sprites && previewSpriteRevision == spriteRevision) {
            return;
        }
        previewMetrics = metrics;
        previewRenderer = renderer;
        previewSprites = sprites;
        previewSpriteRevision = spriteRevision;
        List<PreviewLine> lines = new ArrayList<>();
        for (List<RichText.Glyph> paragraph : parsedLines) {
            List<PreviewGlyph> row = new ArrayList<>();
            int width = 0;
            int space = -1;
            for (RichText.Glyph glyph : paragraph) {
                RichSprites.Image image = glyph.sprite() == null ? null : sprites.resolve(glyph.sprite());
                int glyphWidth = "\n".equals(glyph.text()) ? 0 : image == null ? renderer.getGlyphWidth(glyph, null) : image.width();
                if ("\n".equals(glyph.text())) {
                    lines.add(new PreviewLine(List.copyOf(row), width));
                    row.clear();
                    width = 0;
                    space = -1;
                    continue;
                }
                if (!row.isEmpty() && width + glyphWidth > previewDefinition.lineWidth()) {
                    int end = space >= 0 ? space : row.size();
                    List<PreviewGlyph> completed = List.copyOf(row.subList(0, end));
                    lines.add(new PreviewLine(completed, lineWidth(completed)));
                    row = space >= 0 ? new ArrayList<>(row.subList(space + 1, row.size())) : new ArrayList<>();
                    width = lineWidth(row);
                    space = -1;
                    for (int index = 0; index < row.size(); index++) {
                        if (" ".equals(row.get(index).glyph().text())) {
                            space = index;
                        }
                    }
                }
                row.add(new PreviewGlyph(glyph, glyphWidth, image));
                width += glyphWidth;
                if (" ".equals(glyph.text())) {
                    space = row.size() - 1;
                }
            }
            lines.add(new PreviewLine(List.copyOf(row), width));
        }
        previewLines = List.copyOf(lines);
        previewWidth = lines.stream().mapToInt(PreviewLine::width).max().orElse(0);
    }

    private int lineWidth(List<PreviewGlyph> glyphs) {
        return glyphs.stream().mapToInt(PreviewGlyph::width).sum();
    }

    private String sampleText(String text) {
        return text.replace("{entity_name}", subject.name())
            .replace("{entity_uuid}", subject.uuid())
            .replace("{player_name}", subject.name())
            .replace("{health}", "20")
            .replace("{max_health}", "20");
    }

    @Override
    protected void renderResourcePreview(IDrawContext context, int x, int y, int width, int height, int mouseX, int mouseY, int text, int muted) {
        refreshPreview();
        boolean showTag = previewDefinition != null && previewDefinition.enabled();
        double textSize = showTag ? TEXT_PIXEL * previewDefinition.scale() : 0;
        double tagBottom = showTag ? PLAYER_HEIGHT + previewDefinition.offsetY() : PLAYER_HEIGHT;
        double top = Math.max(1.86, tagBottom + (previewLines.size() * 10 + 2) * textSize);
        double bottom = Math.min(-0.04, tagBottom);
        double contentWidth = Math.max(1.2, (previewWidth + 4) * textSize);
        double pixelsPerBlock = Math.min(height * 0.65 / (top - bottom),
            Math.min(Math.max(1, width - 24) / contentWidth, Math.max(1, height - 24) / (top - bottom)));
        float feetY = (float) (y + height / 2.0 + (top + bottom) * pixelsPerBlock / 2);
        float entitySize = (float) (pixelsPerBlock / (2 * MODEL_PROJECTION));
        float entityY = (float) (feetY - 1.125 * pixelsPerBlock - entitySize / 2);
        int centerX = x + width / 2;
        context.pushScissorState();
        try {
            context.enableScissor(x, y, x + width, y + height);
            entityPreview.renderPreview(context, centerX - entitySize / 2, entityY, entitySize, entitySize,
                centerX, entityY + entitySize * 0.18f, EntityPreviewWidget.Tracking.MOUSE);
            if (!previewError.isEmpty()) {
                context.drawText("Check Nametag Values", x + 8, y + 8, text, true);
            } else if (showTag) {
                float scale = (float) (pixelsPerBlock * textSize);
                float tagY = (float) (feetY - tagBottom * pixelsPerBlock);
                context.getMatrices().push();
                try {
                    context.getMatrices().translate(centerX, tagY - previewLines.size() * 10 * scale, 0);
                    context.getMatrices().scale(scale, scale, 1);
                    int left = -previewWidth / 2;
                    context.fill(left - 2, -2, left + previewWidth + 2, previewLines.size() * 10, backgroundColor);
                    int lineY = 0;
                    for (PreviewLine line : previewLines) {
                        int lineX = switch (previewDefinition.alignment()) {
                            case "left" -> left;
                            case "right" -> left + previewWidth - line.width();
                            default -> -line.width() / 2;
                        };
                        for (PreviewGlyph glyph : line.glyphs()) {
                            if (glyph.image() == null) glyph.glyph().draw(context, lineX, lineY, 0xFFFFFFFF, previewDefinition.textShadow(), null);
                            else glyph.glyph().drawImage(context, lineX, lineY, 0xFFFFFFFF, previewDefinition.textShadow(), glyph.image());
                            lineX += glyph.width();
                        }
                        lineY += 10;
                    }
                } finally {
                    context.getMatrices().pop();
                }
            } else {
                context.drawText("Nametag Hidden", x + 8, y + 8, muted, false);
            }
        } finally {
            context.popScissorState();
        }
    }

    @Override
    public void close() {
        entityPreview.close();
        super.close();
    }

    @Override
    public void closed() {
        entityPreview.close();
        super.closed();
    }

    @Override
    public void removed() {
        entityPreview.close();
        super.removed();
    }
}
